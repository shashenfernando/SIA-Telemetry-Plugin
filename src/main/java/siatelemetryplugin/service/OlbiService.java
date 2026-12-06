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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Client for the verified OLBI questionnaire REST contract. Reuses the same
 * hardened {@link HttpClient} and JWT/base-URL resolution as
 * {@link BackendHttpService} — SIA-Core remains solely responsible for
 * questionnaire content, period/status computation, and score calculation;
 * this plugin only renders backend-provided items and submits raw 1–4
 * answers, never computing or inventing scores locally.
 */
@Service(Service.Level.PROJECT)
public final class OlbiService {

    private static final Logger LOG = Logger.getInstance(OlbiService.class);

    private static final String QUESTIONNAIRE_PATH = "/api/v1/olbi/questionnaire";
    private static final String STATUS_PATH = "/api/v1/olbi/status";
    private static final String SUBMIT_PATH = "/api/v1/olbi/submit";
    private static final String HISTORY_PATH = "/api/v1/olbi/history";

    private static final int REQUIRED_ANSWER_COUNT = 16;
    private static final int MIN_ANSWER_VALUE = 1;
    private static final int MAX_ANSWER_VALUE = 4;

    private final Project project;

    /** Double-submission guard: only one assessment submission may be in flight at a time. */
    private final AtomicBoolean submissionInProgress = new AtomicBoolean(false);

    public OlbiService(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static OlbiService getInstance(@NotNull Project project) {
        OlbiService service = project.getService(OlbiService.class);
        if (service == null) throw new IllegalStateException("OlbiService is not initialized");
        return service;
    }

    public enum ApiErrorKind { NETWORK, UNAUTHORIZED, CONFLICT, SERVER, MALFORMED }

    public record ApiResult<T>(@Nullable T value, @Nullable ApiErrorKind error) {
        static <T> ApiResult<T> ok(T value) { return new ApiResult<>(value, null); }
        static <T> ApiResult<T> fail(ApiErrorKind kind) { return new ApiResult<>(null, kind); }
        public boolean isSuccess() { return error == null; }
    }

    @NotNull
    public CompletableFuture<ApiResult<OlbiModels.Questionnaire>> fetchQuestionnaire() {
        return getRequest(QUESTIONNAIRE_PATH, OlbiModels::parseQuestionnaire);
    }

    @NotNull
    public CompletableFuture<ApiResult<OlbiModels.AssessmentStatus>> fetchStatus(@Nullable String developerToken) {
        return getRequestWithToken(STATUS_PATH, developerToken, OlbiModels::parseStatus);
    }

    @NotNull
    public CompletableFuture<ApiResult<List<OlbiModels.HistoryEntry>>> fetchHistory(@Nullable String developerToken) {
        return getRequestWithTokenRaw(HISTORY_PATH, developerToken, OlbiModels::parseHistory);
    }

    /**
     * Submits exactly 16 answers (each 1–4) for the given assessment period.
     * Refuses to send a malformed answer set locally (never relies solely on
     * the backend to reject it). Guarded against double-submission: a second
     * call made while the first is still in flight is rejected immediately
     * with {@code null} (callers must disable their submit control until the
     * returned future completes). Never auto-retried by this method — the
     * caller must explicitly invoke it again.
     */
    @Nullable
    public CompletableFuture<ApiResult<OlbiModels.SubmitResult>> submitAssessment(
            @Nullable String developerToken, @NotNull String assessmentPeriodStart, @NotNull List<Integer> responses) {
        if (developerToken == null || developerToken.isBlank()) return null;
        if (responses.size() != REQUIRED_ANSWER_COUNT) return null;
        for (Integer answer : responses) {
            if (answer == null || answer < MIN_ANSWER_VALUE || answer > MAX_ANSWER_VALUE) return null;
        }
        if (!submissionInProgress.compareAndSet(false, true)) return null;

        AppSettingsState settings = AppSettingsState.getInstance();
        URI uri = ApiUrlResolver.resolve(settings.getBackendUrl(), SUBMIT_PATH);
        if (uri == null) {
            submissionInProgress.set(false);
            return CompletableFuture.completedFuture(ApiResult.fail(ApiErrorKind.NETWORK));
        }

        JsonObject body = new JsonObject();
        body.addProperty("developerToken", developerToken);
        body.addProperty("assessmentPeriodStart", assessmentPeriodStart);
        com.google.gson.JsonArray answers = new com.google.gson.JsonArray();
        responses.forEach(answers::add);
        body.add("responses", answers);

        HttpClient httpClient = BackendHttpService.getInstance(project).sharedHttpClient();
        String jwt = BackendHttpService.sanitizedJwt(settings);

        CompletableFuture<ApiResult<OlbiModels.SubmitResult>> future = new CompletableFuture<>();
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                        .uri(uri)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
                if (jwt != null && !jwt.isBlank()) requestBuilder.header("Authorization", "Bearer " + jwt);

                HttpResponse<String> response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 || response.statusCode() == 201) {
                    JsonObject object = ApiEnvelope.parseSuccessObject(response.body());
                    future.complete(object != null ? ApiResult.ok(OlbiModels.parseSubmitResult(object)) : ApiResult.fail(ApiErrorKind.MALFORMED));
                } else if (response.statusCode() == 409) {
                    // Duplicate submission for an already-completed period — refresh status, don't treat as a hard error.
                    future.complete(ApiResult.fail(ApiErrorKind.CONFLICT));
                } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                    future.complete(ApiResult.fail(ApiErrorKind.UNAUTHORIZED));
                } else {
                    LOG.warn("OLBI assessment submission rejected (HTTP " + response.statusCode() + ")");
                    future.complete(ApiResult.fail(ApiErrorKind.SERVER));
                }
            } catch (Exception networkFailure) {
                future.complete(ApiResult.fail(ApiErrorKind.NETWORK));
            } finally {
                submissionInProgress.set(false);
            }
        });
        return future;
    }

    public boolean isSubmissionInProgress() {
        return submissionInProgress.get();
    }

    // ── Shared GET plumbing ───────────────────────────────────────────────────

    private interface Parser<T> {
        T parse(@NotNull JsonObject object);
    }

    private interface RawParser<T> {
        T parse(@NotNull com.google.gson.JsonElement objectElement);
    }

    @NotNull
    private <T> CompletableFuture<ApiResult<T>> getRequest(@NotNull String path, @NotNull Parser<T> parser) {
        AppSettingsState settings = AppSettingsState.getInstance();
        URI uri = ApiUrlResolver.resolve(settings.getBackendUrl(), path);
        return executeGet(uri, settings, body -> {
            JsonObject object = ApiEnvelope.parseSuccessObject(body);
            return object != null ? ApiResult.ok(parser.parse(object)) : ApiResult.fail(ApiErrorKind.MALFORMED);
        });
    }

    @NotNull
    private <T> CompletableFuture<ApiResult<T>> getRequestWithToken(@NotNull String path, @Nullable String developerToken,
                                                                     @NotNull Parser<T> parser) {
        if (developerToken == null || developerToken.isBlank()) {
            return CompletableFuture.completedFuture(ApiResult.fail(ApiErrorKind.MALFORMED));
        }
        AppSettingsState settings = AppSettingsState.getInstance();
        URI uri = ApiUrlResolver.resolveWithQueryParam(settings.getBackendUrl(), path, "developerToken", developerToken);
        return executeGet(uri, settings, body -> {
            JsonObject object = ApiEnvelope.parseSuccessObject(body);
            return object != null ? ApiResult.ok(parser.parse(object)) : ApiResult.fail(ApiErrorKind.MALFORMED);
        });
    }

    @NotNull
    private <T> CompletableFuture<ApiResult<T>> getRequestWithTokenRaw(@NotNull String path, @Nullable String developerToken,
                                                                        @NotNull RawParser<T> parser) {
        if (developerToken == null || developerToken.isBlank()) {
            return CompletableFuture.completedFuture(ApiResult.fail(ApiErrorKind.MALFORMED));
        }
        AppSettingsState settings = AppSettingsState.getInstance();
        URI uri = ApiUrlResolver.resolveWithQueryParam(settings.getBackendUrl(), path, "developerToken", developerToken);
        return executeGet(uri, settings, body -> {
            // History's "object" member is a JSON array, not an object, so the
            // generic envelope helper (which requires a JSON object) cannot be
            // reused as-is; parse the envelope manually with the same code=="000" guard.
            try {
                com.google.gson.JsonElement root = com.google.gson.JsonParser.parseString(body == null ? "" : body);
                if (!root.isJsonObject()) return ApiResult.fail(ApiErrorKind.MALFORMED);
                JsonObject r = root.getAsJsonObject();
                if (!r.has("code") || !"000".equals(ApiEnvelope.getString(r, "code")) || !r.has("object")) {
                    return ApiResult.fail(ApiErrorKind.MALFORMED);
                }
                return ApiResult.ok(parser.parse(r.get("object")));
            } catch (Exception e) {
                return ApiResult.fail(ApiErrorKind.MALFORMED);
            }
        });
    }

    @NotNull
    private <T> CompletableFuture<ApiResult<T>> executeGet(@Nullable URI uri, @NotNull AppSettingsState settings,
                                                            @NotNull java.util.function.Function<String, ApiResult<T>> bodyParser) {
        if (uri == null) return CompletableFuture.completedFuture(ApiResult.fail(ApiErrorKind.NETWORK));

        HttpClient httpClient = BackendHttpService.getInstance(project).sharedHttpClient();
        String jwt = BackendHttpService.sanitizedJwt(settings);

        CompletableFuture<ApiResult<T>> future = new CompletableFuture<>();
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            try {
                HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(Duration.ofSeconds(10))
                        .GET();
                if (jwt != null && !jwt.isBlank()) requestBuilder.header("Authorization", "Bearer " + jwt);

                HttpResponse<String> response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    future.complete(bodyParser.apply(response.body()));
                } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                    future.complete(ApiResult.fail(ApiErrorKind.UNAUTHORIZED));
                } else if (response.statusCode() >= 500) {
                    future.complete(ApiResult.fail(ApiErrorKind.SERVER));
                } else {
                    future.complete(ApiResult.fail(ApiErrorKind.MALFORMED));
                }
            } catch (Exception networkFailure) {
                future.complete(ApiResult.fail(ApiErrorKind.NETWORK));
            }
        });
        return future;
    }
}
