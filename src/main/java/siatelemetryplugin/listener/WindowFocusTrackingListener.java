package siatelemetryplugin.listener;

import com.intellij.openapi.application.ApplicationActivationListener;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.wm.IdeFrame;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Listens for IDE application-level activation/deactivation events.
 * When the IDE loses focus (developer switched to Zoom, browser, etc.)
 * telemetry collection is paused to prevent skewing metrics.
 * Topic: com.intellij.openapi.application.ApplicationActivationListener
 */
public class WindowFocusTrackingListener implements ApplicationActivationListener {

    @Override
    public void applicationActivated(@NotNull IdeFrame ideFrame) {
        setFocusForAllProjects(true);
    }

    @Override
    public void applicationDeactivated(@NotNull IdeFrame ideFrame) {
        setFocusForAllProjects(false);
    }

    private void setFocusForAllProjects(boolean focused) {
        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            if (!project.isDisposed()) {
                TelemetrySessionState.getInstance(project).setWindowFocused(focused);
                // Application inactivity must exclude time from active AI-insertion
                // inspection windows (requirement D.2) — notify the tracker so it
                // can suspend/resume its caret-based accumulation accordingly.
                siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project)
                        .onApplicationFocusChanged(focused);
            }
        }
    }
}
