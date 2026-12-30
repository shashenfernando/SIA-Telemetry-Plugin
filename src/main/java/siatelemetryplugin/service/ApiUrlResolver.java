package siatelemetryplugin.service;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Derives concrete SIA-Core REST endpoint URIs from the single configured
 * backend base URL ({@link siatelemetryplugin.settings.AppSettingsState#getBackendUrl()}),
 * shared by every API-calling service ({@link BackendHttpService}, {@link OlbiService},
 * {@link DeveloperWellbeingService}) so the HTTPS-only validation and path-joining
 * logic exists in exactly one place.
 */
public final class ApiUrlResolver {

    private ApiUrlResolver() {
    }

    /**
     * Joins {@code baseUrl} (as configured) with an absolute API {@code path}
     * (e.g. {@code /api/v1/sia/telemetry}). Returns {@code null} if the base
     * URL is missing, not HTTPS, or otherwise malformed — callers must treat
     * a null return as "do not send".
     */
    @Nullable
    public static URI resolve(@Nullable String baseUrl, @NotNull String path) {
        if (!siatelemetryplugin.config.ConfigResolver.isAllowedBackendUrl(baseUrl)) {
            return null;
        }
        String trimmedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        try {
            return URI.create(trimmedBase + normalizedPath);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Joins {@code baseUrl} with {@code path}, appending a single
     * URL-encoded query parameter. Used by GET endpoints keyed by
     * {@code developerToken} so the raw token value is never placed
     * unescaped into a URL.
     */
    @Nullable
    public static URI resolveWithQueryParam(@Nullable String baseUrl, @NotNull String path,
                                             @NotNull String paramName, @Nullable String paramValue) {
        if (paramValue == null) return null;
        URI base = resolve(baseUrl, path);
        if (base == null) return null;
        String encoded = URLEncoder.encode(paramValue, StandardCharsets.UTF_8);
        try {
            return URI.create(base + "?" + paramName + "=" + encoded);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
