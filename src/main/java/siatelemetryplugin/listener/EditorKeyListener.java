package siatelemetryplugin.listener;

import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.event.EditorFactoryEvent;
import com.intellij.openapi.editor.event.EditorFactoryListener;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;

import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;

/**
 * Attaches a low-level AWT KeyListener to every editor component to track
 * Backspace and Delete keystrokes accurately.
 *
 * This is the most reliable approach because DocumentListener cannot distinguish
 * whether a single-char deletion was caused by Backspace or Delete.
 *
 * Must be registered via EditorFactory.addEditorFactoryListener() in PluginStartupActivity.
 */
public class EditorKeyListener implements EditorFactoryListener {

    private final Project project;

    public EditorKeyListener(@NotNull Project project) {
        this.project = project;
    }

    @Override
    public void editorCreated(@NotNull EditorFactoryEvent event) {
        Editor editor = event.getEditor();
        if (!project.equals(editor.getProject())) return;

        KeyListener keyListener = new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (project.isDisposed()) return;
                TelemetrySessionState state = TelemetrySessionState.getInstance(project);
                if (!state.isCollectionActive()) return;

                TelemetryCollectorService collector = TelemetryCollectorService.getInstance(project);
                int code = e.getKeyCode();
                if (code == KeyEvent.VK_BACK_SPACE) {
                    collector.incrementBackspaceCount();
                } else if (code == KeyEvent.VK_DELETE) {
                    collector.incrementDeleteKeyCount();
                }
            }
        };

        // Store listener on the component for later removal
        editor.getComponent().addKeyListener(keyListener);
        // Tag the listener so we can remove it when editor is released
        editor.getComponent().putClientProperty("sia.keyListener", keyListener);
    }

    @Override
    public void editorReleased(@NotNull EditorFactoryEvent event) {
        Editor editor = event.getEditor();
        if (!project.equals(editor.getProject())) return;

        Object stored = editor.getComponent().getClientProperty("sia.keyListener");
        if (stored instanceof KeyListener kl) {
            editor.getComponent().removeKeyListener(kl);
        }
    }
}

