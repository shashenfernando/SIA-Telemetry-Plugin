package siatelemetryplugin.service;

import com.google.gson.JsonObject;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailHasher;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Enterprise-hardened HTTP dispatcher for telemetry batches.
 *
 * Security guarantees:
 *  - HTTPS-only enforcement (non-HTTPS URLs are silently rejected)
 *  - HTTP redirect following disabled (prevents redirect hijacking)
 *  - JWT token sent via Authorization header (stored in OS Keychain, never logged)
 *  - No source code, file paths, or sensitive content is ever transmitted
 *  - Metrics reset only after confirmed 2xx acknowledgement
 *  - Offline-queued payloads (which contain PII emails) are stored encrypted
 *    via the OS native keychain (PasswordSafe), never in plain-text XML
 *
 * Offline resilience:
 *  - If the backend is unreachable the payload is persisted encrypted (local-only)
 *  - Pending payload is retried on next scheduler tick
 */
@Service(Service.Level.PROJECT)
public final class BackendHttpService {

    private final HttpClient httpClient;

    public BackendHttpService() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER) // Prevent redirect hijacking
                .build();
    }

    @NotNull
    public static BackendHttpService getInstance(@NotNull Project project) {
        BackendHttpService service = project.getService(BackendHttpService.class);
        if (service == null) throw new IllegalStateException("BackendHttpService is not initialized");
        return service;
    }

    public void sendTelemetryPayload(@NotNull Project project) {
        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        if (!session.isConsentGiven()) return;

        AppSettingsState settings = AppSettingsState.getInstance();
        String targetUrl = settings.getBackendUrl();


        if (targetUrl == null || !targetUrl.toLowerCase().startsWith("https://")) return;

        URI requestUri;
        try {
            requestUri = URI.create(targetUrl);
        } catch (IllegalArgumentException e) {
            return;
        }

        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        // Build strictly numerical, non-sensitive payload
        JsonObject payload = buildPayload(collector, session, settings);
        String payloadJson = payload.toString();

        String jwtToken = sanitizeToken(settings.getJwtToken());
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(requestUri)
                .header("Content-Type", "application/json")
                .header("User-Agent", "SIATelemetryPlugin/1.0")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(payloadJson));

        if (jwtToken != null && !jwtToken.isBlank()) {
            requestBuilder.header("Authorization", "Bearer " + jwtToken);
        }

        httpClient.sendAsync(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    int status = response.statusCode();
                    if (status == 200 || status == 201 || status == 202 || status == 204) {
                        // Confirmed delivery — reset in-memory counters
                        collector.resetMetrics();
                        // Clear any offline-stored payload for this project
                        clearOfflinePayload(project);
                    }
                    // On non-2xx: keep metrics, retry next tick
                })
                .exceptionally(ex -> {
                    // Network failure → persist payload locally as fallback
                    persistOfflinePayload(project, payloadJson);
                    return null;
                });

        // Also attempt to flush any previously failed offline payload
        flushOfflinePayloadIfAny(project, requestUri, jwtToken, collector);
    }

    // ── Payload construction ──────────────────────────────────────────────────

    /**
     * Strips whitespace and any control/CRLF characters from a credential
     * before it is placed into an HTTP header. Defense-in-depth against
     * header-injection / request-splitting, even though {@link HttpRequest}
     * already rejects illegal header characters internally.
     */
    private static String sanitizeToken(String token) {
        if (token == null) return null;
        StringBuilder sb = new StringBuilder(token.length());
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!Character.isISOControl(c) && !Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private JsonObject buildPayload(@NotNull TelemetryCollectorService collector,
                                    @NotNull TelemetrySessionState session,
                                    @NotNull AppSettingsState settings) {
        JsonObject payload = new JsonObject();

        // Identity (hashed — never send plain-text PII over the network or
        // persist it on the backend; one-way HMAC-SHA256 digests only)
        payload.addProperty("developerToken",    EmailHasher.hashEmail(settings.getDeveloperToken()));
        payload.addProperty("gitEmail",          EmailHasher.hashEmail(session.getGitEmail()));
        payload.addProperty("smartwatchEmail",   EmailHasher.hashEmail(session.getSmartwatchEmail()));
        payload.addProperty("jiraEmail",         EmailHasher.hashEmail(session.getJiraEmail()));

        // Code churn
        payload.addProperty("addedLines",        collector.getAddedLines());
        payload.addProperty("deletedLines",      collector.getDeletedLines());
        payload.addProperty("rapidDeletionCount",collector.getRapidDeletionCount());

        // AI vs manual classifier
        payload.addProperty("manualLinesAdded",  collector.getManualLinesAdded());
        payload.addProperty("aiGeneratedLines",  collector.getAiGeneratedLines());

        // Cognitive / hesitation
        payload.addProperty("hesitationCount",   collector.getHesitationCount());

        // Keystroke dynamics
        payload.addProperty("backspaceCount",    collector.getBackspaceCount());
        payload.addProperty("deleteKeyCount",    collector.getDeleteKeyCount());

        // Clipboard
        payload.addProperty("copyCount",         collector.getCopyCount());
        payload.addProperty("cutCount",          collector.getCutCount());
        payload.addProperty("pasteCount",        collector.getPasteCount());
        payload.addProperty("pastedCharCount",   collector.getPastedCharCount());

        // Context switching
        payload.addProperty("fileSwitches",      collector.getFileSwitchCount());

        // Active time & errors
        payload.addProperty("activeMinutes",              collector.getActiveCodingMinutes());
        payload.addProperty("errors",                     collector.getErrorCount());
        payload.addProperty("debugMinutes",               collector.getDebugMinutes());

        // AI Comprehension Struggle Index
        // Measures developer difficulty understanding AI-generated code blocks
        payload.addProperty("aiComprehensionStruggleCount", collector.getAiComprehensionStruggleCount());
        payload.addProperty("aiCodeRejectionCount",          collector.getAiCodeRejectionCount());
        payload.addProperty("aiPostInsertionErrorSpikes",    collector.getAiPostInsertionErrorSpikes());

        // Temporal context
        payload.addProperty("isAfterHours",      collector.isAfterHours());
        payload.addProperty("isWeekend",         collector.isWeekend());

        payload.addProperty("timestamp",         System.currentTimeMillis());
        return payload;
    }

    // ── Offline fallback ──────────────────────────────────────────────────────

    private CredentialAttributes offlineQueueAttributes(@NotNull Project project) {
        return new CredentialAttributes(CredentialAttributesKt.generateServiceName(
                "SiaTelemetryPlugin", "OFFLINE_QUEUE_" + project.getLocationHash()));
    }

    private void persistOfflinePayload(@NotNull Project project, @NotNull String payloadJson) {
        PasswordSafe.getInstance().setPassword(offlineQueueAttributes(project), payloadJson);
    }

    private void clearOfflinePayload(@NotNull Project project) {
        PasswordSafe.getInstance().setPassword(offlineQueueAttributes(project), null);
    }

    private void flushOfflinePayloadIfAny(@NotNull Project project, @NotNull URI requestUri,
                                          String jwtToken,
                                          @NotNull TelemetryCollectorService collector) {
        String storedPayload = PasswordSafe.getInstance().getPassword(offlineQueueAttributes(project));
        if (storedPayload == null || storedPayload.isBlank()) return;

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(requestUri)
                .header("Content-Type", "application/json")
                .header("User-Agent", "SIATelemetryPlugin/1.0")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(storedPayload));

        if (jwtToken != null && !jwtToken.isBlank()) {
            builder.header("Authorization", "Bearer " + sanitizeToken(jwtToken));
        }

        httpClient.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
                .thenAccept(response -> {
                    int status = response.statusCode();
                    if (status == 200 || status == 201 || status == 202 || status == 204) {
                        clearOfflinePayload(project);
                    }
                })
                .exceptionally(ex -> null);
    }
}