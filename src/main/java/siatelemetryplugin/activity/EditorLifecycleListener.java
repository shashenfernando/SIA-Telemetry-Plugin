package siatelemetryplugin.activity;

import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.event.EditorFactoryEvent;
import com.intellij.openapi.editor.event.EditorFactoryListener;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.listener.EditorMouseActivityListener;

/**
 * Registers and de-registers per-editor event listeners as editors are created/released.
 */
public class EditorLifecycleListener implements EditorFactoryListener {

    private final EditorMouseActivityListener mouseListener;
    private final Project project;

    public EditorLifecycleListener(@NotNull EditorMouseActivityListener mouseListener,
                                   @NotNull Project project) {
        this.mouseListener = mouseListener;
        this.project = project;
    }

    @Override
    public void editorCreated(@NotNull EditorFactoryEvent event) {
        Editor editor = event.getEditor();
        if (project.equals(editor.getProject())) {
            editor.addEditorMouseListener(mouseListener);
        }
    }

    @Override
    public void editorReleased(@NotNull EditorFactoryEvent event) {
        Editor editor = event.getEditor();
        if (project.equals(editor.getProject())) {
            editor.removeEditorMouseListener(mouseListener);
        }
    }
}

