package siatelemetryplugin.ui;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailValidator;


import javax.swing.*;

public class ConsentInputDialog extends DialogWrapper {

    private final JBTextField smartwatchEmailField = new JBTextField();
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
            smartwatchEmailField.setText(existing.getSmartwatchEmail());
            jiraEmailField.setText(existing.getJiraEmail());
            consentCheckBox.setSelected(existing.isConsentGiven());
        }

        init();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {



        return FormBuilder.createFormBuilder()
//                .addLabeledComponent(new JBLabel("Smartwatch Account Email:"), smartwatchEmailField, 1, false)
                .addLabeledComponent(new JBLabel("Jira Account Email:"), jiraEmailField, 1, false)
                .addComponent(consentCheckBox, 1)
                .addComponent(new JBLabel("<html><body style='width: 320px; color: gray; font-size: 10px;'>" +
                        "<br><b>Privacy Notice:</b> Your identity is encrypted and stored securely. " +
                        "Your email is hashed before leaving this device." +
                        "</body></html>"))
                .getPanel();
    }

    @Override
    protected void doOKAction() {
        String watchEmail = smartwatchEmailField.getText().trim();
        String jiraEmail = jiraEmailField.getText().trim();
        String autoGitEmail = GitEmailFetcher.getAutoGitEmail();

        if (!consentCheckBox.isSelected()) {
            Messages.showWarningDialog("You must check the consent box to participate in telemetry collection.", "Consent Required");
            return;
        }

        if (watchEmail.isEmpty() || jiraEmail.isEmpty()) {
            Messages.showErrorDialog("Please enter both Smartwatch and Jira emails for research data triangulation.", "Input Missing");
            return;
        }

        if (!EmailValidator.isValid(watchEmail) || !EmailValidator.isValid(jiraEmail)) {
            Messages.showErrorDialog("Please enter valid email addresses (e.g. name@example.com).", "Invalid Email");
            return;
        }

        if (project != null) {
            TelemetrySessionState.getInstance(project).setSessionData(autoGitEmail, watchEmail, jiraEmail, true);
        }

        super.doOKAction();
    }

    @Override
    public void doCancelAction() {
        if (project != null) {
            TelemetrySessionState.getInstance(project).setSessionData("", "", "", false);
        }
        super.doCancelAction();
    }
}