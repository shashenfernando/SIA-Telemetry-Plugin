package siatelemetryplugin.service;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Schedules the telemetry batch dispatch to fire exactly on each 60-second,
 * checkpoint-aligned observation-window boundary (see
 * {@link TelemetryCollectorService#peekCurrentWindowEnd()}), rather than on
 * a fixed-delay offset from the previous tick's completion. A fixed-delay
 * schedule accumulates drift over time (scheduler jitter, GC pauses, a slow
 * dispatch), which would violate the ML V6 contract's requirement that every
 * observation be exactly 60 seconds and end on a UTC 5-minute checkpoint.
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
    /** Set once {@link #stopSyncScheduler()} is called; prevents the self-rescheduling tick from reviving itself afterwards. */
    private volatile boolean stopped = false;

    public TelemetrySchedulerService(@NotNull Project project) {
        this.project = project;
        startSyncScheduler();
        startOlbiReminderScheduler();
    }

    public void startSyncScheduler() {
        scheduleNextTick();
    }

    /**
     * Schedules a single dispatch tick to fire at the exact planned
     * observation-window boundary (see {@link TelemetryCollectorService#peekCurrentWindowEnd()}),
     * then reschedules itself for the NEXT boundary once that tick runs.
     * This replaces the previous {@code scheduleWithFixedDelay(60, 60)}
     * approach: a fixed-delay schedule measures 60s from when the PREVIOUS
     * task finished running, so delays accumulate over time (scheduler
     * jitter, GC pauses, a slow dispatch) and the actual snapshot instants
     * drift away from exact 60-second, checkpoint-aligned boundaries. Here,
     * each tick is scheduled relative to the fixed, deterministic planned
     * boundary itself, so the observation window stays exactly 60 seconds
     * and 5-minute-checkpoint aligned no matter how late an individual tick
     * fires.
     */
    private void scheduleNextTick() {
        if (project.isDisposed() || stopped) return;

        TelemetryCollectorService collector = project.getService(TelemetryCollectorService.class);
        long delayMs = 0;
        if (collector != null) {
            delayMs = collector.peekCurrentWindowEnd() - System.currentTimeMillis();
        }
        if (delayMs < 0) delayMs = 0; // boundary already passed (e.g. first run) — fire immediately

        scheduledTask = AppExecutorUtil.getAppScheduledExecutorService()
                .schedule(() -> {
                    try {
                        BackendHttpService httpService = project.getService(BackendHttpService.class);
                        if (httpService != null && !project.isDisposed()) {
                            httpService.sendTelemetryPayload(project);
                        }
                    } catch (Exception ignored) {
                        // Background execution — exceptions are swallowed for resilience
                    } finally {
                        // Reschedule for the next boundary regardless of success/failure
                        // above, so a single failed/slow dispatch never stops future
                        // observation windows from being captured.
                        scheduleNextTick();
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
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
        stopped = true;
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