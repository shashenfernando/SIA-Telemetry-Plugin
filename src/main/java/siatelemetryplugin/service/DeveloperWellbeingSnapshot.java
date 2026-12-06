package siatelemetryplugin.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of the verified SIA-Core developer wellbeing response
 * (GET /api/v1/sia/wellbeing/developer). Every field is nullable/defaults to
 * empty exactly where the contract allows it (nullable fields, NO_PREDICTION_YET,
 * HIDDEN_PILOT_POLICY) — this plugin never fabricates a value the backend did
 * not provide. Predictions are experimental (ML V6, frozen XGBoost + TreeSHAP)
 * and must never be presented as a clinical/medical assessment.
 */
public record DeveloperWellbeingSnapshot(
        @Nullable String primaryDeveloperId,
        boolean experimental,
        @Nullable String modelVersion,
        @Nullable Double latestExhaustion,
        @Nullable Double latestDisengagement,
        @Nullable String latestPredictionStatus,
        @Nullable Boolean latestColdStart,
        @Nullable String latestSuccessfulPredictionTimestamp,
        @NotNull List<TrendPoint> exhaustionTrend,
        @NotNull List<TrendPoint> disengagementTrend,
        @NotNull Map<String, Double> latestShapExhaustionContributions,
        @NotNull Map<String, Double> latestShapDisengagementContributions,
        @Nullable Integer activeMinutesTodayCoverage,
        @Nullable Integer historicalDaysAvailableCoverage,
        @NotNull List<OlbiModels.HistoryEntry> assessmentHistory
) {

    /** Server-side visibility policy value that requires ALL predictions/trends/SHAP to be hidden, including any previously cached. */
    public static final String HIDDEN_PILOT_POLICY = "HIDDEN_PILOT_POLICY";
    public static final String NO_PREDICTION_YET = "NO_PREDICTION_YET";

    public boolean isHiddenByPolicy() {
        return HIDDEN_PILOT_POLICY.equals(latestPredictionStatus);
    }

    public record TrendPoint(@Nullable String predictionTimestamp, @Nullable Double value,
                              @Nullable String status, @Nullable Boolean coldStart) {
    }

    @NotNull
    static DeveloperWellbeingSnapshot parse(@NotNull JsonObject object) {
        String predictionStatus = ApiEnvelope.getString(object, "latestPredictionStatus");
        boolean hidden = HIDDEN_PILOT_POLICY.equals(predictionStatus);

        return new DeveloperWellbeingSnapshot(
                ApiEnvelope.getString(object, "primaryDeveloperId"),
                Boolean.TRUE.equals(ApiEnvelope.getBoolean(object, "experimental")),
                ApiEnvelope.getString(object, "modelVersion"),
                // Never bypass server masking: when the server has signalled
                // HIDDEN_PILOT_POLICY, every prediction/trend/SHAP field is
                // dropped here regardless of what the raw JSON contained.
                hidden ? null : ApiEnvelope.getDouble(object, "latestExhaustion"),
                hidden ? null : ApiEnvelope.getDouble(object, "latestDisengagement"),
                predictionStatus,
                hidden ? null : ApiEnvelope.getBoolean(object, "latestColdStart"),
                ApiEnvelope.getString(object, "latestSuccessfulPredictionTimestamp"),
                hidden ? List.of() : parseTrend(object, "exhaustionTrend"),
                hidden ? List.of() : parseTrend(object, "disengagementTrend"),
                hidden ? Map.of() : OlbiModels.parseShapMap(getObjectOrNull(object, "latestShapExhaustionContributions")),
                hidden ? Map.of() : OlbiModels.parseShapMap(getObjectOrNull(object, "latestShapDisengagementContributions")),
                ApiEnvelope.getInt(object, "activeMinutesTodayCoverage"),
                ApiEnvelope.getInt(object, "historicalDaysAvailableCoverage"),
                parseAssessmentHistory(object));
    }

    @Nullable
    private static JsonObject getObjectOrNull(@NotNull JsonObject object, @NotNull String member) {
        return object.has(member) && object.get(member).isJsonObject() ? object.getAsJsonObject(member) : null;
    }

    @NotNull
    private static List<TrendPoint> parseTrend(@NotNull JsonObject object, @NotNull String member) {
        List<TrendPoint> points = new ArrayList<>();
        if (!object.has(member) || !object.get(member).isJsonArray()) return points;
        for (JsonElement element : object.getAsJsonArray(member)) {
            if (!element.isJsonObject()) continue;
            JsonObject p = element.getAsJsonObject();
            points.add(new TrendPoint(
                    ApiEnvelope.getString(p, "predictionTimestamp"),
                    ApiEnvelope.getDouble(p, "value"),
                    ApiEnvelope.getString(p, "status"),
                    ApiEnvelope.getBoolean(p, "coldStart")));
        }
        return points;
    }

    @NotNull
    private static List<OlbiModels.HistoryEntry> parseAssessmentHistory(@NotNull JsonObject object) {
        if (!object.has("assessmentHistory") || !object.get("assessmentHistory").isJsonArray()) return List.of();
        JsonArray array = object.getAsJsonArray("assessmentHistory");
        return OlbiModels.parseHistory(array);
    }
}
