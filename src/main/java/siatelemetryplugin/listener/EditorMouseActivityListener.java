package siatelemetryplugin.listener;

import com.intellij.openapi.editor.event.EditorMouseEvent;
import com.intellij.openapi.editor.event.EditorMouseListener;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Detects mouse click activity inside editor to register user activity
 * for idle-burst detection. Requires project reference for focus gate.
 */
public class EditorMouseActivityListener implements EditorMouseListener {

    private final Project project;

    public EditorMouseActivityListener(@NotNull Project project) {
        this.project = project;
    }

    @Override
    public void mouseClicked(@NotNull EditorMouseEvent event) {
        if (project.isDisposed()) return;
        if (TelemetrySessionState.getInstance(project).isCollectionActive()) {
            TelemetryCollectorService.getInstance(project).registerUserActivity();
        }
    }
}