package siatelemetryplugin.action;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;
import siatelemetryplugin.service.BackendHttpService;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailHasher;

/**
 * Visible, always-reachable (Tools menu) action that fully withdraws a
 * participant's consent.
 *
 * Effects:
 *  1. Immediately stops all future collection and transmission.
 *  2. Discards any locally queued (not-yet-delivered) telemetry.
 *  3. Clears the stored identity (git/Jira email) from the OS keychain.
 *  4. Shows the participant their pseudonymous research identifier (the
 *     hashed developer token) and instructions for requesting deletion of
 *     any records already delivered to the backend — see PRIVACY.md for
 *     the full documented process.
 *
 * Withdrawal cannot reach into the backend database from the client, so
 * already-transmitted records require an explicit deletion request using
 * that identifier; this is documented and surfaced here rather than
 * silently implied.
 */
public class WithdrawConsentAction extends AnAction {

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        boolean enabled = project != null && TelemetrySessionState.getInstance(project).isConsentGiven();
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

        int confirm = Messages.showYesNoDialog(project,
                "This will immediately stop telemetry collection, discard any data queued on this " +
                        "machine, and erase your stored identity. Records already delivered to the " +
                        "research backend are NOT automatically deleted by this action — you will be " +
                        "shown a research identifier and instructions for requesting their deletion.\n\n" +
                        "Withdraw consent now?",
                "Withdraw Consent",
                "Withdraw Consent",
                "Cancel",
                Messages.getWarningIcon());

        if (confirm != Messages.YES) return;

        TelemetrySessionState state = TelemetrySessionState.getInstance(project);

        // Capture the pseudonymous identifier BEFORE clearing stored identity,
        // so the participant can reference it in a deletion request.
        String developerTokenHash = EmailHasher.hashEmail(
                siatelemetryplugin.settings.AppSettingsState.getInstance().getDeveloperToken());
        String gitEmailHash = EmailHasher.hashEmail(state.getGitEmail());

        // Discard in-memory metrics without sending them.
        TelemetryCollectorService.getInstance(project).snapshotAndReset();
        // Discard any in-flight AI-insertion inspection windows / session median.
        siatelemetryplugin.listener.AiInsertionTrackingService.getInstance(project).resetSessionState();
        // Discard anything already queued for delivery.
        BackendHttpService.getInstance(project).clearLocalQueue(project);
        // Discard any cached wellbeing prediction/trend/SHAP data and reminder
        // dedup marker so a different participant later using this project
        // is never shown a prior participant's cached data or skipped reminders.
        siatelemetryplugin.service.DeveloperWellbeingService.getInstance(project).clearCache();
        siatelemetryplugin.service.OlbiReminderService.getInstance(project).resetReminderState();
        // Stop collection/sending and wipe stored identity.
        state.revokeConsent();

        String displayedId = developerTokenHash != null ? developerTokenHash
                : (gitEmailHash != null ? gitEmailHash : "(no identifier recorded)");

        Messages.showInfoMessage(project,
                "Consent withdrawn. Telemetry collection has stopped and local data has been cleared.\n\n" +
                        "Your pseudonymous research identifier (hashed, not your email):\n" +
                        displayedId + "\n\n" +
                        "To request deletion of any records already submitted under this identifier, " +
                        "contact the research team as described in PRIVACY.md, quoting this identifier.",
                "Consent Withdrawn");
    }
}
