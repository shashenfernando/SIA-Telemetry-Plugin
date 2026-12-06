package siatelemetryplugin.service;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Schedules the telemetry batch dispatch every 60 seconds (per requirements).
 * Flush also happens on IDE shutdown via AppShutdownListener.
 *
 * Implements {@link Disposable} so that closing an individual project (while
 * other projects/the IDE stay open) also cancels this project's scheduled
 * task. Without this, the 60s task would keep firing forever for a disposed
 * project — a thread/executor-task leak that previously relied solely on
 * {@code AppShutdownListener}'s app-exit-time cleanup, which never runs for a
 * project that is merely closed.
 */
@Service(Service.Level.PROJECT)
public final class TelemetrySchedulerService implements Disposable {

    /** Assessment-pending reminder check cadence: far less frequent than telemetry — a non-intrusive, infrequent check, not a repeated nag. */
    private static final long OLBI_REMINDER_CHECK_INTERVAL_MINUTES = 30;

    private final Project project;
    private volatile ScheduledFuture<?> scheduledTask;
    private volatile ScheduledFuture<?> olbiReminderTask;

    public TelemetrySchedulerService(@NotNull Project project) {
        this.project = project;
        startSyncScheduler();
        startOlbiReminderScheduler();
    }

    public void startSyncScheduler() {
        // Batch telemetry every 60 seconds as per project requirements
        scheduledTask = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay(() -> {
                    try {
                        BackendHttpService httpService = project.getService(BackendHttpService.class);
                        if (httpService != null && !project.isDisposed()) {
                            httpService.sendTelemetryPayload(project);
                        }
                    } catch (Exception ignored) {
                        // Background execution — exceptions are swallowed for resilience
                    }
                }, 60, 60, TimeUnit.SECONDS);
    }

    private void startOlbiReminderScheduler() {
        olbiReminderTask = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay(() -> {
                    try {
                        if (!project.isDisposed()) {
                            siatelemetryplugin.service.OlbiReminderService.getInstance(project).checkAndRemindAsync();
                        }
                    } catch (Exception ignored) {
                        // Background execution — exceptions are swallowed for resilience
                    }
                }, OLBI_REMINDER_CHECK_INTERVAL_MINUTES, OLBI_REMINDER_CHECK_INTERVAL_MINUTES, TimeUnit.MINUTES);
    }

    public void stopSyncScheduler() {
        ScheduledFuture<?> task = scheduledTask;
        if (task != null && !task.isCancelled()) {
            task.cancel(false); // false = don't interrupt running dispatch
        }
        ScheduledFuture<?> reminderTask = olbiReminderTask;
        if (reminderTask != null && !reminderTask.isCancelled()) {
            reminderTask.cancel(false);
        }
    }

    @Override
    public void dispose() {
        stopSyncScheduler();
    }
}