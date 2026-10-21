package siatelemetryplugin.service;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Schedules the telemetry batch dispatch every 60 seconds (per requirements).
 * Flush also happens on IDE shutdown via AppShutdownListener.
 */
@Service(Service.Level.PROJECT)
public final class TelemetrySchedulerService {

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
}