package siatelemetryplugin.service;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import siatelemetryplugin.listener.AiInsertionTrackingService;
import siatelemetryplugin.state.TelemetrySessionState;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * IntelliJ Platform integration tests (run inside a lightweight in-memory
 * IDE fixture via {@link BasePlatformTestCase}) for {@link TelemetryCollectorService}:
 * consent gating, the 5-minute idle session boundary, snapshot-and-reset
 * accounting, and the independence of the three AI-related counters
 * (rejection / comprehension-struggle / post-insertion error spikes).
 *
 * These exercise the REAL project-level services (not mocks), including
 * {@link TelemetrySessionState} and {@link AiInsertionTrackingService}
 * (whose {@code resetSessionState()} is invoked on every session rotation).
 */
public class TelemetryCollectorServiceTest extends BasePlatformTestCase {

    private TelemetryCollectorService collector;
    private TelemetrySessionState session;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        collector = TelemetryCollectorService.getInstance(getProject());
        session = TelemetrySessionState.getInstance(getProject());
        // Fresh, consenting, focused, not-paused participant for each test.
        session.setSessionData("git@example.com", "jira@example.com", true);
        session.setWindowFocused(true);
        // The light test project (and its project-level services) is reused
        // across test methods in this class for performance, so counters
        // accumulated by a previous test must be explicitly cleared here —
        // otherwise tests would see carried-over state from prior methods.
        collector.snapshotAndReset();
        collector.setErrorCount(0);
    }

    public void testIncrementsAreNoOpsWithoutConsent() {
        session.setSessionData("", "", false); // withdraw
        collector.incrementAddedLines(5);
        collector.incrementDeletedLines(3);
        collector.recordAiAcceptance(2);
        collector.recordAiRejection();

        assertEquals("No lines should be recorded once consent is withdrawn", 0, collector.getAddedLines());
        assertEquals(0, collector.getDeletedLines());
        assertEquals(0, collector.getAiGeneratedLines());
        assertEquals(0, collector.getAiCodeRejectionCount());
    }

    public void testIncrementsAreNoOpsWhenPaused() {
        session.setPaused(true);
        collector.incrementAddedLines(4);
        assertEquals("Pausing must stop collection without requiring withdrawal", 0, collector.getAddedLines());
    }

    public void testIncrementsAreNoOpsWhenWindowUnfocused() {
        session.setWindowFocused(false);
        collector.incrementAddedLines(4);
        assertEquals("Collection must stop while the IDE window is not focused", 0, collector.getAddedLines());
    }

    public void testManualAndAiLinesAreTrackedSeparately() {
        collector.incrementAddedLines(3);     // manual path
        collector.recordAiAcceptance(5);       // AI path

        assertEquals(3, collector.getManualLinesAdded());
        assertEquals(5, collector.getAiGeneratedLines());
        assertEquals("addedLines must equal the sum of both classified sources", 8, collector.getAddedLines());
    }

    public void testUnattributedBulkInsertionDoesNotInflateManualOrAiCounts() {
        collector.recordUnattributedBulkInsertion(600, 50);

        assertEquals(0, collector.getManualLinesAdded());
        assertEquals(0, collector.getAiGeneratedLines());
        assertTrue("Ambiguous-origin insertions must be tracked separately, never forced into manual/AI",
                collector.getUnattributedLinesAdded() > 0);
    }

    public void testAiRejectionStruggleAndErrorSpikeCountersAreFullyIndependent() {
        collector.recordAiRejection();
        assertEquals(1, collector.getAiCodeRejectionCount());
        assertEquals("Rejection must never increment the struggle counter", 0, collector.getAiComprehensionStruggleCount());
        assertEquals("Rejection must never increment the error-spike counter", 0, collector.getAiPostInsertionErrorSpikes());

        collector.incrementAiComprehensionStruggleCount();
        assertEquals(1, collector.getAiComprehensionStruggleCount());
        assertEquals("Struggle must never increment the rejection counter", 1, collector.getAiCodeRejectionCount());
        assertEquals("Struggle must never increment the error-spike counter", 0, collector.getAiPostInsertionErrorSpikes());

        collector.incrementAiPostInsertionErrorSpikes();
        assertEquals(1, collector.getAiPostInsertionErrorSpikes());
        assertEquals("Error spike must never increment the rejection counter", 1, collector.getAiCodeRejectionCount());
        assertEquals("Error spike must never increment the struggle counter", 1, collector.getAiComprehensionStruggleCount());
    }

    public void testDeletingCodeNeverCountsAsAiRejection() {
        collector.recordAiAcceptance(4);
        collector.incrementDeletedLines(4); // developer deletes the just-accepted AI code

        assertEquals("Ordinary deletion of AI code must never be inferred as a rejection",
                0, collector.getAiCodeRejectionCount());
        assertEquals(4, collector.getDeletedLines());
    }

    public void testSnapshotAndResetZeroesAdditiveCountersButKeepsErrorGauge() {
        collector.incrementAddedLines(7);
        collector.incrementDeletedLines(2);
        collector.setErrorCount(3);

        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();

        assertEquals(7, snapshot.addedLines);
        assertEquals(2, snapshot.deletedLines);
        assertEquals(3, snapshot.errorCount);

        // Additive accumulators must be zeroed so the next batch starts clean
        // (no double counting of already-delivered-or-queued activity).
        assertEquals(0, collector.getAddedLines());
        assertEquals(0, collector.getDeletedLines());
        // The error count is a live point-in-time gauge, not an accumulator:
        // it must NOT be reset to zero, or the UI/backend would incorrectly
        // report "no errors" while real analyzer errors remain unresolved.
        assertEquals(3, collector.getErrorCount());
    }

    public void testSnapshotAndResetNeverLosesOrDuplicatesBetweenCalls() {
        collector.incrementAddedLines(5);
        TelemetryCollectorService.MetricsSnapshot first = collector.snapshotAndReset();
        collector.incrementAddedLines(9);
        TelemetryCollectorService.MetricsSnapshot second = collector.snapshotAndReset();

        assertEquals(5, first.addedLines);
        assertEquals(9, second.addedLines);
        assertEquals("A third snapshot with no new activity must be all zero (no duplication)",
                0, collector.snapshotAndReset().addedLines);
    }

    public void testEachSnapshotHasAUniqueStableSnapshotIdAndValidObservationWindow() {
        collector.incrementAddedLines(1);
        TelemetryCollectorService.MetricsSnapshot first = collector.snapshotAndReset();
        collector.incrementAddedLines(1);
        TelemetryCollectorService.MetricsSnapshot second = collector.snapshotAndReset();

        assertTrue("snapshotId must be present", first.snapshotId != null && !first.snapshotId.isBlank());
        assertNotEquals("Each snapshot must carry its own unique identifier", first.snapshotId, second.snapshotId);
        assertTrue("observationEnd must not precede observationStart", first.observationEnd >= first.observationStart);
        assertEquals("The next snapshot's observation window must start where the previous one ended",
                first.observationEnd, second.observationStart);
    }

    /**
     * Regression test for the known bug: periodic telemetry collection must
     * NOT be treated as developer activity, i.e. {@code snapshotAndReset()}
     * must never touch {@code lastActivityTimestamp}. Without this fix, a
     * 60s collection tick would silently reset the idle timer and could mask
     * a genuine developer idle period, preventing the 5-minute session
     * boundary from ever being reached.
     */
    public void testSnapshotAndResetDoesNotResetTheActivityIdleTimer() throws Exception {
        Field field = TelemetryCollectorService.class.getDeclaredField("lastActivityTimestamp");
        field.setAccessible(true);
        AtomicLong lastActivityTimestamp = (AtomicLong) field.get(collector);

        long backdated = System.currentTimeMillis() - (6 * 60 * 1000L);
        lastActivityTimestamp.set(backdated);

        collector.snapshotAndReset(); // periodic collection tick — must be a no-op on activity timing

        assertEquals("snapshotAndReset() must never update lastActivityTimestamp",
                backdated, lastActivityTimestamp.get());
    }

    /**
     * Verifies the 5-minute idle-gap session boundary WITHOUT a real-time
     * sleep: {@code lastActivityTimestamp} is backdated via reflection to
     * simulate the elapsed gap, exactly as the production code measures it
     * ({@code System.currentTimeMillis() - lastActivityTimestamp}).
     */
    public void testIdleGapAtOrAboveFiveMinutesStartsNewSession() throws Exception {
        String sessionIdBefore = collector.getSessionId();

        Field field = TelemetryCollectorService.class.getDeclaredField("lastActivityTimestamp");
        field.setAccessible(true);
        AtomicLong lastActivityTimestamp = (AtomicLong) field.get(collector);
        lastActivityTimestamp.set(System.currentTimeMillis() - (6 * 60 * 1000L)); // 6 minutes ago

        collector.incrementAddedLines(1); // triggers registerUserActivity()

        assertNotEquals("A >=5 minute idle gap must start a new session (new sessionId)",
                sessionIdBefore, collector.getSessionId());
    }

    public void testIdleGapBelowFiveMinutesDoesNotStartNewSession() throws Exception {
        String sessionIdBefore = collector.getSessionId();

        Field field = TelemetryCollectorService.class.getDeclaredField("lastActivityTimestamp");
        field.setAccessible(true);
        AtomicLong lastActivityTimestamp = (AtomicLong) field.get(collector);
        lastActivityTimestamp.set(System.currentTimeMillis() - (4 * 60 * 1000L)); // 4 minutes ago

        collector.incrementAddedLines(1);

        assertEquals("A <5 minute gap must remain within the same session",
                sessionIdBefore, collector.getSessionId());
    }

    /**
     * ML V6 contract: every observation must have EXACTLY 60 seconds
     * duration, regardless of the real wall-clock gap between consecutive
     * {@link TelemetryCollectorService#snapshotAndReset()} calls (which, in
     * this test, is effectively instantaneous — simulating a scheduler tick
     * that fired very late or very early due to jitter).
     */
    public void testObservationWindowIsAlwaysExactly60Seconds() {
        collector.snapshotAndReset(); // discard any partially-aligned first window from setUp()
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();

        assertEquals("Every observation must cover exactly 60 seconds",
                60_000L, snapshot.observationEnd - snapshot.observationStart);
    }

    /** ML V6 contract: observationStart/observationEnd must use whole-second precision. */
    public void testObservationTimestampsHaveWholeSecondPrecision() {
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();

        assertEquals("observationStart must be whole-second precision",
                0L, snapshot.observationStart % 1000L);
        assertEquals("observationEnd must be whole-second precision",
                0L, snapshot.observationEnd % 1000L);
    }

    /**
     * ML V6 contract: observationEnd must align with an exact UTC 5-minute
     * checkpoint. Since each window advances by exactly 60s from a
     * checkpoint-aligned start, every 5th consecutive window's end must
     * land exactly on a 5-minute (300s) UTC boundary.
     */
    public void testFifthConsecutiveObservationEndAlignsWithFiveMinuteCheckpoint() {
        TelemetryCollectorService.MetricsSnapshot snapshot = null;
        for (int i = 0; i < 5; i++) {
            snapshot = collector.snapshotAndReset();
        }
        assertEquals("The 5th consecutive 60s window must end exactly on a UTC 5-minute checkpoint",
                0L, (snapshot.observationEnd / 1000L) % 300L);
    }

    /**
     * ML V6 contract: observations must never overlap. Each window's start
     * must equal the previous window's end (already covered by
     * {@link #testEachSnapshotHasAUniqueStableSnapshotIdAndValidObservationWindow})
     * and, transitively across many consecutive windows, must never regress
     * or repeat a boundary.
     */
    public void testConsecutiveObservationWindowsNeverOverlap() {
        long previousEnd = collector.snapshotAndReset().observationEnd;
        for (int i = 0; i < 10; i++) {
            TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
            assertEquals("Each window must start exactly where the previous one ended (no gap, no overlap)",
                    previousEnd, snapshot.observationStart);
            assertTrue("Window end must strictly advance", snapshot.observationEnd > snapshot.observationStart);
            previousEnd = snapshot.observationEnd;
        }
    }

    /** ML V6 contract: activeMinutes must be within [0, 1] for a single 60s observation. */
    public void testActiveMinutesIsClampedToZeroOrOne() throws Exception {
        collector.snapshotAndReset(); // clean baseline

        Field field = TelemetryCollectorService.class.getDeclaredField("activeCodingSeconds");
        field.setAccessible(true);
        AtomicLong activeCodingSeconds = (AtomicLong) field.get(collector);
        activeCodingSeconds.set(500); // simulate drift/jitter accumulating far beyond 60s

        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        assertEquals("activeMinutes must never exceed 1 regardless of accumulated seconds",
                1, snapshot.activeMinutes);
    }

    /** ML V6 contract: debugMinutes must be within [0, 1] for a single 60s observation. */
    public void testDebugMinutesIsClampedToZeroOrOne() {
        collector.addDebugMinutes(1);
        collector.addDebugMinutes(1);
        collector.addDebugMinutes(1); // simulate multiple additions within one window

        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        assertEquals("debugMinutes must never exceed 1 within a single 60s observation",
                1, snapshot.debugMinutes);
    }

    public void testMetricsFromSeparateSessionsAreNotMixed() throws Exception {
        collector.incrementAddedLines(10);
        String firstSession = collector.getSessionId();

        // Force a session boundary.
        Field field = TelemetryCollectorService.class.getDeclaredField("lastActivityTimestamp");
        field.setAccessible(true);
        AtomicLong lastActivityTimestamp = (AtomicLong) field.get(collector);
        lastActivityTimestamp.set(System.currentTimeMillis() - (10 * 60 * 1000L));

        collector.incrementAddedLines(1); // crosses the boundary; starts a new session
        String secondSession = collector.getSessionId();
        assertNotEquals(firstSession, secondSession);

        // The running counters are flushed per batch (not per session) — this
        // test only asserts the session IDENTIFIER correctly distinguishes
        // the two sessions, so the backend can separate them even though the
        // client-side flush cadence is independent of the session boundary.
        TelemetryCollectorService.MetricsSnapshot snapshot = collector.snapshotAndReset();
        assertEquals(secondSession, snapshot.sessionId);
        assertNotEquals(firstSession, snapshot.sessionId);
    }
}
