package siatelemetryplugin.ui;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.service.BackendHttpService;
import siatelemetryplugin.settings.AppSettingsState;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailValidator;


import javax.swing.*;

/**
 * Consent dialog shown before any telemetry is collected.
 *
 * NOTE: A "Smartwatch Account Email" field previously existed here, hidden
 * from the UI but still required by {@code doOKAction()} — meaning the
 * dialog silently blocked consent unless a value was supplied for data the
 * user never saw a field for. The approved study proposal does not
 * establish any need for smartwatch integration, so that field and its
 * requirement have been removed entirely. Only the Jira email (used for
 * research data triangulation, as described in the privacy notice) and the
 * auto-detected git email are collected.
 */
public class ConsentInputDialog extends DialogWrapper {

    private final JBTextField jiraEmailField = new JBTextField();
    private final JBCheckBox consentCheckBox = new JBCheckBox("I agree to participate in this research and share session telemetry data.");
    private final Project project;

    public ConsentInputDialog(@Nullable Project project) {
        super(project, false);
        this.project = project;
        setTitle("SIA Telemetry Plugin");
        setOKButtonText("Accept");
        setCancelButtonText("Decline");

        if (project != null) {
            TelemetrySessionState existing = TelemetrySessionState.getInstance(project);
            jiraEmailField.setText(existing.getJiraEmail());
            consentCheckBox.setSelected(existing.isConsentGiven());
        }

        init();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        return FormBuilder.createFormBuilder()
                .addLabeledComponent(new JBLabel("Jira Account Email:"), jiraEmailField, 1, false)
                .addComponent(consentCheckBox, 1)
                .addComponent(new JBLabel("<html><body style='width: 320px; color: gray; font-size: 10px;'>" +
                        "<br><b>Privacy Notice:</b> Your identity is encrypted and stored securely. " +
                        "Your email is hashed before leaving this device. " +
                        "You may pause collection or withdraw consent at any time from " +
                        "<b>Tools &gt; SIA Telemetry</b>, which also explains how to request deletion " +
                        "of any previously submitted research records." +
                        "</body></html>"))
                .getPanel();
    }

    @Override
    protected void doOKAction() {
        String jiraEmail = jiraEmailField.getText().trim();
        String autoGitEmail = GitEmailFetcher.getAutoGitEmail(project);

        if (!consentCheckBox.isSelected()) {
            Messages.showWarningDialog("You must check the consent box to participate in telemetry collection.", "Consent Required");
            return;
        }

        if (jiraEmail.isEmpty()) {
            Messages.showErrorDialog("Please enter your Jira email for research data triangulation.", "Input Missing");
            return;
        }

        if (!EmailValidator.isValid(jiraEmail)) {
            Messages.showErrorDialog("Please enter a valid email address (e.g. name@example.com).", "Invalid Email");
            return;
        }

        if (autoGitEmail == null) {
            Messages.showErrorDialog(
                    "Git email could not be detected. Please configure user.email in your Git repository.",
                    "Git Email Missing"
            );
            return;
        }

        if (project != null) {
            TelemetrySessionState session = TelemetrySessionState.getInstance(project);

            boolean identityChanged =
                    !autoGitEmail.equalsIgnoreCase(session.getGitEmail())
                            || !jiraEmail.equalsIgnoreCase(session.getJiraEmail());

            if (identityChanged) {
                AppSettingsState.getInstance().setDeveloperToken(null);
            }

            session.setSessionData(autoGitEmail, jiraEmail, true);

            BackendHttpService.getInstance(project).ensureRegistered(project);
        }

        super.doOKAction();
    }

    @Override
    public void doCancelAction() {
        if (project != null) {
            TelemetrySessionState.getInstance(project).setSessionData("", "", false);
        }
        super.doCancelAction();
    }
}
