package siatelemetryplugin.listener;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the pure classification logic in
 * {@link AiInsertionTrackingService} (median computation and
 * struggle-threshold decision), extracted as package-private static methods
 * specifically so they can be exercised without any IntelliJ Platform test
 * fixtures (no Project/Editor/Document required).
 */
class AiInsertionTrackingServiceStruggleTest {

    @Test
    void computeMedianOfOddSizedList() {
        assertEquals(5.0, AiInsertionTrackingService.computeMedian(Arrays.asList(1L, 5L, 9L)));
    }

    @Test
    void computeMedianOfEvenSizedList() {
        assertEquals(4.5, AiInsertionTrackingService.computeMedian(Arrays.asList(1L, 8L, 2L, 7L)));
    }

    @Test
    void computeMedianIsOrderIndependent() {
        double unsorted = AiInsertionTrackingService.computeMedian(Arrays.asList(9L, 1L, 5L));
        double sorted = AiInsertionTrackingService.computeMedian(Arrays.asList(1L, 5L, 9L));
        assertEquals(sorted, unsorted);
    }

    @Test
    void computeMedianOfEmptyListIsZero() {
        assertEquals(0.0, AiInsertionTrackingService.computeMedian(Collections.emptyList()));
    }

    @Test
    void noStruggleClassifiedBelowMinimumSampleSize() {
        List<Long> priorDurations = Arrays.asList(1000L, 1200L); // only 2 samples
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(priorDurations, 10_000L, 3, 2.0);
        assertFalse(result, "Must not classify a struggle until the minimum session sample size is reached");
    }

    @Test
    void noStruggleClassifiedWhenDurationBelowThreshold() {
        List<Long> priorDurations = Arrays.asList(1000L, 1200L, 900L, 1100L);
        // Median ~1050ms * 2.0 multiplier = 2100ms threshold; 1500ms is below it.
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(priorDurations, 1500L, 3, 2.0);
        assertFalse(result);
    }

    @Test
    void struggleClassifiedWhenDurationExceedsMedianTimesMultiplier() {
        List<Long> priorDurations = Arrays.asList(1000L, 1200L, 900L, 1100L);
        // Median ~1050ms * 2.0 multiplier = 2100ms threshold; 5000ms exceeds it.
        boolean result = AiInsertionTrackingService.shouldClassifyAsStruggle(priorDurations, 5000L, 3, 2.0);
        assertTrue(result);
    }

    @Test
    void thresholdIsExclusiveAtExactBoundary() {
        List<Long> priorDurations = Arrays.asList(1000L, 1000L, 1000L); // median = 1000
        // Exactly at median * multiplier must NOT classify (requires strictly greater than).
        boolean atBoundary = AiInsertionTrackingService.shouldClassifyAsStruggle(priorDurations, 2000L, 3, 2.0);
        assertFalse(atBoundary);
        boolean justAbove = AiInsertionTrackingService.shouldClassifyAsStruggle(priorDurations, 2001L, 3, 2.0);
        assertTrue(justAbove);
    }
}
