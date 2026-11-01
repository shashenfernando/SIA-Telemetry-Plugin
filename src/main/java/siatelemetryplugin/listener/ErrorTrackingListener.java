package siatelemetryplugin.listener;

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.impl.DocumentMarkupModel;
import com.intellij.openapi.editor.markup.MarkupModel;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Tracks real-time error counts via IntelliJ's daemon analysis pass.
 * Focus + consent gated.
 */
public class ErrorTrackingListener implements DaemonCodeAnalyzer.DaemonListener {

    /**
     * Modern IntelliJ SDK DaemonListener method signature.
     * Counts all errors across all open editors in all active projects.
     */
    @Override
    public void daemonFinished() {
        // Group editors by project and count total errors per project
        java.util.Map<Project, Integer> projectErrors = new java.util.HashMap<>();

        for (Editor editor : EditorFactory.getInstance().getAllEditors()) {
            Project project = editor.getProject();
            if (project == null || project.isDisposed() || editor.isDisposed()) continue;
            if (!TelemetrySessionState.getInstance(project).isCollectionActive()) continue;

            MarkupModel markupModel = DocumentMarkupModel.forDocument(
                    editor.getDocument(), project, false);
            if (markupModel == null) continue;

            int editorErrors = 0;
            for (RangeHighlighter highlighter : markupModel.getAllHighlighters()) {
                Object tooltip = highlighter.getErrorStripeTooltip();
                if (tooltip instanceof HighlightInfo info) {
                    if (info.getSeverity() == HighlightSeverity.ERROR) {
                        editorErrors++;
                    }
                }
            }

            // Accumulate errors for this project
            projectErrors.merge(project, editorErrors, Integer::sum);
        }

        // Update each project's error count with the total
        for (java.util.Map.Entry<Project, Integer> entry : projectErrors.entrySet()) {
            Project project = entry.getKey();
            int count = entry.getValue();
            TelemetryCollectorService.getInstance(project).setErrorCount(count);
            // Independently notify the AI-struggle tracker so it can evaluate
            // post-insertion error spikes with a per-insertion baseline/window
            // (see AiInsertionTrackingService.onErrorCountChanged).
            siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project).onErrorCountChanged(count);
        }
    }
}