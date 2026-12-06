package siatelemetryplugin.service;

import com.google.gson.JsonObject;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.settings.AppSettingsState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Client for the verified developer wellbeing REST contract (GET
 * /api/v1/sia/wellbeing/developer). SIA-Core and the FastAPI ML service
 * remain solely responsible for temporal feature generation, ML V6
 * inference, and SHAP explanation — this plugin only fetches and displays
 * the already-computed result, and never performs local inference/scoring.
 *
 * Caches the last fetched (verified) snapshot per project so the tool
 * window can render it without re-fetching on every repaint; the cache is
 * cleared — not displayed — whenever the server reports
 * {@code HIDDEN_PILOT_POLICY}, so a previously-visible prediction can never
 * linger on screen after the backend decides to mask it.
 */
@Service(Service.Level.PROJECT)
public final class DeveloperWellbeingService {

    private static final Logger LOG = Logger.getInstance(DeveloperWellbeingService.class);
    private static final String WELLBEING_PATH = "/api/v1/sia/wellbeing/developer";

    private final Project project;
    private final AtomicReference<DeveloperWellbeingSnapshot> cached = new AtomicReference<>(null);

    public DeveloperWellbeingService(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static DeveloperWellbeingService getInstance(@NotNull Project project) {
        DeveloperWellbeingService service = project.getService(DeveloperWellbeingService.class);
        if (service == null) throw new IllegalStateException("DeveloperWellbeingService is not initialized");
        return service;
    }

    /** Last verified snapshot, or {@code null} if never fetched, fetch failed, or the server masked it. */
    @Nullable
    public DeveloperWellbeingSnapshot getCached() {
        return cached.get();
    }

    /** Discards any cached snapshot (e.g. on consent withdrawal or participant identity change). */
    public void clearCache() {
        cached.set(null);
    }

    /**
     * Fetches the latest wellbeing snapshot asynchronously. The result is
     * only cached (and only overwrites a previous cache entry) on a
     * successfully parsed response; a masked ({@code HIDDEN_PILOT_POLICY})
     * or malformed response clears any stale cached prediction rather than
     * leaving it displayed.
     */
    public void refreshAsync(@Nullable String developerToken, @Nullable Runnable onComplete) {
        if (developerToken == null || developerToken.isBlank()) {
            clearCache();
            if (onComplete != null) onComplete.run();
            return;
        }

        AppSettingsState settings = AppSettingsState.getInstance();
        URI uri = ApiUrlResolver.resolveWithQueryParam(settings.getBackendUrl(), WELLBEING_PATH, "developerToken", developerToken);
        if (uri == null) {
            if (onComplete != null) onComplete.run();
            return;
        }

        HttpClient httpClient = BackendHttpService.getInstance(project).sharedHttpClient();
        String jwt = BackendHttpService.sanitizedJwt(settings);

        AppExecutorUtil.getAppExecutorService().execute(() -> {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(Duration.ofSeconds(10))
                        .GET();
                if (jwt != null && !jwt.isBlank()) requestBuilder.header("Authorization", "Bearer " + jwt);

                HttpResponse<String> response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    JsonObject object = ApiEnvelope.parseSuccessObject(response.body());
                    if (object != null) {
                        DeveloperWellbeingSnapshot snapshot = DeveloperWellbeingSnapshot.parse(object);
                        // HIDDEN_PILOT_POLICY (or any masked field) must never
                        // surface previously cached values: a fresh parse of a
                        // masked response already drops the sensitive fields
                        // (see DeveloperWellbeingSnapshot#parse), and storing
                        // it here replaces (never merges with) the old cache.
                        cached.set(snapshot);
                    } else {
                        LOG.warn("Developer wellbeing response did not match the verified envelope contract");
                    }
                } else if (response.statusCode() != 401 && response.statusCode() != 403) {
                    LOG.warn("Developer wellbeing fetch failed (HTTP " + response.statusCode() + ")");
                }
            } catch (Exception networkFailure) {
                LOG.warn("Developer wellbeing fetch failed (network error)");
            } finally {
                if (onComplete != null) onComplete.run();
            }
        });
    }
}
