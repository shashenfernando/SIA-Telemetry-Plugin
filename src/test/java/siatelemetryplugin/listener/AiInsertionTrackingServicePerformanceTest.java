package siatelemetryplugin.listener;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;

import static org.junit.Assert.assertTrue;

/**
 * Performance/memory regression tests for {@link AiInsertionTrackingService}.
 *
 * These are NOT a substitute for the proposal's required JVM-profiler-based
 * CPU/heap benchmark (see PERFORMANCE.md) — they are fast, deterministic
 * JUnit checks that a specific previously-identified memory-growth bug stays
 * fixed: the per-session active-inspection-duration history must be bounded
 * (sliding window), not an unbounded list, since a single very long
 * continuously-active session (no 5-minute idle gap for hours) could
 * otherwise accumulate one entry per AI insertion for the whole IDE session.
 */
public class AiInsertionTrackingServicePerformanceTest extends BasePlatformTestCase {

    public void testSessionInspectionDurationHistoryIsBounded() throws Exception {
        AiInsertionTrackingService service = AiInsertionTrackingService.getInstance(getProject());

        Method recordMethod = AiInsertionTrackingService.class
                .getDeclaredMethod("recordCompletedInspection", long.class);
        recordMethod.setAccessible(true);

        // Simulate far more completed inspection events than the bound, all
        // with small, non-struggle-triggering durations so the call path
        // exercises only the bookkeeping, not the (unrelated) struggle logic.
        for (int i = 0; i < 1000; i++) {
            recordMethod.invoke(service, 100L + (i % 5));
        }

        Field durationsField = AiInsertionTrackingService.class
                .getDeclaredField("sessionInspectionDurationsMs");
        durationsField.setAccessible(true);
        Collection<?> durations = (Collection<?>) durationsField.get(service);

        assertTrue("Per-session inspection-duration history must be capped (sliding window) "
                        + "to avoid unbounded memory growth in a single long-running session, but had "
                        + durations.size() + " entries after 1000 completed inspections",
                durations.size() <= 200);
    }
}
