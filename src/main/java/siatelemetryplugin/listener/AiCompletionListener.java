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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Silently tracks developer behaviour around AI inline code completions.
 *
 * Three behaviours are tracked without any UI or popups, each from a
 * confirmed, explicit IDE action — never inferred from generic document
 * changes:
 *
 *  1. AI GENERATED  — an AI inline suggestion was inserted into the editor
 *                     (developer pressed Tab/Enter to accept it from the
 *                     completion popup). Increments {@code aiGeneratedLines}
 *                     and arms active-inspection / error-spike tracking for
 *                     this specific insertion in
 *                     {@link AiInsertionTrackingService}.
 *
 *  2. AI ACCEPTED   — implicit: no extra counter is kept for "accepted and
 *                     kept" — it is simply the absence of an explicit
 *                     rejection (below). Ordinary subsequent editing or
 *                     deletion of the accepted code is NOT treated as a
 *                     rejection signal (see requirement C).
 *
 *  3. AI REJECTED   — developer presses Escape or otherwise explicitly
 *                     dismisses the suggestion BEFORE accepting it.
 *                     Increments {@code aiCodeRejectionCount}. This is the
 *                     ONLY source of rejection counts; deletion-based
 *                     inference was deliberately removed (deleting code,
 *                     including a refactor of recently-accepted AI code, is
 *                     ordinary editing, not a confirmed rejection).
 *
 * Partial acceptance limitation (requirement A): none of the supported
 * integrations expose a distinct "partially accepted, rest rejected" event
 * through a public/stable API beyond the already-listed word/line-granular
 * accept actions (e.g. Copilot's {@code acceptWord}/{@code acceptLine}),
 * each of which is itself a full, confirmed acceptance of that smaller unit.
 * No further "partial acceptance" signal is reliably obtainable without
 * vendor-private APIs, so none is approximated here.
 *
 * Works with GitHub Copilot, JetBrains AI Assistant, Tabnine, Amazon Q /
 * CodeWhisperer, Codeium, Supermaven, Continue, and any other inline
 * completion provider that routes through IntelliJ's action system.
 */
public class AiCompletionListener implements AnActionListener {

    /**
     * Caret offset captured in {@link #beforeActionPerformed} just before an
     * accept action runs, keyed by editor, so {@link #afterActionPerformed}
     * can derive the actual inserted text range from the caret-position
     * delta. Entries are always removed by the matching afterActionPerformed
     * call; if an accept action is ever interrupted before completing, the
     * stale entry is bounded by the (small) number of distinct open editors
     * and is harmless.
     */
    private final Map<Editor, Integer> pendingAcceptCaretOffsets = new ConcurrentHashMap<>();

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
    public void beforeActionPerformed(@NotNull AnAction action, @NotNull AnActionEvent event) {
        String id = actionId(action);
        if (id == null || !ACCEPT_ACTIONS.contains(id)) return;

        Editor editor = event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR);
        if (editor == null || editor.isDisposed()) return;

        // Capture the caret offset BEFORE the accept action runs, so that after
        // it completes we can derive the actual inserted range from the caret
        // delta. No AI integration used here exposes the exact inserted-text
        // range through a public/stable API, so this before/after caret-offset
        // delta (both standard IntelliJ Platform APIs) is the most reliable
        // approximation available without inventing an unsupported mechanism.
        pendingAcceptCaretOffsets.put(editor, editor.getCaretModel().getOffset());
    }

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
            Editor editor = event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR);
            if (editor == null || editor.isDisposed()) return;

            Integer beforeOffset = pendingAcceptCaretOffsets.remove(editor);
            int afterOffset = editor.getCaretModel().getOffset();

            int lines;
            if (beforeOffset != null && beforeOffset < afterOffset) {
                lines = countNewlinesInRange(editor, beforeOffset, afterOffset);
            } else {
                // Fallback (e.g. beforeActionPerformed was not delivered for this
                // action, or the caret did not move forward): use the legacy
                // selection-based estimate rather than skip counting entirely.
                lines = estimateInsertedLines(editor);
            }
            collector.recordAiAcceptance(lines);

            // Arm active-inspection + error-spike tracking for this specific
            // insertion, using the actual range when available.
            if (beforeOffset != null && beforeOffset < afterOffset) {
                siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project)
                        .onAiInsertionAccepted(editor, beforeOffset, afterOffset);
            }

        } else if (DISMISS_ACTIONS.contains(id)) {
            // Developer pressed Escape — explicitly dismissed the suggestion
            // before accepting. This is the ONLY source of rejection counts;
            // ordinary deletion/editing is never inferred as a rejection.
            collector.recordAiRejection();
        }
    }

    /**
     * Counts newlines in the document range [start, end), used to derive the
     * number of inserted lines from the actual accepted text once a reliable
     * before/after caret-offset range is available.
     */
    private static int countNewlinesInRange(@NotNull Editor editor, int start, int end) {
        try {
            CharSequence text = editor.getDocument().getCharsSequence();
            int length = text.length();
            int s = Math.max(0, Math.min(start, length));
            int e = Math.max(s, Math.min(end, length));
            if (e <= s) return 1;
            int newlines = 0;
            for (int i = s; i < e; i++) {
                if (text.charAt(i) == '\n') newlines++;
            }
            return Math.max(1, newlines + 1);
        } catch (Exception ignored) {
            return 1;
        }
    }

    /**
     * Estimates the number of lines in the just-accepted completion using the
     * current selection. Fallback only — used when the before/after caret
     * offset range could not be captured. Falls back to 1 if the selection
     * cannot be read either.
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
