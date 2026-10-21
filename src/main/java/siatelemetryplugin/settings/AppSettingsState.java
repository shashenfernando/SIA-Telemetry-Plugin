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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Stores plugin configuration settings persistently across IDE restarts.
 * Sensitive values (JWT token, developer token) are stored encrypted via
 * the OS native keychain (PasswordSafe) and are NEVER persisted in the
 * plain-text XML settings file, preventing credential leakage from
 * config backups, VCS-committed IDE folders, or shared machines.
 *
 * The backend URL is NOT persisted in plugin state or exposed via any
 * settings UI. It is resolved with the following precedence (highest first):
 *  1. {@code SIA_TELEMETRY_BACKEND_URL} environment variable — infra/CI/CD override,
 *     used for staging/production deployments without rebuilding the plugin.
 *  2. {@code application.local.properties} — gitignored, local developer override
 *     used for pointing at a local/dev backend during testing.
 *  3. {@code application.properties} — committed default (production) config
 *     bundled with the plugin.
 * Only HTTPS URLs are accepted at any level.
 */
@State(
        name = "com.example.siatelemetryplugin.settings.AppSettingsState",
        storages = @Storage("SiaCorePluginSettings.xml")
)
public class AppSettingsState implements PersistentStateComponent<AppSettingsState> {

    private static final Logger LOG = Logger.getLogger(AppSettingsState.class.getName());

    private static final String BACKEND_URL_ENV_VAR = "SIA_TELEMETRY_BACKEND_URL";
    private static final String BACKEND_URL_PROPERTY_KEY = "backend.url";
    private static final String DEFAULT_CONFIG_RESOURCE = "/application.properties";
    private static final String LOCAL_CONFIG_RESOURCE = "/application.local.properties";

    /** Matches {@code ${VAR_NAME}} placeholders inside property values, e.g. {@code backend.url=${BACKEND_URL}}. */
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /** Lazily-loaded, cached merged properties (local overrides default). */
    private static volatile Properties mergedConfig;

    private static final CredentialAttributes JWT_CREDENTIAL_ATTRIBUTES =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "JWT_TOKEN"));

    private static final CredentialAttributes DEV_TOKEN_CREDENTIAL_ATTRIBUTES =
            new CredentialAttributes(CredentialAttributesKt.generateServiceName("SiaTelemetryPlugin", "DEVELOPER_TOKEN"));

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
     * Returns the telemetry backend URL, resolved with precedence:
     *  1. {@code SIA_TELEMETRY_BACKEND_URL} environment variable
     *  2. {@code application.local.properties} (local dev override)
     *  3. {@code application.properties} (committed default)
     * Returns {@code null} if unset, blank, malformed, or not HTTPS — callers
     * must treat a null return as "do not send".
     */
    @Nullable
    public String getBackendUrl() {
        String validatedEnv = validateHttpsUrl(System.getenv(BACKEND_URL_ENV_VAR));
        if (validatedEnv != null) return validatedEnv;

        String propsValue = loadMergedConfig().getProperty(BACKEND_URL_PROPERTY_KEY);
        return validateHttpsUrl(resolvePlaceholders(propsValue));
    }

    /**
     * Expands {@code ${VAR_NAME}} placeholders in a property value using
     * environment variables (e.g. {@code backend.url=${BACKEND_URL}}). This
     * allows infra/CI/CD (Docker, Kubernetes, GitHub Actions secrets, etc.)
     * to inject sensitive values (URLs, tokens) at deploy time without ever
     * hardcoding them in the committed properties files. Unresolvable
     * placeholders (env var not set) are left as-is, which will then fail
     * HTTPS validation and safely disable sending rather than leaking the
     * literal placeholder text.
     */
    @Nullable
    private static String resolvePlaceholders(@Nullable String value) {
        if (value == null || value.isBlank()) return value;
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(value);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String envVarName = matcher.group(1);
            String envVarValue = System.getenv(envVarName);
            matcher.appendReplacement(result, Matcher.quoteReplacement(envVarValue != null ? envVarValue : ""));
        }
        matcher.appendTail(result);
        return result.toString();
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

    /**
     * Loads and caches merged configuration: {@code application.properties}
     * (defaults) overlaid with {@code application.local.properties}
     * (local overrides, if present on the classpath). Failures are logged
     * and result in a safe, possibly-empty Properties object.
     */
    @NotNull
    private static Properties loadMergedConfig() {
        Properties cached = mergedConfig;
        if (cached != null) return cached;

        Properties merged = new Properties();
        loadResourceInto(merged, DEFAULT_CONFIG_RESOURCE);
        loadResourceInto(merged, LOCAL_CONFIG_RESOURCE);

        mergedConfig = merged;
        return merged;
    }

    private static void loadResourceInto(@NotNull Properties target, @NotNull String resourcePath) {
        try (InputStream in = AppSettingsState.class.getResourceAsStream(resourcePath)) {
            if (in != null) {
                target.load(in);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to load config resource: " + resourcePath, e);
        }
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
