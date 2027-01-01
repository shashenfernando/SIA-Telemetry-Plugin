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

import com.intellij.openapi.diagnostic.Logger;

public class PluginStartupActivity implements ProjectActivity {

    private static final Logger LOG = Logger.getInstance(PluginStartupActivity.class);

    @Nullable
    @Override
    public Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
        // Always initialize project services eagerly
        TelemetrySessionState sessionState = TelemetrySessionState.getInstance(project);

        // Restore persisted consent from previous session
        sessionState.restorePersistedConsent();

        // Automated tests (BasePlatformTestCase etc.) run the IDE in headless
        // unit-test mode, where DialogWrapper cannot be shown modally at all
        // (showAndGet() throws IllegalStateException in that environment).
        // Test classes are responsible for setting up their own
        // TelemetrySessionState/listener wiring directly, so the consent
        // prompt must never attempt to display in this mode.
        if (ApplicationManager.getApplication().isUnitTestMode()) {
            return Unit.INSTANCE;
        }

        // Always prompt on every IDE/project startup so the user can confirm
        // or update identity emails (e.g. Jira email) that may change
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
            try {
                TelemetrySessionState state = TelemetrySessionState.getInstance(project);

                LOG.info("SIA startup: telemetry initialization started. " + "Consent given=" + state.isConsentGiven() + ", collection active=" + state.isCollectionActive());

                project.getService(TelemetrySchedulerService.class);
                LOG.info("SIA startup: TelemetrySchedulerService initialized.");

                DocumentChangeListener documentListener = new DocumentChangeListener();
                EditorFactory.getInstance().getEventMulticaster().addDocumentListener(documentListener, project);
                LOG.info("SIA startup: DocumentChangeListener registered.");

                siatelemetryplugin.listener.AiInsertionTrackingService tracker = siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project);

                EditorFactory.getInstance().getEventMulticaster().addCaretListener(tracker, project);
                LOG.info("SIA startup: AI tracker CaretListener registered.");

                EditorFactory.getInstance().getEventMulticaster().addDocumentListener(tracker, project);
                LOG.info("SIA startup: AI tracker DocumentListener registered.");

                EditorMouseActivityListener mouseListener = new EditorMouseActivityListener(project);

                EditorFactory.getInstance().addEditorFactoryListener(new EditorLifecycleListener(mouseListener, project), project);
                LOG.info("SIA startup: EditorMouseActivityListener registered.");

                EditorFactory.getInstance().addEditorFactoryListener(new EditorKeyListener(project), project);
                LOG.info("SIA startup: EditorKeyListener registered.");

                LOG.info("SIA startup: all telemetry listeners registered.");

            } catch (Exception e) {
                LOG.error("SIA startup: telemetry listener initialization failed.", e);
            }
        });
    }
}