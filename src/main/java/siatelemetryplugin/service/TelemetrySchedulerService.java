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

    private final Project project;
    private volatile ScheduledFuture<?> scheduledTask;

    public TelemetrySchedulerService(@NotNull Project project) {
        this.project = project;
        startSyncScheduler();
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

    public void stopSyncScheduler() {
        ScheduledFuture<?> task = scheduledTask;
        if (task != null && !task.isCancelled()) {
            task.cancel(false); // false = don't interrupt running dispatch
        }
    }

    @Override
    public void dispose() {
        stopSyncScheduler();
    }
}