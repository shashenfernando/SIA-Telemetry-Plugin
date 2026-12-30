package siatelemetryplugin.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Platform integration tests for {@link BackendHttpService} covering:
 *  - payload serialization correctness and privacy (every required field is
 *    present with the right value, and no raw-code/PII field ever appears),
 *  - the durable, individually-identified offline snapshot queue
 *    (enqueue/ack-removal/clear) that guarantees no observation is lost,
 *    duplicated, or numerically merged with another interval.
 *
 * NOTE on scope: a full end-to-end test against a live SIA-Core endpoint
 * (real HTTPS network call, real retry-until-success) is intentionally NOT
 * included here — this plugin's test suite has no access to a running
 * SIA-Core instance, and the production code deliberately exposes no way to
 * redirect the backend URL at runtime. Instead, the building blocks
 * (buildPayload / enqueueSnapshot / loadQueue / removeAcknowledged) are
 * exercised directly via reflection, since they are private by design. See
 * API_CONTRACT_CHECKLIST.md for what remains "pending verification" against
 * the real backend.
 */
public class BackendHttpServiceTest extends BasePlatformTestCase {

    static {
        // Load application.local.properties so EmailHasher has a configured
        // pepper and AppSettingsState.getBackendUrl() resolves to a (fake,
        // non-production) https URL — mirrors the dev sandbox (`runIde`) flag.
        System.setProperty("sia.telemetry.env", "local");
    }

    private BackendHttpService service;
    private TelemetryCollectorService collector;
    private TelemetrySessionState session;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        service = BackendHttpService.getInstance(getProject());
        collector = TelemetryCollectorService.getInstance(getProject());
        session = TelemetrySessionState.getInstance(getProject());
        session.setSessionData("git@example.com", "jira@example.com", true);
        session.setWindowFocused(true);
        clearOfflineQueueDirectly();
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            clearOfflineQueueDirectly();
        } finally {
            super.tearDown();
        }
    }

    // ── Payload correctness & privacy ─────────────────────────────────────────

    public void testBuildPayloadIncludesEveryRequiredAttributeWithCorrectValue() throws Exception {
        collector.incrementAddedLines(4);
        collector.recordAiAcceptance(6);
        collector.recordUnattributedBulkInsertion(600, 10);
        collector.incrementDeletedLines(2);
        collector.setErrorCount(1);
        collector.incrementCopyCount();
        collector.incrementPasteCount(42);
        collector.incrementFileSwitches();
        collector.recordAiRejection();
        collector.incrementAiComprehensionStruggleCount();
        collector.incrementAiPostInsertionErrorSpikes();

        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        JsonObject payload = invokeBuildPayload(snapshot);

        assertEquals(snapshot.addedLines, payload.get("addedLines").getAsInt());
        assertEquals(snapshot.deletedLines, payload.get("deletedLines").getAsInt());
        assertEquals(snapshot.manualLinesAdded, payload.get("manualLinesAdded").getAsInt());
        assertEquals(snapshot.aiGeneratedLines, payload.get("aiGeneratedLines").getAsInt());
        assertEquals(snapshot.unattributedLinesAdded, payload.get("unattributedLinesAdded").getAsInt());
        assertEquals(snapshot.errorCount, payload.get("errors").getAsInt());
        assertEquals(snapshot.copyCount, payload.get("copyCount").getAsInt());
        assertEquals(snapshot.pasteCount, payload.get("pasteCount").getAsInt());
        assertEquals(snapshot.pastedCharCount, payload.get("pastedCharCount").getAsInt());
        assertEquals(snapshot.fileSwitchCount, payload.get("fileSwitches").getAsInt());
        assertEquals(snapshot.aiCodeRejectionCount, payload.get("aiCodeRejectionCount").getAsInt());
        assertEquals(snapshot.aiComprehensionStruggleCount, payload.get("aiComprehensionStruggleCount").getAsInt());
        assertEquals(snapshot.aiPostInsertionErrorSpikes, payload.get("aiPostInsertionErrorSpikes").getAsInt());
        assertEquals(snapshot.sessionId, payload.get("sessionId").getAsString());
        assertEquals("Each payload must carry its own stable snapshot identifier",
                snapshot.snapshotId, payload.get("snapshotId").getAsString());
        assertEquals("observationStart must be an ISO-8601 UTC Instant string per the verified contract",
                java.time.Instant.ofEpochMilli(snapshot.observationStart).toString(), payload.get("observationStart").getAsString());
        assertEquals("observationEnd must be an ISO-8601 UTC Instant string per the verified contract",
                java.time.Instant.ofEpochMilli(snapshot.observationEnd).toString(), payload.get("observationEnd").getAsString());
        assertTrue(payload.has("isAfterHours"));
        assertTrue(payload.has("isWeekend"));
        assertTrue(payload.has("timestamp"));
    }

    public void testPayloadNeverContainsRawCodeOrDisallowedFields() throws Exception {
        collector.incrementAddedLines(3);
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        JsonObject payload = invokeBuildPayload(snapshot);

        String json = payload.toString().toLowerCase();
        // Field names that must never appear — raw content, or removed
        // out-of-scope identity fields (smartwatch email removed per audit).
        String[] forbidden = {
                "sourcecode", "filepath", "variablename", "keystroke", "smartwatch", "rawtext", "snippet"
        };
        for (String token : forbidden) {
            assertFalse("Payload must never contain a '" + token + "' field", json.contains(token));
        }
        // Identity fields must be hashed (64 hex chars), never plain emails.
        assertFalse(json.contains("@example.com"));
    }

    public void testIdentityFieldsAreHashedNotPlainText() throws Exception {
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        JsonObject payload = invokeBuildPayload(snapshot);

        String gitEmailHash = payload.get("gitEmail").getAsString();
        assertEquals(64, gitEmailHash.length());
        assertTrue(gitEmailHash.matches("[0-9a-f]{64}"));
        assertFalse(gitEmailHash.contains("example.com"));
    }

    // ── Offline queue: individual snapshots, no numeric merging, no loss ──────

    public void testEnqueueThenLoadRoundTripsThroughEncryptedQueue() throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("snapshotId", "abc-123");
        payload.addProperty("addedLines", 5);
        invokeEnqueueSnapshot(payload);

        JsonArray queue = invokeLoadQueue();
        assertEquals(1, queue.size());
        assertEquals("abc-123", queue.get(0).getAsJsonObject().get("snapshotId").getAsString());
        assertEquals(5, queue.get(0).getAsJsonObject().get("addedLines").getAsInt());
    }

    public void testConsecutiveFailuresPreserveEachSnapshotIndependently() throws Exception {
        JsonObject first = new JsonObject();
        first.addProperty("snapshotId", "s1");
        first.addProperty("addedLines", 5);
        first.addProperty("errors", 1);
        invokeEnqueueSnapshot(first);

        JsonObject second = new JsonObject();
        second.addProperty("snapshotId", "s2");
        second.addProperty("addedLines", 3);
        second.addProperty("errors", 2);
        invokeEnqueueSnapshot(second);

        JsonArray queue = invokeLoadQueue();
        assertEquals("Each failed observation must remain queued as its own interval, never summed",
                2, queue.size());
        assertEquals(5, queue.get(0).getAsJsonObject().get("addedLines").getAsInt());
        assertEquals(3, queue.get(1).getAsJsonObject().get("addedLines").getAsInt());
        assertEquals("Point-in-time error gauges must never be summed across intervals",
                1, queue.get(0).getAsJsonObject().get("errors").getAsInt());
    }

    public void testRemoveAcknowledgedRemovesOnlyTheMatchingSnapshot() throws Exception {
        JsonObject first = new JsonObject();
        first.addProperty("snapshotId", "s1");
        invokeEnqueueSnapshot(first);
        JsonObject second = new JsonObject();
        second.addProperty("snapshotId", "s2");
        invokeEnqueueSnapshot(second);

        invokeRemoveAcknowledged("s1");

        JsonArray queue = invokeLoadQueue();
        assertEquals(1, queue.size());
        assertEquals("s2", queue.get(0).getAsJsonObject().get("snapshotId").getAsString());
    }

    public void testClearLocalQueueRemovesAllQueuedData() throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("snapshotId", "s1");
        invokeEnqueueSnapshot(payload);

        service.clearLocalQueue(getProject());

        assertNull("Clearing must fully remove the queued data", readOfflineQueueDirectly());
    }

    public void testClearLocalQueueAlsoRemovesLegacyMergedPayloadStorage() throws Exception {
        // Simulate a leftover pre-v2 merged payload record under the legacy key.
        CredentialAttributes legacyAttrs = legacyOfflineQueueAttributes();
        PasswordSafe.getInstance().setPassword(legacyAttrs, "{\"addedLines\":42}");

        service.clearLocalQueue(getProject());

        assertNull("Withdrawal must clear any leftover legacy-format queued data too",
                PasswordSafe.getInstance().getPassword(legacyAttrs));
    }

    public void testRotateToBackPreservesSnapshotButLetsOthersBeAttemptedFirst() throws Exception {
        JsonObject first = new JsonObject();
        first.addProperty("snapshotId", "s1");
        invokeEnqueueSnapshot(first);
        JsonObject second = new JsonObject();
        second.addProperty("snapshotId", "s2");
        invokeEnqueueSnapshot(second);

        invokeRotateToBack("s1");

        JsonArray queue = invokeLoadQueue();
        assertEquals("A rotated (per-item validation failure) snapshot must never be discarded",
                2, queue.size());
        assertEquals("The rotated snapshot must move behind other pending snapshots",
                "s2", queue.get(0).getAsJsonObject().get("snapshotId").getAsString());
        assertEquals("s1", queue.get(1).getAsJsonObject().get("snapshotId").getAsString());
    }

    public void testCorruptQueueStorageIsDiscardedRatherThanBlockingDelivery() throws Exception {
        PasswordSafe.getInstance().setPassword(offlineQueueAttributes(), "{not-valid-json");

        JsonArray queue = invokeLoadQueue();
        assertTrue("An unreadable queue must be treated as empty, not block future telemetry", queue.isEmpty());
    }

    public void testQueueIsBoundedAndDropsOldestWhenCapacityExceeded() throws Exception {
        int max = readMaxQueueSize();
        for (int i = 0; i < max + 5; i++) {
            JsonObject payload = new JsonObject();
            payload.addProperty("snapshotId", "s" + i);
            invokeEnqueueSnapshot(payload);
        }
        JsonArray queue = invokeLoadQueue();
        assertEquals("Queue must be bounded to MAX_QUEUE_SIZE", max, queue.size());
        assertEquals("The oldest entries must be dropped first, not the newest",
                "s5", queue.get(0).getAsJsonObject().get("snapshotId").getAsString());
    }

    public void testAckOutcomeAcknowledgesOnlyMatchingSnapshotIdWithSuccessEnvelope() throws Exception {
        String body = "{\"code\":\"000\",\"object\":{\"status\":\"success\",\"message\":\"Observation recorded\"," +
                "\"snapshotId\":\"obs-1\",\"duplicate\":false,\"availableAt\":\"2026-12-06T10:01:05Z\"}}";
        assertEquals("ACKNOWLEDGED", invokeParseAckOutcome(body, "obs-1").toString());
    }

    public void testAckOutcomeTreatsDuplicateTrueAsValidAcknowledgement() throws Exception {
        String body = "{\"code\":\"000\",\"object\":{\"status\":\"success\",\"snapshotId\":\"obs-1\",\"duplicate\":true}}";
        assertEquals("ACKNOWLEDGED", invokeParseAckOutcome(body, "obs-1").toString());
    }

    public void testAckOutcomeRejectsOnSnapshotIdMismatch() throws Exception {
        String body = "{\"code\":\"000\",\"object\":{\"status\":\"success\",\"snapshotId\":\"obs-OTHER\"}}";
        assertEquals("MALFORMED", invokeParseAckOutcome(body, "obs-1").toString());
    }

    public void testAckOutcomeRejectsHttp200WithErrorStatus() throws Exception {
        String body = "{\"code\":\"000\",\"object\":{\"status\":\"error\",\"snapshotId\":\"obs-1\"}}";
        assertEquals("REJECTED", invokeParseAckOutcome(body, "obs-1").toString());
    }

    public void testAckOutcomeNeverAcknowledgesMalformedResponse() throws Exception {
        assertEquals("MALFORMED", invokeParseAckOutcome("not json", "obs-1").toString());
        assertEquals("MALFORMED", invokeParseAckOutcome("{}", "obs-1").toString());
        assertEquals("MALFORMED", invokeParseAckOutcome("{\"code\":\"999\",\"object\":{\"status\":\"success\"}}", "obs-1").toString());
    }

    public void testRetryPreservesOriginalObservationTimestamps() throws Exception {
        long originalStart = 1_700_000_000_000L;
        long originalEnd = originalStart + 60_000L;
        JsonObject payload = new JsonObject();
        payload.addProperty("snapshotId", "retry-1");
        payload.addProperty("observationStart", java.time.Instant.ofEpochMilli(originalStart).toString());
        payload.addProperty("observationEnd", java.time.Instant.ofEpochMilli(originalEnd).toString());
        invokeEnqueueSnapshot(payload);

        // Simulate a failed delivery attempt being retried: the entry is
        // rotated to the back of the queue, but its JSON content (including
        // the original observation timestamps) must be byte-for-byte
        // unchanged — a retry must never regenerate or shift timestamps.
        invokeRotateToBack("retry-1");

        JsonArray queue = invokeLoadQueue();
        assertEquals(1, queue.size());
        JsonObject requeued = queue.get(0).getAsJsonObject();
        assertEquals("Retried snapshot must keep its original observationStart",
                java.time.Instant.ofEpochMilli(originalStart).toString(), requeued.get("observationStart").getAsString());
        assertEquals("Retried snapshot must keep its original observationEnd",
                java.time.Instant.ofEpochMilli(originalEnd).toString(), requeued.get("observationEnd").getAsString());
        assertEquals("retry-1", requeued.get("snapshotId").getAsString());
    }

    // ── Shutdown handling & consent withdrawal ────────────────────────────────

    public void testFlushQueuedSnapshotsDoesNotCaptureANewPartialWindowSnapshot() throws Exception {
        collector.incrementAddedLines(3); // activity in the still-in-progress window

        service.flushQueuedSnapshots(getProject());

        // The live, in-progress window's counters must be left completely
        // untouched (not captured/reset) — flushing on shutdown must only
        // deliver already-completed, exactly-60s observations, never
        // fabricate a short one from whatever is currently accumulating.
        assertEquals("Shutdown flush must not reset in-progress counters",
                3, collector.getAddedLines());
    }

    public void testFlushQueuedSnapshotsIsNoOpAfterConsentWithdrawn() throws Exception {
        JsonObject payload = new JsonObject();
        payload.addProperty("snapshotId", "s1");
        invokeEnqueueSnapshot(payload);

        session.revokeConsent();
        service.flushQueuedSnapshots(getProject());

        // Queue must be left exactly as-is (no attempt to transmit after
        // consent withdrawal) — same guarantee as sendTelemetryPayload.
        JsonArray queue = invokeLoadQueue();
        assertEquals(1, queue.size());
        assertEquals("s1", queue.get(0).getAsJsonObject().get("snapshotId").getAsString());
    }

    public void testSendTelemetryPayloadIsNoOpAfterConsentWithdrawn() throws Exception {
        session.revokeConsent();

        service.sendTelemetryPayload(getProject());

        // Nothing should have been queued: consent withdrawal must block the
        // snapshot+enqueue+flush pipeline entirely.
        JsonArray queue = invokeLoadQueue();
        assertTrue("No telemetry may be queued/sent once consent is withdrawn", queue.isEmpty());
    }

    // ── Reflection helpers (production methods/constants are intentionally private) ──

    private Object invokeParseAckOutcome(String body, String snapshotId) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("parseAckOutcome", String.class, String.class);
        m.setAccessible(true);
        return m.invoke(null, body, snapshotId);
    }

    private int readMaxQueueSize() throws Exception {
        Field f = BackendHttpService.class.getDeclaredField("MAX_QUEUE_SIZE");
        f.setAccessible(true);
        return f.getInt(null);
    }

    private JsonObject invokeBuildPayload(TelemetryCollectorService.MetricsSnapshot snapshot) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("buildPayload",
                TelemetryCollectorService.MetricsSnapshot.class, TelemetrySessionState.class, AppSettingsState.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(service, snapshot, session, AppSettingsState.getInstance());
    }

    private void invokeEnqueueSnapshot(JsonObject payload) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("enqueueSnapshot",
                com.intellij.openapi.project.Project.class, JsonObject.class);
        m.setAccessible(true);
        m.invoke(service, getProject(), payload);
    }

    private JsonArray invokeLoadQueue() throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("loadQueue", com.intellij.openapi.project.Project.class);
        m.setAccessible(true);
        return (JsonArray) m.invoke(service, getProject());
    }

    private void invokeRemoveAcknowledged(String snapshotId) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("removeAcknowledged",
                com.intellij.openapi.project.Project.class, String.class);
        m.setAccessible(true);
        m.invoke(service, getProject(), snapshotId);
    }

    private void invokeRotateToBack(String snapshotId) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("rotateToBack",
                com.intellij.openapi.project.Project.class, String.class);
        m.setAccessible(true);
        m.invoke(service, getProject(), snapshotId);
    }

    private CredentialAttributes legacyOfflineQueueAttributes() throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("legacyOfflineQueueAttributes",
                com.intellij.openapi.project.Project.class);
        m.setAccessible(true);
        return (CredentialAttributes) m.invoke(service, getProject());
    }

    private CredentialAttributes offlineQueueAttributes() throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("offlineQueueAttributes",
                com.intellij.openapi.project.Project.class);
        m.setAccessible(true);
        return (CredentialAttributes) m.invoke(service, getProject());
    }

    private String readOfflineQueueDirectly() throws Exception {
        return PasswordSafe.getInstance().getPassword(offlineQueueAttributes());
    }

    private void clearOfflineQueueDirectly() throws Exception {
        PasswordSafe.getInstance().setPassword(offlineQueueAttributes(), null);
        PasswordSafe.getInstance().setPassword(legacyOfflineQueueAttributes(), null);
    }
}
