package siatelemetryplugin.activity;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import com.intellij.util.concurrency.AppExecutorUtil;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.listener.DocumentChangeListener;
import siatelemetryplugin.listener.EditorKeyListener;
import siatelemetryplugin.listener.EditorMouseActivityListener;
import siatelemetryplugin.service.TelemetrySchedulerService;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.ui.ConsentInputDialog;

public class PluginStartupActivity implements ProjectActivity {

    @Nullable
    @Override
    public Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
        // Always initialize project services eagerly
        TelemetrySessionState sessionState = TelemetrySessionState.getInstance(project);

        // Restore persisted consent from previous session
        sessionState.restorePersistedConsent();

        // Always prompt on every IDE/project startup so the user can confirm
        // or update identity emails (e.g. smartwatch email) that may change
        // between sessions. The dialog is pre-filled with previously stored
        // values so the user only needs to edit what changed.
        ApplicationManager.getApplication().invokeLater(() -> {
            ConsentInputDialog dialog = new ConsentInputDialog(project);
            sessionState.markAsPrompted();
            boolean accepted = dialog.showAndGet();
            if (accepted) {
                startTelemetry(project);
            }
            // If declined, consent is revoked for this session — nothing starts
        });

        return Unit.INSTANCE;
    }

    private void startTelemetry(@NotNull Project project) {
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            // Initialize services
            project.getService(TelemetrySchedulerService.class);

            // Register global document change listener for line churn tracking
            DocumentChangeListener documentListener = new DocumentChangeListener();
            EditorFactory.getInstance().getEventMulticaster().addDocumentListener(
                    documentListener,
                    project
            );

            // Register per-editor listeners for mouse activity (idle detection)
            EditorMouseActivityListener mouseListener = new EditorMouseActivityListener(project);
            EditorFactory.getInstance().addEditorFactoryListener(
                    new EditorLifecycleListener(mouseListener, project),
                    project
            );

            // Register per-editor key listener for accurate Backspace/Delete tracking
            EditorFactory.getInstance().addEditorFactoryListener(
                    new EditorKeyListener(project),
                    project
            );
        });
    }
}