package siatelemetryplugin.service;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Shows a single, non-intrusive balloon reminder per pending assessment
 * period (never repeated for the same period, never shown for an
 * already-completed period, and never shown without active consent). Uses
 * only the verified {@code GET /api/v1/olbi/status} contract — the reminder
 * never computes period boundaries itself.
 */
@Service(Service.Level.PROJECT)
public final class OlbiReminderService {

    private static final String NOTIFICATION_GROUP_ID = "SiaTelemetryPlugin.Olbi";
    private static final String LAST_REMINDED_PERIOD_KEY = "sia.olbi.lastRemindedPeriodStart";

    private final Project project;

    public OlbiReminderService(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static OlbiReminderService getInstance(@NotNull Project project) {
        OlbiReminderService service = project.getService(OlbiReminderService.class);
        if (service == null) throw new IllegalStateException("OlbiReminderService is not initialized");
        return service;
    }

    /** Checked periodically (far less often than the 60s telemetry tick) by {@link TelemetrySchedulerService}. */
    public void checkAndRemindAsync() {
        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        if (!session.isConsentGiven() || session.isPaused()) return;

        String developerToken = AppSettingsState.getInstance().getDeveloperToken();
        if (developerToken == null || developerToken.isBlank()) return;

        OlbiService.getInstance(project).fetchStatus(developerToken).thenAccept(result -> {
            if (!result.isSuccess() || result.value() == null) return;
            OlbiModels.AssessmentStatus status = result.value();
            if (status.completed() || status.currentPeriodStart() == null) return;

            String lastReminded = PropertiesComponent.getInstance(project).getValue(LAST_REMINDED_PERIOD_KEY);
            if (status.currentPeriodStart().equals(lastReminded)) return; // already reminded for this period

            PropertiesComponent.getInstance(project).setValue(LAST_REMINDED_PERIOD_KEY, status.currentPeriodStart());
            notifyPending(status);
        });
    }

    private void notifyPending(@NotNull OlbiModels.AssessmentStatus status) {
        var group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID);
        if (group == null) return; // group not registered (e.g. headless/test mode) — never crash on a reminder
        group.createNotification(
                        "SIA Wellbeing Check-In Available",
                        "Your OLBI check-in is pending" + (status.currentPeriodDueDate() != null
                                ? " (due " + status.currentPeriodDueDate() + ")" : "") + ". Tools > SIA Telemetry > Take Wellbeing Check-In.",
                        NotificationType.INFORMATION)
                .notify(project);
    }

    /** Clears the reminder dedup marker (e.g. on consent withdrawal, so a new participant on this project is not skipped). */
    public void resetReminderState() {
        PropertiesComponent.getInstance(project).unsetValue(LAST_REMINDED_PERIOD_KEY);
    }
}
