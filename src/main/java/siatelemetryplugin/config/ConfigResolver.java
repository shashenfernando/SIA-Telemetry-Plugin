package siatelemetryplugin.config;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared configuration resolver used by both {@code AppSettingsState} (backend
 * URL) and {@code EmailHasher} (HMAC pepper), so every plugin setting that can
 * be environment-overridden follows one consistent, auditable precedence:
 *
 *  1. The named environment variable — infra/CI/CD override, used for
 *     staging/production deployments without rebuilding the plugin. This is
 *     the ONLY mechanism that should ever carry a real production secret.
 *  2. {@code application.local.properties} — a gitignored, developer-only
 *     classpath resource, loaded ONLY when the current environment (see
 *     {@link #isLocalEnvironment()}) is explicitly {@code local}. The dev
 *     sandbox ({@code runIde}) sets this flag automatically (see
 *     {@code build.gradle.kts}); {@code buildPlugin} / production artifacts
 *     never set it, so this file is never consulted outside a local dev
 *     run — even though it is physically present on the classpath/jar.
 *  3. {@code application.properties} — committed default config bundled with
 *     the plugin, used in both {@code dev} (non-local) and {@code production}
 *     environments. Any sensitive key in this file MUST be a
 *     {@code ${ENV_VAR_NAME}} placeholder, never a literal value, since this
 *     file is version-controlled and ships inside the distributable plugin.
 *
 * Values are trimmed and have one layer of matching surrounding quotes
 * stripped (defensive parsing for `.properties` files where a value was
 * accidentally quoted, e.g. {@code KEY="value"}).
 */
public final class ConfigResolver {

    private static final Logger LOG = Logger.getLogger(ConfigResolver.class.getName());

    private static final String DEFAULT_CONFIG_RESOURCE = "/application.properties";
    private static final String LOCAL_CONFIG_RESOURCE = "/application.local.properties";

    /** System property checked first, then the equivalent environment variable. */
    private static final String ENV_SYSTEM_PROPERTY = "sia.telemetry.env";
    private static final String ENV_ENVIRONMENT_VARIABLE = "SIA_TELEMETRY_ENV";
    private static final String LOCAL_ENV_VALUE = "local";

    /** Matches {@code ${VAR_NAME}} placeholders inside property values, e.g. {@code backend.url=${BACKEND_URL}}. */
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /** Lazily-loaded, cached merged properties (local overrides default). */
    private static volatile Properties mergedConfig;

    private ConfigResolver() {
    }

    /**
     * Resolves a configuration value with the precedence documented in the
     * class javadoc: environment variable, then merged properties (with
     * {@code ${VAR}} placeholder expansion), trimmed and quote-stripped.
     * Returns {@code null} if unset/blank everywhere.
     */
    @Nullable
    public static String resolve(@NotNull String envVarName, @NotNull String propertyKey) {
        String fromEnv = normalize(System.getenv(envVarName));
        if (fromEnv != null) return fromEnv;

        String rawProperty = loadMergedConfig().getProperty(propertyKey);
        return normalize(resolvePlaceholders(rawProperty));
    }

    @Nullable
    private static String normalize(@Nullable String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return null;
        trimmed = stripMatchingQuotes(trimmed);
        return trimmed.isEmpty() ? null : trimmed;
    }

    @NotNull
    private static String stripMatchingQuotes(@NotNull String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1).trim();
            }
        }
        return value;
    }

    /**
     * Expands {@code ${VAR_NAME}} placeholders in a property value using
     * environment variables (e.g. {@code backend.url=${BACKEND_URL}}). This
     * allows infra/CI/CD (Docker, Kubernetes, GitHub Actions secrets, etc.)
     * to inject sensitive values at deploy time without ever hardcoding them
     * in the committed properties files. Unresolvable placeholders (env var
     * not set) are left as-is, which then fails validation at the call site
     * rather than leaking the literal placeholder text.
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
     * Loads and caches merged configuration: {@code application.properties}
     * (committed defaults, used in {@code dev} and {@code production})
     * overlaid with {@code application.local.properties} — but ONLY when
     * {@link #isLocalEnvironment()} reports the {@code local} environment.
     * In {@code dev}/{@code production} the local file is never read, even
     * if it happens to be present on the classpath. Failures are logged and
     * result in a safe, possibly-empty Properties object.
     */
    @NotNull
    private static Properties loadMergedConfig() {
        Properties cached = mergedConfig;
        if (cached != null) return cached;

        Properties merged = new Properties();
        loadResourceInto(merged, DEFAULT_CONFIG_RESOURCE);
        if (isLocalEnvironment()) {
            loadResourceInto(merged, LOCAL_CONFIG_RESOURCE);
        }

        mergedConfig = merged;
        return merged;
    }

    public static boolean isAllowedBackendUrl(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return false;
        }

        try {
            URI uri = new URI(value.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();

            if (host == null || uri.getUserInfo() != null) {
                return false;
            }

            if ("https".equalsIgnoreCase(scheme)) {
                return true;
            }

            if (!"http".equalsIgnoreCase(scheme) || !isLocalEnvironment()) {
                return false;
            }

            return host.equalsIgnoreCase("localhost")
                    || host.equals("127.0.0.1")
                    || host.equals("::1")
                    || host.equals("[::1]");

        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Returns {@code true} only when the plugin has been explicitly told it
     * is running in the {@code local} developer environment, via the
     * {@code sia.telemetry.env} system property (checked first) or the
     * {@code SIA_TELEMETRY_ENV} environment variable (fallback), both
     * case-insensitively compared to {@code "local"}. The {@code runIde}
     * Gradle task sets this automatically for the dev sandbox; it is never
     * set for {@code buildPlugin} artifacts shipped to participants, so
     * {@code dev} (CI/non-local) and {@code production} both safely default
     * to {@code false} and fall through to {@code application.properties}.
     */
    public static boolean isLocalEnvironment() {
        String fromProperty = System.getProperty(ENV_SYSTEM_PROPERTY);
        if (fromProperty != null) return LOCAL_ENV_VALUE.equalsIgnoreCase(fromProperty.trim());
        String fromEnv = System.getenv(ENV_ENVIRONMENT_VARIABLE);
        return fromEnv != null && LOCAL_ENV_VALUE.equalsIgnoreCase(fromEnv.trim());
    }

    private static void loadResourceInto(@NotNull Properties target, @NotNull String resourcePath) {
        try (InputStream in = ConfigResolver.class.getResourceAsStream(resourcePath)) {
            if (in != null) {
                target.load(in);
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to load config resource: " + resourcePath, e);
        }
    }
}
