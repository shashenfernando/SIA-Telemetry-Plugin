package siatelemetryplugin.listener;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Plain-JUnit, platform-fixture-free tests for the pure numeric logic behind
 * {@code aiComprehensionStruggleCount} classification (median, configurable
 * multiplier, minimum-session-sample gating) and the active-inspection-time
 * idle-exclusion rule. These are SIMULATED unit tests of the extracted static
 * helpers in {@link AiInsertionTrackingService} — they do not exercise real
 * caret/document events, which require the IntelliJ Platform test fixtures
 * (see {@code TESTING.md} for the corresponding manual/integration scenarios
 * that exercise the real CaretListener/DocumentListener wiring end to end).
 */
public class AiInsertionTrackingServiceLogicTest {

    // ── Median computation ────────────────────────────────────────────────────

    @Test
    public void median_oddCount_returnsMiddleValue() {
        assertEquals(20.0, AiInsertionTrackingService.computeMedian(Arrays.asList(30L, 10L, 20L)), 0.0001);
    }

    @Test
    public void median_evenCount_returnsAverageOfMiddleTwo() {
        assertEquals(15.0, AiInsertionTrackingService.computeMedian(Arrays.asList(10L, 20L, 30L, 40L)), 0.0001);
    }

    @Test
    public void median_empty_returnsZero() {
        assertEquals(0.0, AiInsertionTrackingService.computeMedian(Collections.emptyList()), 0.0001);
    }

    // ── Struggle classification: minimum session samples (requirement D.5) ────

    @Test
    public void insufficientSessionData_doesNotClassifyAsStruggle() {
        // Only 2 prior completed inspections, minimum required is 3.
        List<Long> prior = Arrays.asList(5_000L, 6_000L);
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(prior, 100_000L, 3, 2.0);
        assertFalse("Must not classify as struggle with fewer than minSamples prior completed events", result);
    }

    @Test
    public void exactlyMinimumSessionData_doesClassify() {
        // Exactly 3 prior completed inspections (the configured minimum).
        List<Long> prior = Arrays.asList(5_000L, 6_000L, 5_500L); // median = 5500
        // 20000 > 5500 * 2.0 (11000) -> struggle
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(prior, 20_000L, 3, 2.0);
        assertTrue(result);
    }

    // ── Struggle classification: median * configurable multiplier (requirement D.4) ──

    @Test
    public void durationBelowMedianTimesMultiplier_doesNotClassify() {
        List<Long> prior = Arrays.asList(10_000L, 10_000L, 10_000L); // median = 10000
        // 15000 <= 10000 * 2.0 (20000) -> not a struggle
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(prior, 15_000L, 3, 2.0);
        assertFalse(result);
    }

    @Test
    public void durationAboveMedianTimesMultiplier_classifiesAsStruggle() {
        List<Long> prior = Arrays.asList(10_000L, 10_000L, 10_000L); // median = 10000
        // 21000 > 10000 * 2.0 (20000) -> struggle
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(prior, 21_000L, 3, 2.0);
        assertTrue(result);
    }

    @Test
    public void multiplierIsConfigurable_changesClassificationOutcome() {
        List<Long> prior = Arrays.asList(10_000L, 10_000L, 10_000L); // median = 10000
        long duration = 15_000L;
        // With multiplier 1.0, 15000 > 10000 -> struggle.
        assertTrue(AiInsertionTrackingService.shouldClassifyAsStruggle(prior, duration, 3, 1.0));
        // With multiplier 2.0, 15000 <= 20000 -> not a struggle.
        assertFalse(AiInsertionTrackingService.shouldClassifyAsStruggle(prior, duration, 3, 2.0));
    }

    @Test
    public void exactlyAtThreshold_isNotClassified_strictlyGreaterThanRequired() {
        List<Long> prior = Arrays.asList(10_000L, 10_000L, 10_000L); // median = 10000
        // Exactly 20000 == 10000 * 2.0: requirement is "exceeds", i.e. strictly greater than.
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(prior, 20_000L, 3, 2.0);
        assertFalse(result);
    }

    // ── Active-inspection idle exclusion (requirement D.2) ────────────────────

    @Test
    public void gapWithinThreshold_isCountedAsActive() {
        assertEquals(5_000L, AiInsertionTrackingService.activeDeltaForGap(5_000L, 15_000L));
    }

    @Test
    public void gapExceedingThreshold_isExcludedAsIdle() {
        assertEquals(0L, AiInsertionTrackingService.activeDeltaForGap(30_000L, 15_000L));
    }

    @Test
    public void gapExactlyAtThreshold_isStillCountedAsActive() {
        assertEquals(15_000L, AiInsertionTrackingService.activeDeltaForGap(15_000L, 15_000L));
    }

    @Test
    public void zeroOrNegativeGap_contributesNothing() {
        assertEquals(0L, AiInsertionTrackingService.activeDeltaForGap(0L, 15_000L));
        assertEquals(0L, AiInsertionTrackingService.activeDeltaForGap(-10L, 15_000L));
    }
}
