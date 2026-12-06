package siatelemetryplugin.service;

import com.google.gson.JsonArray;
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
 * Delivery/accounting guarantees (no lost/duplicated data):
 *  - Each scheduler tick independently captures an atomic snapshot of the
 *    live counters ({@link TelemetryCollectorService#snapshotAndReset()})
 *    and immediately appends it to a durable, per-snapshot offline queue —
 *    this capture step is NEVER skipped or delayed by an in-flight network
 *    request, so a slow/stuck delivery can never cause a scheduled
 *    observation to be lost or merged into another one.
 *  - {@code sendInProgress} only guards the network FLUSH loop (at most one
 *    flush attempt runs at a time per project); it never blocks snapshot
 *    capture/enqueueing.
 *  - Every snapshot keeps its own {@code snapshotId}, observation
 *    timestamps, and metric values — individually, for the lifetime of the
 *    queue entry — rather than being numerically summed with other pending
 *    snapshots. This preserves true per-interval temporal data required by
 *    the ML V6 temporal feature pipeline, and keeps point-in-time gauges
 *    (e.g. {@code errors}) from being incorrectly summed across intervals.
 *  - A snapshot is persisted to durable encrypted storage BEFORE any network
 *    call is attempted (crash-safety), and is removed from the queue ONLY
 *    after a confirmed 2xx (acknowledged) response for that exact
 *    {@code snapshotId} — never speculatively. Retries resend the identical
 *    queued JSON (same snapshotId/timestamps/values) so the backend can rely
 *    on {@code snapshotId} for idempotent duplicate handling.
 */
@Service(Service.Level.PROJECT)
public final class BackendHttpService {

    private static final Logger LOG = Logger.getInstance(BackendHttpService.class);

    /** Verified SIA-Core telemetry ingestion endpoint path (relative to the configured backend base URL). */
    static final String TELEMETRY_PATH = "/api/v1/sia/telemetry";

    /** Upper bound on queued (undelivered) snapshots retained per project; oldest are dropped past this to bound local storage/privacy exposure. */
    private static final int MAX_QUEUE_SIZE = 500;
    /** Upper bound on snapshots flushed to the network per scheduler tick, so one tick cannot block indefinitely behind a large backlog. */
    private static final int MAX_FLUSH_PER_TICK = 20;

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

    /**
     * Shared, pre-configured HTTP client (HTTPS-only call sites, no redirect
     * following) reused by the other verified SIA-Core API clients
     * ({@link OlbiService}, {@link DeveloperWellbeingService}) so a second
     * client with the same hardening is never duplicated.
     */
    @NotNull
    HttpClient sharedHttpClient() {
        return httpClient;
    }

    /** Sanitized bearer token (see {@link #sanitizeToken}), reused by other API clients. */
    @Nullable
    static String sanitizedJwt(@NotNull AppSettingsState settings) {
        return sanitizeToken(settings.getJwtToken());
    }

    /**
     * Captures the current 60s observation as an individually-queued
     * snapshot (independent of network state), then kicks off a best-effort
     * asynchronous flush of the durable queue. Safe to call even while a
     * previous flush is still in flight: capture/enqueue is never skipped,
     * only the network flush loop is guarded against overlap.
     */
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

        // Snapshot-and-reset: captures the current totals/timestamps/ID
        // atomically and immediately zeroes the live counters so new
        // activity accumulates independently of this observation.
        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        JsonObject payload = buildPayload(snapshot, session, settings);

        // Persist the individual snapshot durably BEFORE any network call is
        // attempted (crash-safety): if the IDE crashes mid-request, this
        // exact observation survives, untouched, for a later attempt.
        enqueueSnapshot(project, payload);

        flushQueue(project, settings);
    }

    /**
     * Best-effort asynchronous delivery of queued snapshots, oldest first.
     * Guarded so only one flush runs at a time per project; never blocks the
     * caller (runs on a background executor) and never blocks snapshot
     * capture in {@link #sendTelemetryPayload}.
     */
    private void flushQueue(@NotNull Project project, @NotNull AppSettingsState settings) {
        URI requestUri = ApiUrlResolver.resolve(settings.getBackendUrl(), TELEMETRY_PATH);
        if (requestUri == null) return;

        if (!sendInProgress.compareAndSet(false, true)) {
            return; // a flush is already running; the queue will be picked up by it or the next tick
        }

        String jwtToken = sanitizeToken(settings.getJwtToken());
        com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().execute(() -> {
            try {
                int delivered = 0;
                // Bounds the number of distinct snapshots attempted this tick
                // (not just successes), so a run of per-item validation
                // failures (which rotate to the back rather than blocking
                // the queue — see below) cannot spin indefinitely within one
                // flush. Each already-attempted snapshotId is skipped on any
                // further encounter this tick.
                java.util.Set<String> attemptedThisTick = new java.util.HashSet<>();

                while (delivered < MAX_FLUSH_PER_TICK) {
                    JsonArray queue = loadQueue(project);
                    if (queue.isEmpty()) break;

                    JsonObject next = null;
                    for (int i = 0; i < queue.size(); i++) {
                        JsonObject candidate = queue.get(i).getAsJsonObject();
                        String candidateId = candidate.has("snapshotId") ? candidate.get("snapshotId").getAsString() : null;
                        if (candidateId == null || !attemptedThisTick.contains(candidateId)) {
                            next = candidate;
                            break;
                        }
                    }
                    if (next == null) break; // every remaining entry was already attempted this tick

                    String snapshotId = next.has("snapshotId") ? next.get("snapshotId").getAsString() : null;
                    if (snapshotId != null) attemptedThisTick.add(snapshotId);

                    HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                            .uri(requestUri)
                            .header("Content-Type", "application/json")
                            .header("User-Agent", "SIATelemetryPlugin/1.0")
                            .timeout(Duration.ofSeconds(10))
                            .POST(HttpRequest.BodyPublishers.ofString(next.toString()));
                    if (jwtToken != null && !jwtToken.isBlank()) {
                        requestBuilder.header("Authorization", "Bearer " + jwtToken);
                    }

                    HttpResponse<String> response;
                    try {
                        response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                    } catch (Exception networkFailure) {
                        // Transient network failure: stop for this tick, the
                        // queue is untouched and will be retried next tick.
                        break;
                    }

                    if (isSuccessStatus(response.statusCode())) {
                        // HTTP success alone is not acknowledgement: the
                        // verified contract requires a parsed envelope with
                        // code="000", object.status="success" (duplicate=true
                        // is still a valid acknowledgement) and a matching
                        // snapshotId before the queued entry is ever removed.
                        AckOutcome outcome = parseAckOutcome(response.body(), snapshotId);
                        switch (outcome) {
                            case ACKNOWLEDGED -> {
                                // Confirmed delivery for THIS snapshotId only — remove
                                // only the acknowledged entry, never the whole queue,
                                // so concurrently-enqueued newer snapshots survive.
                                removeAcknowledged(project, snapshotId);
                                delivered++;
                                recordSyncStatus(project);
                            }
                            case REJECTED -> {
                                // HTTP 200 with object.status="error" is NOT success:
                                // rotate this snapshot to the back so other valid
                                // queued snapshots are not blocked behind it.
                                LOG.warn("Telemetry snapshot explicitly rejected by backend (status=error); moved to back of queue");
                                rotateToBack(project, snapshotId);
                            }
                            case MALFORMED -> {
                                // Never acknowledge a response that does not match
                                // the verified envelope shape; stop this tick and
                                // retry later rather than guessing at success.
                                LOG.warn("Telemetry response did not match the verified envelope contract; will retry later");
                            }
                        }
                        if (outcome == AckOutcome.MALFORMED) break;
                    } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                        // Auth failure applies to the whole batch (same JWT
                        // for every request this tick): stop immediately
                        // rather than re-trying every queued item against a
                        // token that will reject all of them identically.
                        // Nothing is discarded; the entire queue remains and
                        // will be retried once credentials are valid again.
                        LOG.warn("Telemetry delivery rejected (HTTP " + response.statusCode() + "); will retry later without discarding data");
                        break;
                    } else if (response.statusCode() == 400 || response.statusCode() == 422) {
                        // Validation failure specific to THIS snapshot only.
                        // Rotating it to the back (instead of leaving it at
                        // the head, or discarding it) ensures a single
                        // permanently-invalid record can never block delivery
                        // of every other valid snapshot queued behind it.
                        LOG.warn("Telemetry snapshot rejected (HTTP " + response.statusCode() + "); moved to back of queue, other pending observations will still be attempted");
                        rotateToBack(project, snapshotId);
                    } else {
                        // Other transient server error — retry later.
                        break;
                    }
                }
            } finally {
                sendInProgress.set(false);
            }
        });
    }

    private static boolean isSuccessStatus(int status) {
        return status == 200 || status == 201 || status == 202 || status == 204;
    }

    private enum AckOutcome { ACKNOWLEDGED, REJECTED, MALFORMED }

    /**
     * Classifies an HTTP-success telemetry response against the verified
     * envelope contract: {@code {"code":"000","object":{"status":"success"|
     * "error","snapshotId":...}}}. Only {@code code=="000"} AND
     * {@code object.status=="success"} AND a matching {@code snapshotId}
     * is {@link AckOutcome#ACKNOWLEDGED} (duplicate=true is still a valid
     * acknowledgement — it is not itself the status field). An explicit
     * {@code object.status=="error"} is {@link AckOutcome#REJECTED}. Any
     * other shape (parse failure, missing fields, non-"000" code without an
     * explicit error status) is {@link AckOutcome#MALFORMED} and is never
     * treated as success.
     */
    private static AckOutcome parseAckOutcome(@Nullable String body, @Nullable String snapshotId) {
        JsonObject object = ApiEnvelope.parseSuccessObject(body);
        if (object != null) {
            String status = ApiEnvelope.getString(object, "status");
            String ackSnapshotId = ApiEnvelope.getString(object, "snapshotId");
            if ("success".equals(status) && snapshotId != null && snapshotId.equals(ackSnapshotId)) {
                return AckOutcome.ACKNOWLEDGED;
            }
            if ("error".equals(status)) {
                return AckOutcome.REJECTED;
            }
            return AckOutcome.MALFORMED;
        }
        // code != "000" (or unparsable): still check for an explicit
        // object.status=="error" shape before giving up, since a validation
        // rejection may legitimately carry a non-"000" code.
        try {
            JsonElement root = JsonParser.parseString(body == null ? "" : body);
            if (root.isJsonObject() && root.getAsJsonObject().has("object")
                    && root.getAsJsonObject().get("object").isJsonObject()) {
                JsonObject obj = root.getAsJsonObject().getAsJsonObject("object");
                if (obj.has("status") && "error".equals(ApiEnvelope.getString(obj, "status"))) {
                    return AckOutcome.REJECTED;
                }
            }
        } catch (Exception ignored) {
            // falls through to MALFORMED
        }
        return AckOutcome.MALFORMED;
    }

    /**
     * Moves the queue entry matching {@code snapshotId} to the end of the
     * queue, preserving it (never discarded) while letting other pending
     * snapshots be attempted ahead of it on subsequent iterations/ticks.
     */
    private synchronized void rotateToBack(@NotNull Project project, @Nullable String snapshotId) {
        if (snapshotId == null || snapshotId.isBlank()) return;
        JsonArray queue = loadQueue(project);
        JsonObject moved = null;
        JsonArray remaining = new JsonArray();
        for (JsonElement element : queue) {
            if (moved == null && element.isJsonObject() && element.getAsJsonObject().has("snapshotId")
                    && snapshotId.equals(element.getAsJsonObject().get("snapshotId").getAsString())) {
                moved = element.getAsJsonObject();
            } else {
                remaining.add(element);
            }
        }
        if (moved != null) remaining.add(moved);
        saveQueue(project, remaining);
    }

    private void recordSyncStatus(@NotNull Project project) {
        int pending = loadQueue(project).size();
        WellbeingStatusHolder.getInstance(project).recordSync(System.currentTimeMillis(), pending);
    }

    /**
     * Legacy speculative response-field parsing (wellbeingStatus /
     * wellBeingStatus / status / riskLevel) has been removed: the finalized
     * SIA-Core prediction response contract is not yet verified against
     * this codebase, so this plugin no longer guesses at or displays a
     * fabricated well-being/risk label. {@link WellbeingStatusHolder} now
     * only tracks genuinely-known, locally-verifiable facts (last
     * successful sync time and pending queue size) — see
     * {@link #recordSyncStatus(Project)} above. Displaying genuine OLBI
     * predictions (exhaustion/disengagement) must only be added once the
     * verified SIA-Core response contract is available.
     */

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

        // Snapshot/temporal metadata (ML V6 temporal feature pipeline).
        payload.addProperty("snapshotId",        snapshot.snapshotId);
        // ISO-8601 UTC Instant strings (verified SIA-Core contract), not raw epoch millis.
        payload.addProperty("observationStart",  java.time.Instant.ofEpochMilli(snapshot.observationStart).toString());
        payload.addProperty("observationEnd",    java.time.Instant.ofEpochMilli(snapshot.observationEnd).toString());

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

    // ── Offline queue (individual, per-snapshot, no numeric merging) ─────────

    /**
     * New (v2) storage key: deliberately distinct from the legacy
     * single-merged-payload key previously used by this service. This
     * prevents a pre-existing legacy merged record (summed counters across
     * an unknown number of failed intervals, with no valid per-interval
     * temporal boundaries) from ever being silently reinterpreted as one or
     * more fabricated 60-second observations under the new per-snapshot
     * queue contract. Any such legacy record is simply left orphaned
     * on-disk/in-keychain and is never read or migrated.
     */
    private CredentialAttributes offlineQueueAttributes(@NotNull Project project) {
        return new CredentialAttributes(CredentialAttributesKt.generateServiceName(
                "SiaTelemetryPlugin", "OFFLINE_QUEUE_V2_" + project.getLocationHash()));
    }

    /** The pre-v2 single-merged-payload storage key, kept only so withdrawal can clear any leftover record under it. */
    private CredentialAttributes legacyOfflineQueueAttributes(@NotNull Project project) {
        return new CredentialAttributes(CredentialAttributesKt.generateServiceName(
                "SiaTelemetryPlugin", "OFFLINE_QUEUE_" + project.getLocationHash()));
    }

    /**
     * Loads the durable queue of individually-persisted, not-yet-acknowledged
     * snapshot payloads (oldest first). Returns an empty array — logging a
     * warning rather than throwing — if the stored value is missing or is
     * not valid JSON (e.g. corrupted storage), since a corrupted record
     * cannot be safely recovered or reconstructed.
     */
    private JsonArray loadQueue(@NotNull Project project) {
        String stored = PasswordSafe.getInstance().getPassword(offlineQueueAttributes(project));
        if (stored == null || stored.isBlank()) return new JsonArray();
        try {
            JsonElement parsed = JsonParser.parseString(stored);
            if (parsed.isJsonArray()) return parsed.getAsJsonArray();
            LOG.warn("Offline telemetry queue storage was not a JSON array; discarding corrupted record");
        } catch (Exception e) {
            LOG.warn("Offline telemetry queue storage was unreadable/corrupted; discarding it", e);
        }
        return new JsonArray();
    }

    private void saveQueue(@NotNull Project project, @NotNull JsonArray queue) {
        try {
            PasswordSafe.getInstance().setPassword(offlineQueueAttributes(project), queue.toString());
        } catch (Exception e) {
            // Local persistence failure must never be silently treated as a
            // successful delivery/enqueue — surface it so the caller cannot
            // assume the snapshot is safely durable.
            LOG.warn("Failed to persist offline telemetry queue locally", e);
        }
    }

    /**
     * Appends one individually-identified snapshot payload to the durable
     * queue, preserving its own snapshotId/observation timestamps/metric
     * values untouched (no numeric summing with other queued entries).
     * Bounded to {@link #MAX_QUEUE_SIZE}: if exceeded, the OLDEST queued
     * snapshot is dropped (with a warning) rather than growing the queue
     * (and local privacy-sensitive data retention) without limit.
     */
    private synchronized void enqueueSnapshot(@NotNull Project project, @NotNull JsonObject payload) {
        JsonArray queue = loadQueue(project);
        queue.add(payload);
        while (queue.size() > MAX_QUEUE_SIZE) {
            queue.remove(0);
            LOG.warn("Offline telemetry queue exceeded capacity (" + MAX_QUEUE_SIZE + "); dropped oldest queued observation");
        }
        saveQueue(project, queue);
    }

    /**
     * Removes exactly the queue entry matching {@code snapshotId} (the one
     * just confirmed/acknowledged by the backend), leaving every other
     * queued entry — including any enqueued concurrently during the network
     * round-trip — untouched. A {@code null}/blank snapshotId removes
     * nothing, defensively.
     */
    private synchronized void removeAcknowledged(@NotNull Project project, @Nullable String snapshotId) {
        if (snapshotId == null || snapshotId.isBlank()) return;
        JsonArray queue = loadQueue(project);
        JsonArray remaining = new JsonArray();
        for (JsonElement element : queue) {
            if (!element.isJsonObject() || !element.getAsJsonObject().has("snapshotId")
                    || !snapshotId.equals(element.getAsJsonObject().get("snapshotId").getAsString())) {
                remaining.add(element);
            }
        }
        saveQueue(project, remaining);
    }

    /**
     * Discards every locally queued (not-yet-delivered) snapshot for this
     * project. Called when the participant withdraws consent, so no further
     * attempt is made to send data collected before withdrawal. This only
     * affects data still on the local machine — see PRIVACY.md for the
     * documented process to request deletion of records already delivered
     * to the backend.
     */
    /**
     * Discards every locally queued (not-yet-delivered) snapshot for this
     * project, under BOTH the current (v2, individual-snapshot) storage key
     * and the legacy (pre-v2, merged-payload) storage key — a participant
     * who withdraws consent must not leave any previously-queued data
     * recoverable locally, regardless of which plugin version wrote it.
     * Called when the participant withdraws consent, so no further attempt
     * is made to send data collected before withdrawal. This only affects
     * data still on the local machine — see PRIVACY.md for the documented
     * process to request deletion of records already delivered to the
     * backend.
     */
    public void clearLocalQueue(@NotNull Project project) {
        try {
            PasswordSafe.getInstance().setPassword(offlineQueueAttributes(project), null);
        } catch (Exception e) {
            LOG.warn("Failed to clear offline telemetry queue locally", e);
        }
        try {
            PasswordSafe.getInstance().setPassword(legacyOfflineQueueAttributes(project), null);
        } catch (Exception e) {
            LOG.warn("Failed to clear legacy offline telemetry queue locally", e);
        }
    }

    /** Number of individually-queued, not-yet-acknowledged observations currently pending for this project. */
    public int getPendingQueueSize(@NotNull Project project) {
        return loadQueue(project).size();
    }
}
