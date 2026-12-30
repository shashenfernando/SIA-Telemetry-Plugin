package siatelemetryplugin.settings;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.CredentialAttributesKt;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.util.xmlb.XmlSerializerUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.config.ConfigResolver;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;

/**
 * Stores plugin configuration settings persistently across IDE restarts.
 * Sensitive values (JWT token, developer token) are stored encrypted via
 * the OS native keychain (PasswordSafe) and are NEVER persisted in the
 * plain-text XML settings file, preventing credential leakage from
 * config backups, VCS-committed IDE folders, or shared machines.
 *
 * The backend URL is NOT persisted in plugin state or exposed via any
 * settings UI. It is resolved by {@link ConfigResolver} with precedence
 * (highest first):
 *  1. {@code SIA_TELEMETRY_BACKEND_URL} environment variable — infra/CI/CD override,
 *     used for staging/production deployments without rebuilding the plugin.
 *  2. {@code application.local.properties} — gitignored, local developer
 *     override, loaded ONLY when running with the {@code local} environment
 *     flag set ({@code sia.telemetry.env}/{@code SIA_TELEMETRY_ENV}; see
 *     {@code ConfigResolver}); never consulted in {@code dev}/{@code production}.
 *  3. {@code application.properties} — committed default config, used in
 *     both {@code dev} (non-local) and {@code production}, bundled with
 *     the plugin.
 * Only HTTPS URLs are accepted at any level.
 */
@State(
        name = "com.example.siatelemetryplugin.settings.AppSettingsState",
        storages = @Storage("SiaCorePluginSettings.xml")
)
public class AppSettingsState implements PersistentStateComponent<AppSettingsState> {

    private static final String BACKEND_URL_ENV_VAR = "SIA_TELEMETRY_BACKEND_URL";
    private static final String BACKEND_URL_PROPERTY_KEY = "backend.url";

    /**
     * Default multiplier applied to the session-specific median active
     * AI-inspection duration when classifying an {@code aiComprehensionStruggleCount}
     * event (duration &gt; median * multiplier). Per the research proposal this
     * is a starting value to be calibrated during the pilot study, not a fixed
     * research constant — hence it is a configurable, persisted field rather
     * than a hardcoded literal in the detection logic.
     */
    private static final double DEFAULT_AI_STRUGGLE_MULTIPLIER = 2.0;
    /**
     * Minimum number of completed AI-insertion active-inspection events a
     * session must already have before a median/struggle classification is
     * computed for a new one. Below this, insufficient-data is logged and no
     * struggle event is emitted (never a misleadingly early classification).
     */
    private static final int DEFAULT_AI_STRUGGLE_MIN_SESSION_SAMPLES = 3;

    private static final CredentialAttributes JWT_CREDENTIAL_ATTRIBUTES =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "JWT_TOKEN"));

    private static final CredentialAttributes DEV_TOKEN_CREDENTIAL_ATTRIBUTES =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "DEVELOPER_TOKEN"));

    /**
     * Persisted (non-sensitive) AI-struggle detection tuning fields. Public,
     * no-getter-required fields so {@link XmlSerializerUtil#copyBean} can
     * (de)serialize them directly, consistent with standard
     * {@code PersistentStateComponent} bean conventions. Use the validating
     * getters/setters below rather than reading these directly, since a
     * corrupted/edited XML value could otherwise be zero or negative.
     */
    public double aiStruggleMultiplier = DEFAULT_AI_STRUGGLE_MULTIPLIER;
    public int aiStruggleMinSessionSamples = DEFAULT_AI_STRUGGLE_MIN_SESSION_SAMPLES;

    /** Returns the configured struggle multiplier, falling back to the documented default if unset/invalid. */
    public double getAiStruggleMultiplier() {
        return aiStruggleMultiplier > 0 ? aiStruggleMultiplier : DEFAULT_AI_STRUGGLE_MULTIPLIER;
    }

    public void setAiStruggleMultiplier(double value) {
        this.aiStruggleMultiplier = value > 0 ? value : DEFAULT_AI_STRUGGLE_MULTIPLIER;
    }

    /** Returns the configured minimum session sample size, falling back to the documented default if unset/invalid. */
    public int getAiStruggleMinSessionSamples() {
        return aiStruggleMinSessionSamples > 0 ? aiStruggleMinSessionSamples : DEFAULT_AI_STRUGGLE_MIN_SESSION_SAMPLES;
    }

    public void setAiStruggleMinSessionSamples(int value) {
        this.aiStruggleMinSessionSamples = value > 0 ? value : DEFAULT_AI_STRUGGLE_MIN_SESSION_SAMPLES;
    }

    @NotNull
    public static AppSettingsState getInstance() {
        AppSettingsState service = ApplicationManager.getApplication().getService(AppSettingsState.class);
        return Objects.requireNonNull(service, "AppSettingsState service is not initialized");
    }

    /** Stores JWT token encrypted in the OS native keyring / keychain. */
    public void setJwtToken(@Nullable String token) {
        PasswordSafe.getInstance().setPassword(JWT_CREDENTIAL_ATTRIBUTES,
                (token == null || token.isBlank()) ? null : token.trim());
    }

    @Nullable
    public String getJwtToken() {
        return PasswordSafe.getInstance().getPassword(JWT_CREDENTIAL_ATTRIBUTES);
    }

    /**
     * Stores the developer token encrypted in the OS native keyring / keychain.
     * Previously this was a plain-text field with a hardcoded email default —
     * now it is treated as a credential, never written to XML, never logged.
     */
    public void setDeveloperToken(@Nullable String token) {
        PasswordSafe.getInstance().setPassword(DEV_TOKEN_CREDENTIAL_ATTRIBUTES,
                (token == null || token.isBlank()) ? null : token.trim());
    }

    @Nullable
    public String getDeveloperToken() {
        return PasswordSafe.getInstance().getPassword(DEV_TOKEN_CREDENTIAL_ATTRIBUTES);
    }

    /**
     * Returns the telemetry backend URL, resolved via {@link ConfigResolver}
     * (environment variable, then local/default properties). Returns
     * {@code null} if unset, blank, malformed, or not HTTPS — callers must
     * treat a null return as "do not send".
     */
    @Nullable
    public String getBackendUrl() {
        String resolved = ConfigResolver.resolve(
                BACKEND_URL_ENV_VAR,
                BACKEND_URL_PROPERTY_KEY
        );

        return ConfigResolver.isAllowedBackendUrl(resolved)
                ? resolved.trim()
                : null;
    }

    /**
     * Validates that the given value is a non-blank, well-formed HTTPS URL.
     * Returns the trimmed URL, or {@code null} if invalid.
     */
    @Nullable
    private static String validateHttpsUrl(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        try {
            URI parsed = new URI(trimmed);
            if (!"https".equalsIgnoreCase(parsed.getScheme())) return null;
        } catch (URISyntaxException e) {
            return null;
        }
        return trimmed;
    }

    @Override
    public @Nullable AppSettingsState getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull AppSettingsState state) {
        XmlSerializerUtil.copyBean(state, this);
    }
}
