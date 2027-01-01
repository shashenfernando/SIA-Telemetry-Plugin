package siatelemetryplugin.listener;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

/**
 * Tracks document-level changes: line additions/deletions, code churn, rapid deletions,
 * AI vs manual insertion classifier.
 *
 * Registration: EditorFactory.getInstance().getEventMulticaster().addDocumentListener()
 * (NOT as applicationListener topic — that does not fire for document events).
 *
 * Backspace/Delete key counting is handled separately by EditorKeyListener
 * (AWT KeyListener) to avoid double-counting.
 */
public class DocumentChangeListener implements DocumentListener {

    private final java.util.concurrent.ConcurrentHashMap<com.intellij.openapi.editor.Document, Long> lastEditTimeMap = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Logger LOG = Logger.getInstance(DocumentChangeListener.class);

    @Override
    public void documentChanged(@NotNull DocumentEvent event) {
        LOG.info("SIA document event received.");

        Editor[] editors = EditorFactory.getInstance().getEditors(event.getDocument());

        if (editors.length == 0) {
            LOG.info("SIA document event skipped: no editors found.");
            return;
        }

        Project project = editors[0].getProject();
        if (project == null || project.isDisposed()) {
            LOG.info("SIA document event skipped: project is null or disposed.");
            return;
        }

        if (!TelemetrySessionState.getInstance(project).isCollectionActive()) {
            LOG.info("SIA document event skipped: collection inactive.");
            return;
        }

        LOG.info("SIA document event accepted: collection active.");

        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);

        long currentTime = System.currentTimeMillis();
        Long lastTime = lastEditTimeMap.get(event.getDocument());
        long timeTaken = (lastTime != null) ? Math.max(1, currentTime - lastTime) : 1000;
        lastEditTimeMap.put(event.getDocument(), currentTime);

        String newText = event.getNewFragment().toString();
        String oldText = event.getOldFragment().toString();

        // Check BEFORE any AI classification: if this event was caused by a Paste
        // action, it must always be counted as manual regardless of size/speed.
        boolean isPaste = collector.consumePasteFlag();

        int addedNewlines   = countNewlines(newText);
        int deletedNewlines = countNewlines(oldText);

        LOG.info("SIA document metrics event: " + "addedChars=" + newText.length() + ", deletedChars=" + oldText.length() + ", addedNewlines=" + addedNewlines + ", deletedNewlines=" + deletedNewlines);
        // ── Line additions ────────────────────────────────────────────────
        if (addedNewlines > 0) {
            // Newlines added — proper line addition
            collector.recordLineAddition(addedNewlines, isPaste ? Long.MAX_VALUE : timeTaken);
        } else if (newText.length() > 1) {
            // Multi-char inline insertion (no newlines)
            double charsPerSec = timeTaken > 0 ? (newText.length() / (timeTaken / 1000.0)) : newText.length();

            // Fast/bulk insertion that is NOT a confirmed paste. Origin cannot
            // be reliably determined here (it is neither a confirmed AI accept
            // action — see AiCompletionListener — nor a confirmed human paste),
            // so it is tracked as unattributed rather than assumed manual or AI.
            if (!isPaste && (charsPerSec > 100.0 || newText.length() > 800)) {
                collector.recordUnattributedBulkInsertion(newText.length(), timeTaken);
            } else {
                // Manual: paste, snippet, or normal typing
                int estimatedLines = Math.max(0, newText.length() / 60);
                if (estimatedLines > 0) {
                    collector.incrementAddedLines(estimatedLines);
                }
            }
            // Register activity for hesitation / timing tracking
            collector.registerUserActivity();
        } else if (!newText.isEmpty()) {
            // Single char typed normally
            collector.registerUserActivity();
        }

        // ── Line deletions ────────────────────────────────────────────────
        if (deletedNewlines > 0) {
            collector.incrementDeletedLines(deletedNewlines);
            // Rapid deletion: >3 lines deleted in <2 seconds
            if (timeTaken < 2_000 && deletedNewlines > 3) {
                collector.incrementRapidDeletions();
            }
        } else if (oldText.length() > 50) {
            // Large inline deletion (no newlines, >50 chars) — approximate as line churn
            // Single-char deletions are handled accurately by EditorKeyListener only
            int approxLines = Math.max(1, oldText.length() / 60);
            collector.incrementDeletedLines(approxLines);
            if (timeTaken < 2_000 && oldText.length() > 200) {
                collector.incrementRapidDeletions();
            }
        }
    }

    private int countNewlines(@NotNull String text) {
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') count++;
        }
        return count;
    }
}