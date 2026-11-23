package siatelemetryplugin.listener;

import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Platform integration tests for {@link DocumentChangeListener}, exercising
 * real {@link Document} edits through an in-memory editor fixture rather
 * than hand-built {@code DocumentEvent} mocks. Also verifies the
 * paste-flag ordering contract shared with {@link CopyPasteTrackingListener}:
 * a paste must always be classified as manual, never AI or unattributed,
 * regardless of its size/speed.
 */
public class DocumentChangeListenerTest extends BasePlatformTestCase {

    private TelemetryCollectorService collector;
    private DocumentChangeListener listener;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        collector = TelemetryCollectorService.getInstance(getProject());
        TelemetrySessionState.getInstance(getProject()).setSessionData("git@example.com", "jira@example.com", true);
        TelemetrySessionState.getInstance(getProject()).setWindowFocused(true);
        // The light test project (and its project-level services) is reused
        // across test methods in this class for performance, so counters
        // accumulated by a previous test must be explicitly cleared here.
        collector.snapshotAndReset();

        listener = new DocumentChangeListener();
        // Registered only for the lifetime of this test (disposed automatically),
        // exactly how PluginStartupActivity registers it in production, but
        // scoped so tests don't leak a global listener across test instances.
        EditorFactory.getInstance().getEventMulticaster().addDocumentListener(listener, getTestRootDisposable());
    }

    public void testTypingMultipleLinesIsClassifiedAsManual() {
        myFixture.configureByText("Sample.txt", "");
        Document document = myFixture.getEditor().getDocument();

        insertText(document, "line one\nline two\nline three\n");

        assertTrue("Typed newlines must be counted as added lines",
                collector.getAddedLines() >= 3);
        assertTrue("Ordinary typed lines must be classified manual, not AI",
                collector.getManualLinesAdded() >= 3);
        assertEquals("Ordinary typing must not be classified as AI-generated", 0, collector.getAiGeneratedLines());
    }

    public void testFlaggedPasteIsAlwaysManualRegardlessOfSizeAndSpeed() {
        myFixture.configureByText("Sample.txt", "");
        Document document = myFixture.getEditor().getDocument();

        // Mark as a confirmed paste BEFORE the document event, exactly as
        // CopyPasteTrackingListener does before a real Paste action fires.
        collector.markPasteEvent();

        // Large, fast, no-newline insertion: without the paste flag this
        // would be classified "unattributed" (ambiguous bulk insertion).
        String bigPasteNoNewlines = "x".repeat(1000);
        insertText(document, bigPasteNoNewlines);

        assertEquals("A confirmed paste must never be treated as an ambiguous bulk insertion",
                0, collector.getUnattributedLinesAdded());
        assertTrue("A confirmed paste must be classified manual", collector.getAddedLines() > 0);
    }

    public void testUnflaggedLargeFastInsertionIsUnattributedNotManualOrAi() {
        myFixture.configureByText("Sample.txt", "");
        Document document = myFixture.getEditor().getDocument();

        // No paste flag, no AI acceptance event — a bulk, no-newline, fast
        // insertion whose origin genuinely cannot be reliably determined.
        String bulk = "y".repeat(1000);
        insertText(document, bulk);

        assertEquals("Unattributed bulk insertions must not be force-classified as manual",
                0, collector.getManualLinesAdded());
        assertEquals("Unattributed bulk insertions must not be force-classified as AI",
                0, collector.getAiGeneratedLines());
        assertTrue(collector.getUnattributedLinesAdded() > 0);
    }

    public void testDeletingLinesIncrementsDeletedLinesNotRejectionCount() {
        myFixture.configureByText("Sample.txt", "line one\nline two\nline three\nline four\n");
        Document document = myFixture.getEditor().getDocument();

        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                document.deleteString(0, document.getTextLength()));

        assertTrue("Deleting lines must be counted as deletions", collector.getDeletedLines() > 0);
        assertEquals("Ordinary deletion must never be inferred as an AI rejection",
                0, collector.getAiCodeRejectionCount());
    }

    private void insertText(Document document, String text) {
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                document.insertString(document.getTextLength(), text));
    }
}
