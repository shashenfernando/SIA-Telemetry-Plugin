package siatelemetryplugin.service;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.lang.reflect.Field;
import java.util.concurrent.ScheduledFuture;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for a previously-identified resource leak:
 * {@link TelemetrySchedulerService} runs a 60-second repeating scheduled
 * task per project. Before this fix, closing a single project (without
 * exiting the whole IDE) never cancelled that task — only
 * {@code AppShutdownListener}'s IDE-exit hook did — so the task would keep
 * firing forever against a disposed project for as long as the IDE process
 * stayed up (e.g. other projects still open). Making the service implement
 * {@link com.intellij.openapi.Disposable} lets the platform cancel it
 * automatically as part of normal project-level service disposal.
 */
public class TelemetrySchedulerServiceDisposalTest extends BasePlatformTestCase {

    public void testDisposeCancelsScheduledTask() throws Exception {
        TelemetrySchedulerService scheduler = getProject().getService(TelemetrySchedulerService.class);
        assertNotNull(scheduler);

        Field taskField = TelemetrySchedulerService.class.getDeclaredField("scheduledTask");
        taskField.setAccessible(true);
        ScheduledFuture<?> task = (ScheduledFuture<?>) taskField.get(scheduler);
        assertNotNull("Scheduler must have started its repeating task", task);
        assertTrue(!task.isCancelled());

        scheduler.dispose();

        ScheduledFuture<?> taskAfterDispose = (ScheduledFuture<?>) taskField.get(scheduler);
        assertTrue("dispose() must cancel the scheduled task to prevent it firing "
                        + "forever against a project that is no longer open",
                taskAfterDispose.isCancelled());
    }
}
