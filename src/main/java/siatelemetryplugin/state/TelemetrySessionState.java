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
 * Identity emails (git/jira) are considered PII and are stored
 * encrypted via the OS native keychain (PasswordSafe), never in plain-text XML.
 *
 * NOTE: Smartwatch email collection was removed. The approved study proposal
 * does not establish a need for smartwatch integration, so this plugin no
 * longer requests, stores, or transmits a smartwatch account email.
 */
@Service(Service.Level.PROJECT)
public final class TelemetrySessionState {

    private static final String KEY_CONSENT    = "sia.telemetry.consent";
    private static final String KEY_PROMPTED   = "sia.telemetry.prompted";
    private static final String KEY_PAUSED     = "sia.telemetry.paused";

    private static final CredentialAttributes GIT_EMAIL_ATTR =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "GIT_EMAIL"));
    private static final CredentialAttributes JIRA_EMAIL_ATTR =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "JIRA_EMAIL"));

    // Runtime focus gate: paused when IDE window loses focus
    private volatile boolean windowFocused = true;

    private volatile String gitEmail = "";
    private volatile String jiraEmail = "";
    private volatile boolean consentGiven = false;
    private volatile boolean hasBeenPrompted = false;

    /**
     * Visible, user-controlled pause: when true, no telemetry is collected or
     * sent even though consent remains on record. This lets a participant
     * temporarily stop data collection (e.g. during a personal task) without
     * fully withdrawing from the study. Persisted so it survives IDE restarts.
     */
    private volatile boolean paused = false;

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
        this.paused          = props.getBoolean(KEY_PAUSED, false);

        PasswordSafe safe = PasswordSafe.getInstance();
        String storedGit   = safe.getPassword(GIT_EMAIL_ATTR);
        String storedJira  = safe.getPassword(JIRA_EMAIL_ATTR);
        this.gitEmail        = storedGit   != null ? storedGit   : "";
        this.jiraEmail       = storedJira  != null ? storedJira  : "";
    }

    /**
     * Persists consent and identity. Called after user accepts the dialog.
     * Emails are stored encrypted (PasswordSafe); only the consent boolean
     * is stored as plain IDE properties.
     */
    public synchronized void setSessionData(String gitEmail, String jiraEmail, boolean consentGiven) {
        this.gitEmail        = gitEmail        == null ? "" : gitEmail;
        this.jiraEmail       = jiraEmail       == null ? "" : jiraEmail;
        this.consentGiven    = consentGiven;
        this.paused          = false;

        PropertiesComponent.getInstance().setValue(KEY_CONSENT, consentGiven);
        PropertiesComponent.getInstance().setValue(KEY_PAUSED, false);

        PasswordSafe safe = PasswordSafe.getInstance();
        safe.setPassword(GIT_EMAIL_ATTR,  this.gitEmail.isBlank()  ? null : this.gitEmail);
        safe.setPassword(JIRA_EMAIL_ATTR, this.jiraEmail.isBlank() ? null : this.jiraEmail);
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
     * This is the "withdraw consent" action: it stops all future collection
     * and transmission immediately. Already-transmitted server-side records
     * are NOT deleted by this call (the client cannot reach into the backend
     * database) — see the documented data-deletion request process in
     * PRIVACY.md / README.md for how to request erasure of previously
     * submitted records using the participant's hashed developer token.
     */
    public synchronized void revokeConsent() {
        setSessionData("", "", false);
    }

    /**
     * Visible pause/resume toggle: temporarily stops collection and sending
     * without withdrawing consent or discarding stored identity. Persisted
     * so the paused state survives IDE restarts until explicitly resumed.
     */
    public synchronized void setPaused(boolean paused) {
        this.paused = paused;
        PropertiesComponent.getInstance().setValue(KEY_PAUSED, paused);
    }

    public boolean isPaused() { return paused; }

    public void setWindowFocused(boolean focused) { this.windowFocused = focused; }

    /** Returns true only when consent is given, not paused, AND the IDE window is actively focused. */
    public boolean isCollectionActive() { return consentGiven && !paused && windowFocused; }

    public boolean isConsentGiven()     { return consentGiven; }
    public boolean hasBeenPrompted()    { return hasBeenPrompted; }
    public String getGitEmail()         { return gitEmail; }
    public String getJiraEmail()        { return jiraEmail; }
}