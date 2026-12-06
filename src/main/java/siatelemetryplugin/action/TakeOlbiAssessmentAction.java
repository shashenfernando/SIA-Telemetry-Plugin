package siatelemetryplugin.action;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.OlbiModels;
import siatelemetryplugin.service.OlbiService;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.ui.OlbiQuestionnaireDialog;

import java.util.List;

/**
 * Visible, always-reachable (Tools menu) entry point for the experimental
 * OLBI wellbeing check-in. Uses only the verified SIA-Core OLBI contract
 * (status → questionnaire → submit); this plugin never computes periods or
 * scores locally, and never auto-retries a submission.
 */
public class TakeOlbiAssessmentAction extends AnAction {

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        TelemetrySessionState session = project != null ? TelemetrySessionState.getInstance(project) : null;
        boolean enabled = session != null && session.isConsentGiven() && !session.isPaused();
        e.getPresentation().setEnabledAndVisible(enabled);
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) return;

        TelemetrySessionState session = TelemetrySessionState.getInstance(project);
        if (!session.isConsentGiven()) {
            // Consent withdrawn/not yet given: handled separately from a
            // normal "pending" state — never attempt to fetch/submit.
            Messages.showInfoMessage(project,
                    "You have not given consent (or have withdrawn it). No assessment can be taken.",
                    "SIA Telemetry");
            return;
        }

        String developerToken = AppSettingsState.getInstance().getDeveloperToken();
        if (developerToken == null || developerToken.isBlank()) {
            Messages.showWarningDialog(project, "No developer token is configured.", "SIA Telemetry");
            return;
        }

        OlbiService olbi = OlbiService.getInstance(project);
        olbi.fetchStatus(developerToken).thenAccept(statusResult ->
                ApplicationManager.getApplication().invokeLater(() -> handleStatus(project, olbi, developerToken, statusResult)));
    }

    private void handleStatus(@NotNull Project project, @NotNull OlbiService olbi, @NotNull String developerToken,
                               @NotNull OlbiService.ApiResult<OlbiModels.AssessmentStatus> statusResult) {
        if (!statusResult.isSuccess() || statusResult.value() == null) {
            Messages.showWarningDialog(project, "Could not retrieve assessment status (" + statusResult.error() + ").", "SIA Telemetry");
            return;
        }
        OlbiModels.AssessmentStatus status = statusResult.value();
        if (status.completed()) {
            Messages.showInfoMessage(project,
                    "You have already completed the assessment for the current period"
                            + (status.currentPeriodStart() != null ? " (" + status.currentPeriodStart() + ")" : "") + ".",
                    "SIA Telemetry");
            return;
        }

        olbi.fetchQuestionnaire().thenAccept(questionnaireResult ->
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (!questionnaireResult.isSuccess() || questionnaireResult.value() == null
                            || questionnaireResult.value().items().isEmpty()) {
                        Messages.showWarningDialog(project, "Could not retrieve the questionnaire.", "SIA Telemetry");
                        return;
                    }
                    showQuestionnaire(project, olbi, developerToken, status, questionnaireResult.value().items());
                }));
    }

    private void showQuestionnaire(@NotNull Project project, @NotNull OlbiService olbi, @NotNull String developerToken,
                                    @NotNull OlbiModels.AssessmentStatus status, @NotNull List<OlbiModels.QuestionnaireItem> items) {
        OlbiQuestionnaireDialog dialog = new OlbiQuestionnaireDialog(project, items);
        if (!dialog.showAndGet()) return; // cancelled
        List<Integer> responses = dialog.getResponses();
        if (responses == null || status.currentPeriodStart() == null) return;

        var future = olbi.submitAssessment(developerToken, status.currentPeriodStart(), responses);
        if (future == null) {
            // Double-click guard tripped, or locally-invalid answer set.
            Messages.showWarningDialog(project, "A submission is already in progress, or responses were invalid.", "SIA Telemetry");
            return;
        }

        future.thenAccept(submitResult -> ApplicationManager.getApplication().invokeLater(() -> {
            if (submitResult.isSuccess()) {
                // Scores are not revealed here before assessment completion elsewhere in the
                // UI; this confirms completion only, per the verified submit response.
                Messages.showInfoMessage(project, "Assessment submitted. Thank you.", "SIA Telemetry");
            } else if (submitResult.error() == OlbiService.ApiErrorKind.CONFLICT) {
                Messages.showInfoMessage(project,
                        "This assessment period was already submitted (duplicate detected).", "SIA Telemetry");
            } else {
                Messages.showWarningDialog(project,
                        "Submission failed (" + submitResult.error() + "). You may try again from Tools > SIA Telemetry.",
                        "SIA Telemetry");
            }
            // Refresh status after success OR duplicate (409), per the verified contract.
            olbi.fetchStatus(developerToken);
        }));
    }
}
