package siatelemetryplugin.service;

import com.google.gson.JsonObject;
import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Platform integration tests for {@link BackendHttpService} covering:
 *  - payload serialization correctness and privacy (every required field is
 *    present with the right value, and no raw-code/PII field ever appears),
 *  - the durable offline queue (persist/merge/clear) that guarantees no
 *    telemetry is lost or duplicated across delivery failures,
 *  - the overlapping-send guard.
 *
 * NOTE on scope: a full end-to-end test against a live SIA-Core endpoint
 * (real HTTPS network call, real retry-until-success) is intentionally NOT
 * included here — this plugin's test suite has no access to a running
 * SIA-Core instance, and the production code deliberately exposes no way to
 * redirect the backend URL at runtime (by design, to prevent an attacker or
 * misconfiguration from silently retargeting telemetry delivery). Instead,
 * the exact building blocks that together implement the "no loss, no
 * duplication" guarantee (buildPayload / mergeWithPendingOffline /
 * persist-then-clear-only-on-success) are exercised directly via reflection,
 * since they are private by design (see BackendHttpService class javadoc).
 * See API_CONTRACT_CHECKLIST.md for what remains "pending verification"
 * against the real backend.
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

    // ── Offline queue: no loss, no duplication across failures ────────────────

    public void testPersistThenReadRoundTripsThroughEncryptedQueue() throws Exception {
        invokePersistOfflinePayload("{\"addedLines\":5}");
        String stored = readOfflineQueueDirectly();
        assertEquals("{\"addedLines\":5}", stored);
    }

    public void testClearOfflinePayloadRemovesQueuedData() throws Exception {
        invokePersistOfflinePayload("{\"addedLines\":5}");
        invokeClearOfflinePayload();
        assertNull("Clearing must fully remove the queued payload", readOfflineQueueDirectly());
    }

    public void testMergeSumsNumericCountersAcrossConsecutiveFailures() throws Exception {
        invokePersistOfflinePayload("{\"addedLines\":5,\"errors\":1,\"sessionId\":\"old-session\",\"timestamp\":100}");

        JsonObject newPayload = new JsonObject();
        newPayload.addProperty("addedLines", 3);
        newPayload.addProperty("errors", 2);
        newPayload.addProperty("sessionId", "new-session");
        newPayload.addProperty("timestamp", 200);

        JsonObject merged = invokeMergeWithPendingOffline(newPayload);

        assertEquals("Numeric counters must accumulate across failed deliveries, never overwrite",
                8, merged.get("addedLines").getAsInt());
        assertEquals(3, merged.get("errors").getAsInt());
        assertEquals("Non-numeric fields must keep the newest value", "new-session", merged.get("sessionId").getAsString());
        assertEquals("timestamp must never be summed — it always reflects the newest batch",
                200, merged.get("timestamp").getAsLong());
    }

    public void testMergeWithNoPendingPayloadReturnsNewPayloadUnchanged() throws Exception {
        JsonObject newPayload = new JsonObject();
        newPayload.addProperty("addedLines", 3);

        JsonObject merged = invokeMergeWithPendingOffline(newPayload);
        assertEquals(3, merged.get("addedLines").getAsInt());
    }

    public void testCorruptPendingPayloadIsDiscardedRatherThanBlockingDelivery() throws Exception {
        invokePersistOfflinePayload("{not-valid-json");

        JsonObject newPayload = new JsonObject();
        newPayload.addProperty("addedLines", 7);

        JsonObject merged = invokeMergeWithPendingOffline(newPayload);
        assertEquals("An unreadable queued payload must be dropped, not block the current batch",
                7, merged.get("addedLines").getAsInt());
    }

    // ── Overlapping-send guard ─────────────────────────────────────────────────

    public void testOverlappingSendIsSkippedWithoutTouchingTheOfflineQueue() throws Exception {
        Field guardField = BackendHttpService.class.getDeclaredField("sendInProgress");
        guardField.setAccessible(true);
        AtomicBoolean guard = (AtomicBoolean) guardField.get(service);
        guard.set(true); // simulate a dispatch already in flight

        try {
            service.sendTelemetryPayload(getProject());
            assertNull("A skipped (overlapping) dispatch must not persist anything to the offline queue",
                    readOfflineQueueDirectly());
        } finally {
            guard.set(false);
        }
    }

    // ── Reflection helpers (production methods are intentionally private) ────

    private JsonObject invokeBuildPayload(TelemetryCollectorService.MetricsSnapshot snapshot) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("buildPayload",
                TelemetryCollectorService.MetricsSnapshot.class, TelemetrySessionState.class, AppSettingsState.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(service, snapshot, session, AppSettingsState.getInstance());
    }

    private JsonObject invokeMergeWithPendingOffline(JsonObject newPayload) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("mergeWithPendingOffline",
                com.intellij.openapi.project.Project.class, JsonObject.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(service, getProject(), newPayload);
    }

    private void invokePersistOfflinePayload(String json) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("persistOfflinePayload",
                com.intellij.openapi.project.Project.class, String.class);
        m.setAccessible(true);
        m.invoke(service, getProject(), json);
    }

    private void invokeClearOfflinePayload() throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("clearOfflinePayload",
                com.intellij.openapi.project.Project.class);
        m.setAccessible(true);
        m.invoke(service, getProject());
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
    }
}
