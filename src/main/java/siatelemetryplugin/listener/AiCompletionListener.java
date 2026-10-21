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

import java.util.Set;

/**
 * Silently tracks developer behaviour around AI inline code completions.
 *
 * Three behaviours are tracked without any UI or popups:
 *
 *  1. AI GENERATED  — an AI inline suggestion was inserted into the editor
 *                     (developer pressed Tab/Enter to accept it from the
 *                     completion popup). Increments {@code aiGeneratedLines}.
 *
 *  2. AI ACCEPTED   — developer continues coding after the insertion without
 *                     deleting it within the 90-second monitoring window.
 *                     No extra counter; inferred from absence of rejection.
 *
 *  3. AI REJECTED   — developer deletes lines covering ≥50% of the inserted
 *                     block within 90 seconds of the insertion. Detected
 *                     silently inside {@link TelemetryCollectorService#incrementDeletedLines}.
 *                     Increments {@code aiCodeRejectionCount}.
 *
 * Works with GitHub Copilot, JetBrains AI Assistant, Tabnine, Amazon Q /
 * CodeWhisperer, Codeium, Supermaven, Continue, and any other inline
 * completion provider that routes through IntelliJ's action system.
 */
public class AiCompletionListener implements AnActionListener {

    // Inline completion accept action IDs — fired on Tab/Enter acceptance
    // Covers: GitHub Copilot, JetBrains AI Assistant, Tabnine, Amazon Q/CodeWhisperer,
    //         Codeium, Supermaven, Continue, and the generic IntelliJ inline-completion API.
    private static final Set<String> ACCEPT_ACTIONS = Set.of(
            // ── Generic IntelliJ inline-completion API (all providers may share these) ──
            "InsertInlineCompletionAction",
            "AcceptInlineCompletion",
            "ApplyInlineCompletion",
            "NextInlineCompletion",
            "InsertLookupElement",

            // ── GitHub Copilot ──
            "copilot.applyInlays",
            "copilot.acceptWord",
            "copilot.acceptLine",
            "copilot.acceptAll",
            "GitHubCopilot.applyInlays",
            "GitHubCopilot.acceptWord",
            "GitHubCopilot.acceptLine",
            "GitHubCopilot.applyInlayAction",

            // ── JetBrains AI Assistant ──
            "AiAssistant.ApplyInlayCompletion",
            "AiAssistant.AcceptInlineCompletion",
            "AiAssistant.InsertCodeBlock",
            "AiAssistant.ApplyFullLineCompletion",
            "AiCoding.AcceptInlineCompletion",
            "AiCoding.InsertInlineCompletion",

            // ── Tabnine ──
            "TabNineCurrentInlineCompletion",
            "TabNineCurrentInlineCompletionOneWord",

            // ── Amazon Q / CodeWhisperer ──
            "aws.codewhisperer.AcceptRecommendation",
            "codewhisperer.AcceptRecommendation",
            "amazonq.AcceptInlineCompletion",

            // ── Codeium ──
            "codeium.AcceptCompletion",
            "codeium.AcceptCompletionWord",
            "codeium.AcceptCompletionLine",

            // ── Supermaven ──
            "supermaven.AcceptCompletion",
            "supermaven.AcceptCompletionWord",

            // ── Continue ──
            "continue.AcceptInlineCompletion"
    );

    // Inline completion explicit dismiss action IDs — fired on Escape
    // Covers: GitHub Copilot, JetBrains AI Assistant, Tabnine, Amazon Q/CodeWhisperer,
    //         Codeium, Supermaven, Continue, and the generic IntelliJ inline-completion API.
    private static final Set<String> DISMISS_ACTIONS = Set.of(
            // ── Generic IntelliJ inline-completion API ──
            "CancelInlineCompletion",
            "DismissInlineCompletion",
            "HideInlineCompletion",

            // ── GitHub Copilot ──
            "copilot.dismiss",
            "GitHubCopilot.dismissCurrentSuggestion",
            "GitHubCopilot.dismissAllSuggestions",

            // ── JetBrains AI Assistant ──
            "AiAssistant.DismissInlayCompletion",
            "AiAssistant.RejectInlineCompletion",
            "AiCoding.DismissInlineCompletion",

            // ── Tabnine ──
            "TabNineDismissCurrentInlineCompletion",

            // ── Amazon Q / CodeWhisperer ──
            "aws.codewhisperer.RejectRecommendation",
            "codewhisperer.RejectRecommendation",
            "amazonq.DismissInlineCompletion",

            // ── Codeium ──
            "codeium.DismissCompletion",

            // ── Supermaven ──
            "supermaven.DismissCompletion",

            // ── Continue ──
            "continue.DismissInlineCompletion"
    );

    @Override
    public void afterActionPerformed(@NotNull AnAction action,
                                     @NotNull AnActionEvent event,
                                     @NotNull AnActionResult result) {
        String id = actionId(action);
        if (id == null) return;

        Project project = event.getProject();
        if (project == null || project.isDisposed()) return;
        if (!TelemetrySessionState.getInstance(project).isCollectionActive()) return;

        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        if (ACCEPT_ACTIONS.contains(id)) {
            // Developer pressed Tab/Enter — AI code was inserted.
            // Count inserted lines and arm the 90s rejection-detection window.
            Editor editor = event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR);
            int lines = estimateInsertedLines(editor);
            collector.recordAiAcceptance(lines);

        } else if (DISMISS_ACTIONS.contains(id)) {
            // Developer pressed Escape — explicitly dismissed the suggestion
            // before accepting. Count as a rejection immediately.
            collector.recordAiRejection();
        }
    }

    /**
     * Estimates the number of lines in the just-accepted completion.
     * Falls back to 1 if the selection cannot be read.
     */
    private static int estimateInsertedLines(@NotNull Editor editor) {
        try {
            if (editor.isDisposed()) return 1;
            String selected = editor.getSelectionModel().getSelectedText();
            if (selected != null && !selected.isBlank()) {
                int newlines = 0;
                for (int i = 0; i < selected.length(); i++) {
                    if (selected.charAt(i) == '\n') newlines++;
                }
                return Math.max(1, newlines + 1);
            }
        } catch (Exception ignored) {
        }
        return 1;
    }

    private static String actionId(@NotNull AnAction action) {
        try {
            return com.intellij.openapi.actionSystem.ActionManager.getInstance().getId(action);
        } catch (Exception e) {
            return null;
        }
    }
}
