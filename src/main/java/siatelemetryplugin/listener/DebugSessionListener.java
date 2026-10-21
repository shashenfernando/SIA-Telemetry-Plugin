package siatelemetryplugin.listener;

import com.intellij.openapi.project.Project;
import com.intellij.xdebugger.XDebugSession;
import com.intellij.xdebugger.XDebuggerManagerListener;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Tracks debug session durations. Consent+focus gated.
 */
public class DebugSessionListener implements XDebuggerManagerListener {

    private final Project project;
    private volatile long debugStartTime = 0;

    public DebugSessionListener(@NotNull Project project) {
        this.project = project;
    }

    @Override
    public void currentSessionChanged(XDebugSession previousSession, XDebugSession currentSession) {
        if (project.isDisposed()) return;

        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        if (currentSession != null && debugStartTime == 0) {
            debugStartTime = System.currentTimeMillis();
        } else if (currentSession == null && debugStartTime > 0) {
            long sessionDurationMinutes = (System.currentTimeMillis() - debugStartTime) / 60_000L;
            if (TelemetrySessionState.getInstance(project).isCollectionActive()) {
                collector.addDebugMinutes((int) sessionDurationMinutes);
            }
            debugStartTime = 0;
        }
    }
}