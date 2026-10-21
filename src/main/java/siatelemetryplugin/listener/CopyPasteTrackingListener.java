package siatelemetryplugin.listener;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.AnActionResult;
import com.intellij.openapi.actionSystem.ex.AnActionListener;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Intercepts Copy, Cut, and Paste IDE actions to track clipboard modification dynamics.
 */
public class CopyPasteTrackingListener implements AnActionListener {

    @Override
    public void afterActionPerformed(@NotNull AnAction action,
                                     @NotNull AnActionEvent event,
                                     @NotNull AnActionResult result) {
        String actionId = getActionId(action);
        if (actionId == null) return;

        Project project = event.getProject();
        if (project == null || project.isDisposed()) return;

        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        if (!session.isCollectionActive()) return;

        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        switch (actionId) {
            case "$Copy":
            case "CopyAction":
            case "EditorCopy":
                collector.incrementCopyCount();
                break;
            case "$Cut":
            case "CutAction":
            case "EditorCut":
                collector.incrementCutCount();
                break;
            case "$Paste":
            case "PasteAction":
            case "EditorPaste":
                // Mark paste FIRST so DocumentChangeListener sees the flag
                // before the document event fires, preventing AI mis-classification
                collector.markPasteEvent();
                Editor editor = event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR);
                int pastedChars = 0;
                if (editor != null) {
                    String clipboard = getClipboardText();
                    if (clipboard != null) {
                        pastedChars = clipboard.length();
                    }
                }
                collector.incrementPasteCount(pastedChars);
                break;
            default:
                break;
        }
    }

    private String getActionId(@NotNull AnAction action) {
        try {
            return com.intellij.openapi.actionSystem.ActionManager.getInstance().getId(action);
        } catch (Exception e) {
            return null;
        }
    }

    private String getClipboardText() {
        try {
            java.awt.datatransfer.Transferable transferable =
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (transferable != null && transferable.isDataFlavorSupported(
                    java.awt.datatransfer.DataFlavor.stringFlavor)) {
                return (String) transferable.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor);
            }
        } catch (Exception ignored) {
            // Clipboard access may fail in headless or restricted environments
        }
        return null;
    }
}
