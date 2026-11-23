package siatelemetryplugin.state;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Platform integration tests for {@link TelemetrySessionState}: persisted
 * consent/pause round-tripping, and the exact combination of flags that
 * make up {@code isCollectionActive()} (consent AND not-paused AND
 * window-focused), which every telemetry mutator in
 * {@code TelemetryCollectorService} is gated on.
 */
public class TelemetrySessionStateTest extends BasePlatformTestCase {

    public void testSetSessionDataPersistsConsentAndIdentity() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());
        state.setSessionData("git@example.com", "jira@example.com", true);

        assertTrue(state.isConsentGiven());
        assertEquals("git@example.com", state.getGitEmail());
        assertEquals("jira@example.com", state.getJiraEmail());
        assertFalse("Accepting consent must clear any previous pause", state.isPaused());
    }

    public void testRestorePersistedConsentReloadsAcrossInstancesOfTheSameProject() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());
        state.setSessionData("git@example.com", "jira@example.com", true);

        // Simulate a fresh plugin/service reload reading back persisted state.
        TelemetrySessionState reloaded = TelemetrySessionState.getInstance(getProject());
        reloaded.restorePersistedConsent();

        assertTrue(reloaded.isConsentGiven());
        assertEquals("git@example.com", reloaded.getGitEmail());
        assertEquals("jira@example.com", reloaded.getJiraEmail());
    }

    public void testRevokeConsentClearsIdentityAndStopsCollection() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());
        state.setSessionData("git@example.com", "jira@example.com", true);

        state.revokeConsent();

        assertFalse(state.isConsentGiven());
        assertEquals("", state.getGitEmail());
        assertEquals("", state.getJiraEmail());
        assertFalse(state.isCollectionActive());
    }

    public void testIsCollectionActiveRequiresConsentNotPausedAndFocused() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());

        state.setSessionData("git@example.com", "jira@example.com", false);
        state.setWindowFocused(true);
        assertFalse("No consent => inactive", state.isCollectionActive());

        state.setSessionData("git@example.com", "jira@example.com", true);
        assertTrue("Consent + focused + not paused => active", state.isCollectionActive());

        state.setPaused(true);
        assertFalse("Paused => inactive even with consent", state.isCollectionActive());

        state.setPaused(false);
        state.setWindowFocused(false);
        assertFalse("Unfocused => inactive even with consent", state.isCollectionActive());

        state.setWindowFocused(true);
        assertTrue(state.isCollectionActive());
    }

    public void testMarkAsPromptedIsPersistedIndependentlyOfConsent() {
        TelemetrySessionState state = TelemetrySessionState.getInstance(getProject());
        // hasBeenPrompted is intentionally stored at application scope (so the
        // dialog never re-appears for this IDE installation, independent of any
        // single project's consent state) and is therefore NOT reset per test
        // the way project-scoped consent/pause state is. Only assert the
        // documented contract — marking as prompted sets the flag regardless
        // of the current consent value — not any particular initial value.
        state.setSessionData("", "", false);
        state.markAsPrompted();
        assertTrue("markAsPrompted must persist even without consent", state.hasBeenPrompted());
    }
}
