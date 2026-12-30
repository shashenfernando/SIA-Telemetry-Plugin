package siatelemetryplugin.listener;

import com.intellij.ide.AppLifecycleListener;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.util.concurrency.AppExecutorUtil;
import siatelemetryplugin.service.BackendHttpService;
import siatelemetryplugin.service.TelemetrySchedulerService;
import siatelemetryplugin.state.TelemetrySessionState;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Hooks into IDE shutdown lifecycle.
 * On close: stops all schedulers and flushes remaining in-memory telemetry buffer to REST API.
 */
public class AppShutdownListener implements AppLifecycleListener {

    @Override
    public void appClosing() {
        Project[] openProjects = ProjectManager.getInstance().getOpenProjects();

        CountDownLatch flushLatch = new CountDownLatch(openProjects.length);

        for (Project project : openProjects) {
            if (project.isDisposed()) {
                flushLatch.countDown();
                continue;
            }

            // Stop scheduler first to prevent concurrent sends during flush
            TelemetrySchedulerService scheduler = project.getService(TelemetrySchedulerService.class);
            if (scheduler != null) {
                scheduler.stopSyncScheduler();
            }

            TelemetrySessionState session = TelemetrySessionState.getInstance(project);
            if (!session.isConsentGiven()) {
                flushLatch.countDown();
                continue;
            }

            // Flush remaining buffer asynchronously, but block IDE exit for max 8 seconds.
            // Deliberately flushes only ALREADY-QUEUED (complete, exactly-60s) observations
            // here — it must NOT capture a new snapshot of the still-in-progress window,
            // since that window has not yet reached its planned 60s boundary and would
            // therefore produce an invalid (too-short) observation duration.
            AppExecutorUtil.getAppExecutorService().execute(() -> {
                try {
                    BackendHttpService httpService = project.getService(BackendHttpService.class);
                    if (httpService != null) {
                        httpService.flushQueuedSnapshots(project);
                    }
                } catch (Exception ignored) {
                    // Best-effort flush on shutdown
                } finally {
                    flushLatch.countDown();
                }
            });
        }

        try {
            // Wait up to 8 seconds for all flushes to complete before IDE exits
            boolean completed = flushLatch.await(8, TimeUnit.SECONDS);
            if (!completed) {
                // Timed out — proceeding with IDE shutdown anyway
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

