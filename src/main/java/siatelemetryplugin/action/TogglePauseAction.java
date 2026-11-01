package siatelemetryplugin.action;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Visible, always-reachable (Tools menu) toggle that lets a participant
 * immediately pause or resume telemetry collection without withdrawing
 * consent or losing their stored identity/preferences.
 *
 * This addresses the blocking consent-dialog issue: participants must have
 * a documented, discoverable way to stop collection at any time, not only
 * at IDE startup.
 */
public class TogglePauseAction extends AnAction {

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        boolean enabled = project != null && TelemetrySessionState.getInstance(project).isConsentGiven();
        e.getPresentation().setEnabledAndVisible(enabled);
        if (enabled) {
            boolean paused = TelemetrySessionState.getInstance(project).isPaused();
            e.getPresentation().setText(paused ? "Resume Telemetry Collection" : "Pause Telemetry Collection");
        }
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) return;

        TelemetrySessionState state = TelemetrySessionState.getInstance(project);
        boolean newPausedState = !state.isPaused();
        state.setPaused(newPausedState);

        if (newPausedState) {
            // Discard any in-flight AI-insertion inspection windows and the
            // per-session median without counting them — pausing must not let
            // a later resume silently resume an inspection window that spanned
            // the pause (requirement: reset on pause).
            siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project).resetSessionState();
        }

        Messages.showInfoMessage(project,
                newPausedState
                        ? "Telemetry collection is now paused. No activity will be recorded or sent " +
                          "until you select \"Resume Telemetry Collection\" from Tools > SIA Telemetry."
                        : "Telemetry collection has resumed.",
                "SIA Telemetry");
    }
}
