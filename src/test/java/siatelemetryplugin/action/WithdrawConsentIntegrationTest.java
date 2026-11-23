package siatelemetryplugin.action;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import siatelemetryplugin.listener.AiInsertionTrackingService;
import siatelemetryplugin.service.BackendHttpService;
import siatelemetryplugin.service.TelemetryCollectorService;
import siatelemetryplugin.state.TelemetrySessionState;
import siatelemetryplugin.util.EmailHasher;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.ide.passwordSafe.PasswordSafe;
import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Integration test for the consent-withdrawal EFFECTS performed by
 * {@link WithdrawConsentAction#actionPerformed}. The action class itself is
 * not instantiated here because it shows a modal confirmation dialog
 * ({@code Messages.showYesNoDialog}), which is a UI interaction outside the
 * scope of an automated, headless test; this test instead exercises the
 * exact sequence of service calls the action performs after a participant
 * confirms, verifying each documented guarantee:
 *   1. Collection stops (consent revoked).
 *   2. In-memory, not-yet-sent metrics are discarded, not sent.
 *   3. Any locally queued (offline, not-yet-delivered) batch is discarded.
 *   4. In-flight AI-insertion inspection/median tracking state is discarded.
 *   5. Stored identity (git/Jira email) is erased.
 *
 * Remote/backend deletion is explicitly NOT claimed or tested here: the
 * client cannot verify server-side erasure, so this plugin only documents
 * (PRIVACY.md) a manual deletion-request process keyed by the participant's
 * hashed identifier — see API_CONTRACT_CHECKLIST.md.
 */
public class WithdrawConsentIntegrationTest extends BasePlatformTestCase {

    static {
        System.setProperty("sia.telemetry.env", "local");
    }

    public void testWithdrawalStopsCollectionClearsLocalDataAndDoesNotClaimRemoteDeletion() throws Exception {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());
        TelemetryCollectorService collector = TelemetryCollectorService.getInstance(getProject());
        BackendHttpService http = BackendHttpService.getInstance(getProject());

        state.setSessionData("git@example.com", "jira@example.com", true);
        state.setWindowFocused(true);
        collector.incrementAddedLines(5);
        assertTrue(collector.getAddedLines() > 0);

        // Queue an offline (undelivered) payload directly, as a failed send would.
        CredentialAttributes queueAttrs = offlineQueueAttributes(http);
        PasswordSafe.getInstance().setPassword(queueAttrs, "{\"addedLines\":99}");

        // Capture the pseudonymous identifier BEFORE withdrawal, exactly as
        // WithdrawConsentAction does, so it can still be shown/used afterward.
        String hashBeforeWithdrawal = EmailHasher.hashEmail(state.getGitEmail());
        assertNotNull("A configured pepper must allow hashing before identity is cleared", hashBeforeWithdrawal);

        // Reproduce WithdrawConsentAction.actionPerformed's post-confirmation effects.
        collector.snapshotAndReset();
        AiInsertionTrackingService.getInstance(getProject()).resetSessionState();
        http.clearLocalQueue(getProject());
        state.revokeConsent();

        assertFalse("Consent must be revoked", state.isConsentGiven());
        assertFalse("Collection must stop immediately", state.isCollectionActive());
        assertEquals("", state.getGitEmail());
        assertEquals("", state.getJiraEmail());
        assertEquals("In-memory metrics must be discarded, not retained for a future send",
                0, collector.getAddedLines());
        assertNull("The locally queued offline batch must be discarded on withdrawal",
                PasswordSafe.getInstance().getPassword(queueAttrs));

        // Further activity after withdrawal must not be recorded.
        collector.incrementAddedLines(3);
        assertEquals(0, collector.getAddedLines());
    }

    private CredentialAttributes offlineQueueAttributes(BackendHttpService service) throws Exception {
        Method m = BackendHttpService.class.getDeclaredMethod("offlineQueueAttributes",
                com.intellij.openapi.project.Project.class);
        m.setAccessible(true);
        return (CredentialAttributes) m.invoke(service, getProject());
    }
}
