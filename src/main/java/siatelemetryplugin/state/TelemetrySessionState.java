package siatelemetryplugin.state;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

/**
 * Holds per-project session state: consent flag and identity emails.
 * Consent flag is persisted via PropertiesComponent (non-sensitive boolean).
 * Identity emails (git/smartwatch/jira) are considered PII and are stored
 * encrypted via the OS native keychain (PasswordSafe), never in plain-text XML.
 */
@Service(Service.Level.PROJECT)
public final class TelemetrySessionState {

    private static final String KEY_CONSENT    = "sia.telemetry.consent";
    private static final String KEY_PROMPTED   = "sia.telemetry.prompted";

    private static final CredentialAttributes GIT_EMAIL_ATTR =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "GIT_EMAIL"));
    private static final CredentialAttributes WATCH_EMAIL_ATTR =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "SMARTWATCH_EMAIL"));
    private static final CredentialAttributes JIRA_EMAIL_ATTR =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "JIRA_EMAIL"));

    // Runtime focus gate: paused when IDE window loses focus
    private volatile boolean windowFocused = true;

    private volatile String gitEmail = "";
    private volatile String smartwatchEmail = "";
    private volatile String jiraEmail = "";
    private volatile boolean consentGiven = false;
    private volatile boolean hasBeenPrompted = false;

    @NotNull
    public static TelemetrySessionState getInstance(@NotNull Project project) {
        return project.getService(TelemetrySessionState.class);
    }

    /**
     * Called at startup to reload persisted consent so users aren't prompted every time.
     */
    public synchronized void restorePersistedConsent() {
        PropertiesComponent props = PropertiesComponent.getInstance();
        this.consentGiven    = props.getBoolean(KEY_CONSENT, false);
        this.hasBeenPrompted = props.getBoolean(KEY_PROMPTED, false);

        PasswordSafe safe = PasswordSafe.getInstance();
        String storedGit   = safe.getPassword(GIT_EMAIL_ATTR);
        String storedWatch = safe.getPassword(WATCH_EMAIL_ATTR);
        String storedJira  = safe.getPassword(JIRA_EMAIL_ATTR);
        this.gitEmail        = storedGit   != null ? storedGit   : "";
        this.smartwatchEmail = storedWatch != null ? storedWatch : "";
        this.jiraEmail       = storedJira  != null ? storedJira  : "";
    }

    /**
     * Persists consent and identity. Called after user accepts the dialog.
     * Emails are stored encrypted (PasswordSafe); only the consent boolean
     * is stored as plain IDE properties.
     */
    public synchronized void setSessionData(String gitEmail, String smartwatchEmail,
                                            String jiraEmail, boolean consentGiven) {
        this.gitEmail        = gitEmail        == null ? "" : gitEmail;
        this.smartwatchEmail = smartwatchEmail == null ? "" : smartwatchEmail;
        this.jiraEmail       = jiraEmail       == null ? "" : jiraEmail;
        this.consentGiven    = consentGiven;

        PropertiesComponent.getInstance().setValue(KEY_CONSENT, consentGiven);

        PasswordSafe safe = PasswordSafe.getInstance();
        safe.setPassword(GIT_EMAIL_ATTR,   this.gitEmail.isBlank()        ? null : this.gitEmail);
        safe.setPassword(WATCH_EMAIL_ATTR, this.smartwatchEmail.isBlank() ? null : this.smartwatchEmail);
        safe.setPassword(JIRA_EMAIL_ATTR,  this.jiraEmail.isBlank()       ? null : this.jiraEmail);
    }

    /**
     * Marks that the user has been prompted for consent (even if they declined).
     * This ensures the dialog only shows once per installation.
     */
    public synchronized void markAsPrompted() {
        this.hasBeenPrompted = true;
        PropertiesComponent.getInstance().setValue(KEY_PROMPTED, true);
    }

    /**
     * Clears all stored consent and identity (if user revokes consent).
     */
    public synchronized void revokeConsent() {
        setSessionData("", "", "", false);
    }

    public void setWindowFocused(boolean focused) { this.windowFocused = focused; }

    /** Returns true only when consent is given AND the IDE window is actively focused. */
    public boolean isCollectionActive() { return consentGiven && windowFocused; }

    public boolean isConsentGiven()     { return consentGiven; }
    public boolean hasBeenPrompted()    { return hasBeenPrompted; }
    public String getGitEmail()         { return gitEmail; }
    public String getSmartwatchEmail()  { return smartwatchEmail; }
    public String getJiraEmail()        { return jiraEmail; }
}