package siatelemetryplugin.listener;

import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerEvent;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Tracks file/tab navigation and context switching events.
 * Guarded by the focus+consent gate.
 */
public class EditorActivityListener implements FileEditorManagerListener {

    @Override
    public void fileOpened(@NotNull FileEditorManager source, @NotNull VirtualFile file) {
        Project project = source.getProject();
        if (TelemetrySessionState.getInstance(project).isCollectionActive()) {
            TelemetryCollectorService.getInstance(project).incrementFileSwitches();
        }
    }

    @Override
    public void selectionChanged(@NotNull FileEditorManagerEvent event) {
        if (event.getNewFile() == null) return;
        Project project = event.getManager().getProject();
        if (TelemetrySessionState.getInstance(project).isCollectionActive()) {
            TelemetryCollectorService.getInstance(project).incrementFileSwitches();
        }
    }
}