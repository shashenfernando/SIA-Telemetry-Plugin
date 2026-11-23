package siatelemetryplugin.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailHasher;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Enterprise-hardened HTTP dispatcher for telemetry batches.
 *
 * Security guarantees:
 *  - HTTPS-only enforcement (non-HTTPS URLs are silently rejected)
 *  - HTTP redirect following disabled (prevents redirect hijacking)
 *  - JWT token sent via Authorization header (stored in OS Keychain, never logged)
 *  - No source code, file paths, or sensitive content is ever transmitted
 *  - Identity fields are only ever sent as HMAC-SHA256 digests; if the
 *    study-wide pepper is not configured, sending is refused entirely
 *    rather than falling back to a weak/inconsistent hash (see EmailHasher)
 *  - Offline-queued payloads (which contain pseudonymous hashes only) are
 *    stored encrypted via the OS native keychain (PasswordSafe), never in
 *    plain-text XML
 *
 * Delivery/accounting guarantees (no overlapping sends, no lost/duplicated data):
 *  - {@code sendInProgress} ensures at most one dispatch attempt runs at a
 *    time per project; a scheduler tick that fires while a previous attempt
 *    is still in flight is skipped rather than racing it.
 *  - Each dispatch attempt takes an atomic snapshot of the live counters
 *    ({@link TelemetryCollectorService#snapshotAndReset()}), so new activity
 *    recorded during the network round-trip is never included in (and
 *    therefore never lost from) the in-flight batch.
 *  - The snapshot is numerically merged (summed) with any previously
 *    undelivered offline payload BEFORE being persisted and sent, so a
 *    string of consecutive failures accumulates correctly instead of the
 *    newest failure silently overwriting/losing the previous one.
 *  - The merged payload is persisted to durable encrypted storage BEFORE the
 *    network call is attempted (crash-safety), and is cleared ONLY after a
 *    confirmed 2xx response — never speculatively.
 */
@Service(Service.Level.PROJECT)
public final class BackendHttpService {

    private static final Logger LOG = Logger.getInstance(BackendHttpService.class);

    /**
     * Ensures the "pepper not configured" misconfiguration warning is logged
     * only once per IDE process (across all open projects), instead of once
     * per 60s scheduler tick. The underlying condition is a one-time setup
     * problem, not a recurring runtime event, so repeating it is just log
     * noise/overhead, not actionable new information.
     */
    private static final AtomicBoolean pepperWarningLogged = new AtomicBoolean(false);

    private final HttpClient httpClient;

    /** Guards against two dispatch attempts (scheduler tick + shutdown flush, etc.) racing each other. */
    private final AtomicBoolean sendInProgress = new AtomicBoolean(false);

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

        // Fail closed: never collect/send identity data without a properly
        // configured, study-wide pepper (see EmailHasher for rationale).
        if (!EmailHasher.isConfigured()) {
            if (pepperWarningLogged.compareAndSet(false, true)) {
                LOG.warn("SIA_TELEMETRY_HASH_PEPPER is not configured (or too short); " +
                        "telemetry will not be sent until a valid study-wide pepper is set. " +
                        "(This warning is logged only once per IDE session.)");
            }
            return;
        }

        AppSettingsState settings = AppSettingsState.getInstance();
        String targetUrl = settings.getBackendUrl();
        if (targetUrl == null || !targetUrl.toLowerCase().startsWith("https://")) return;

        URI requestUri;
        try {
            requestUri = URI.create(targetUrl);
        } catch (IllegalArgumentException e) {
            return;
        }

        // Prevent overlapping dispatch attempts (e.g. a 60s scheduler tick
        // firing while the previous request is still in flight, or a
        // shutdown-triggered flush racing a scheduled tick).
        if (!sendInProgress.compareAndSet(false, true)) {
            return;
        }

        try {
            TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

            // Snapshot-and-reset: captures the current totals atomically and
            // immediately zeroes the live counters so new activity accumulates
            // independently of this in-flight batch (no loss, no double count).
            TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
            JsonObject newPayload = buildPayload(snapshot, session, settings);

            // Merge with any previously undelivered payload so repeated
            // failures accumulate correctly instead of overwriting each other.
            JsonObject merged = mergeWithPendingOffline(project, newPayload);
            String mergedJson = merged.toString();

            // Persist durably BEFORE attempting the network call: if the IDE
            // crashes mid-request, the batch survives for the next attempt.
            persistOfflinePayload(project, mergedJson);

            String jwtToken = sanitizeToken(settings.getJwtToken());
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(requestUri)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "SIATelemetryPlugin/1.0")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(mergedJson));

            if (jwtToken != null && !jwtToken.isBlank()) {
                requestBuilder.header("Authorization", "Bearer " + jwtToken);
            }

            httpClient.sendAsync(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((response, throwable) -> {
                        try {
                            if (throwable == null && response != null && isSuccessStatus(response.statusCode())) {
                                // Confirmed delivery — and only now — clear the durable queue.
                                clearOfflinePayload(project);
                                // Best-effort, defensive display-only parse of any
                                // backend-provided well-being status. Never required
                                // for correctness of delivery accounting above.
                                tryRecordWellbeingStatus(project, response.body());
                            }
                            // Non-2xx or network failure: the merged payload
                            // remains persisted offline and will be retried
                            // (and further merged) on the next tick.
                        } finally {
                            sendInProgress.set(false);
                        }
                    });
        } catch (Exception e) {
            // Defensive: never leave the guard stuck set if something above throws.
            sendInProgress.set(false);
            LOG.warn("Telemetry dispatch failed before the request was sent", e);
        }
    }

    private static boolean isSuccessStatus(int status) {
        return status == 200 || status == 201 || status == 202 || status == 204;
    }

    /**
     * Known candidate field names a SIA-Core response MIGHT use to carry a
     * short, developer-facing well-being status label. The exact backend
     * contract is not available to this codebase (see
     * API_CONTRACT_CHECKLIST.md — marked "pending verification"), so this is
     * a defensive, best-effort lookup: if none of these keys are present, or
     * the body is not valid JSON, no status is recorded and the tool window
     * simply shows "Not available". This must never be treated as a
     * confirmed/validated integration.
     */
    private static final String[] WELLBEING_STATUS_FIELD_CANDIDATES = {
            "wellbeingStatus", "wellBeingStatus", "status", "riskLevel"
    };

    private void tryRecordWellbeingStatus(@NotNull Project project, @Nullable String responseBody) {
        if (responseBody == null || responseBody.isBlank()) return;
        try {
            JsonElement parsed = JsonParser.parseString(responseBody);
            if (!parsed.isJsonObject()) return;
            JsonObject obj = parsed.getAsJsonObject();
            for (String field : WELLBEING_STATUS_FIELD_CANDIDATES) {
                JsonElement value = obj.get(field);
                if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    WellbeingStatusHolder.getInstance(project).recordStatus(value.getAsString());
                    return;
                }
            }
        } catch (Exception e) {
            // Not JSON, or an unexpected shape — this is a display-only,
            // best-effort feature, so it fails silently rather than risking
            // any impact on the delivery-accounting guarantees above.
        }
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

    private JsonObject buildPayload(@NotNull TelemetryCollectorService.MetricsSnapshot snapshot,
                                    @NotNull TelemetrySessionState session,
                                    @NotNull AppSettingsState settings) {
        JsonObject payload = new JsonObject();

        // Identity (hashed — never send plain-text PII over the network or
        // persist it on the backend; one-way HMAC-SHA256 digests only).
        // Smartwatch email was removed: the approved study proposal does not
        // establish a need for smartwatch integration.
        payload.addProperty("developerToken",    EmailHasher.hashEmail(settings.getDeveloperToken()));
        payload.addProperty("gitEmail",          EmailHasher.hashEmail(session.getGitEmail()));
        payload.addProperty("jiraEmail",         EmailHasher.hashEmail(session.getJiraEmail()));

        // Session boundary (5-minute idle gap) — lets the backend group
        // telemetry by coding session rather than only by flush interval.
        payload.addProperty("sessionId",         snapshot.sessionId);

        // Code churn
        payload.addProperty("addedLines",        snapshot.addedLines);
        payload.addProperty("deletedLines",      snapshot.deletedLines);
        payload.addProperty("rapidDeletionCount",snapshot.rapidDeletionCount);

        // AI vs manual classifier
        payload.addProperty("manualLinesAdded",  snapshot.manualLinesAdded);
        payload.addProperty("aiGeneratedLines",  snapshot.aiGeneratedLines);
        payload.addProperty("unattributedLinesAdded", snapshot.unattributedLinesAdded);

        // Cognitive / hesitation
        payload.addProperty("hesitationCount",   snapshot.hesitationCount);

        // Keystroke dynamics
        payload.addProperty("backspaceCount",    snapshot.backspaceCount);
        payload.addProperty("deleteKeyCount",    snapshot.deleteKeyCount);

        // Clipboard
        payload.addProperty("copyCount",         snapshot.copyCount);
        payload.addProperty("cutCount",          snapshot.cutCount);
        payload.addProperty("pasteCount",         snapshot.pasteCount);
        payload.addProperty("pastedCharCount",   snapshot.pastedCharCount);

        // Context switching
        payload.addProperty("fileSwitches",      snapshot.fileSwitchCount);

        // Active time & errors
        payload.addProperty("activeMinutes",     snapshot.activeMinutes);
        payload.addProperty("errors",            snapshot.errorCount);
        payload.addProperty("debugMinutes",      snapshot.debugMinutes);

        // AI Comprehension Struggle Index
        payload.addProperty("aiComprehensionStruggleCount", snapshot.aiComprehensionStruggleCount);
        payload.addProperty("aiCodeRejectionCount",          snapshot.aiCodeRejectionCount);
        payload.addProperty("aiPostInsertionErrorSpikes",    snapshot.aiPostInsertionErrorSpikes);

        // Temporal context
        payload.addProperty("isAfterHours",      snapshot.isAfterHours);
        payload.addProperty("isWeekend",         snapshot.isWeekend);

        payload.addProperty("timestamp",         snapshot.timestamp);
        return payload;
    }

    // ── Offline fallback (durable queue, merge-on-retry) ──────────────────────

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

    /**
     * Discards any locally queued (not-yet-delivered) telemetry batch for this
     * project. Called when the participant withdraws consent, so no further
     * attempt is made to send data collected before withdrawal. This only
     * affects data still on the local machine — see PRIVACY.md for the
     * documented process to request deletion of records already delivered
     * to the backend.
     */
    public void clearLocalQueue(@NotNull Project project) {
        clearOfflinePayload(project);
    }

    /**
     * Sums the numeric metric fields of any previously undelivered payload
     * into {@code newPayload}, keeping identity/boolean/session/timestamp
     * fields from the newest snapshot. This is what allows multiple
     * consecutive delivery failures to accumulate correctly instead of the
     * most recent failure silently discarding earlier queued counts.
     */
    private JsonObject mergeWithPendingOffline(@NotNull Project project, @NotNull JsonObject newPayload) {
        String pending = PasswordSafe.getInstance().getPassword(offlineQueueAttributes(project));
        if (pending == null || pending.isBlank()) return newPayload;

        try {
            JsonObject old = JsonParser.parseString(pending).getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : old.entrySet()) {
                String key = entry.getKey();
                JsonElement oldVal = entry.getValue();
                if (!newPayload.has(key)) {
                    newPayload.add(key, oldVal);
                    continue;
                }
                JsonElement newVal = newPayload.get(key);
                boolean bothNumeric = oldVal.isJsonPrimitive() && newVal.isJsonPrimitive()
                        && oldVal.getAsJsonPrimitive().isNumber() && newVal.getAsJsonPrimitive().isNumber();
                if (bothNumeric && !"timestamp".equals(key)) {
                    newPayload.addProperty(key, oldVal.getAsLong() + newVal.getAsLong());
                }
                // Non-numeric fields (identity hashes, sessionId, booleans,
                // timestamp) keep the newest value — only counts are summed.
            }
        } catch (Exception e) {
            // Corrupt/unreadable pending payload — drop it rather than block
            // all future telemetry; the current snapshot is still sent.
            LOG.warn("Discarding unreadable offline telemetry payload", e);
        }
        return newPayload;
    }
}
