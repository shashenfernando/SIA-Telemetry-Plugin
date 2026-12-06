package siatelemetryplugin.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plain, immutable data carriers for the verified OLBI questionnaire REST
 * contract (GET /api/v1/olbi/questionnaire, GET /api/v1/olbi/status,
 * POST /api/v1/olbi/submit, GET /api/v1/olbi/history). Parsing only ever
 * reads fields that are documented in the verified contract — unknown/absent
 * fields are left {@code null}/empty rather than guessed at.
 */
public final class OlbiModels {

    private OlbiModels() {
    }

    public record QuestionnaireItem(int itemNumber, @Nullable String dimension,
                                     @Nullable String text, boolean reverseScored) {
    }

    public record Questionnaire(@Nullable String questionnaireVersion, @NotNull List<QuestionnaireItem> items) {
    }

    public record AssessmentStatus(@Nullable String currentPeriodStart, @Nullable String currentPeriodDueDate,
                                    boolean completed, @Nullable String status,
                                    @Nullable String nextAssessmentDate, @Nullable String lastCompletedAssessment) {
    }

    public record SubmitResult(@Nullable String questionnaireVersion, @Nullable String assessmentPeriodStart,
                                @Nullable Double exhaustionScore, @Nullable Double disengagementScore,
                                @Nullable String submittedAt) {
    }

    public record HistoryEntry(@Nullable String questionnaireVersion, @Nullable String assessmentPeriodStart,
                                @Nullable Double exhaustionScore, @Nullable Double disengagementScore,
                                @Nullable String submittedAt) {
    }

    @NotNull
    static Questionnaire parseQuestionnaire(@NotNull JsonObject object) {
        List<QuestionnaireItem> items = new ArrayList<>();
        if (object.has("items") && object.get("items").isJsonArray()) {
            for (JsonElement element : object.getAsJsonArray("items")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                Integer itemNumber = ApiEnvelope.getInt(item, "itemNumber");
                if (itemNumber == null) continue; // cannot render/order an item without its number
                items.add(new QuestionnaireItem(
                        itemNumber,
                        ApiEnvelope.getString(item, "dimension"),
                        ApiEnvelope.getString(item, "text"),
                        Boolean.TRUE.equals(ApiEnvelope.getBoolean(item, "reverseScored"))));
            }
        }
        items.sort((a, b) -> Integer.compare(a.itemNumber(), b.itemNumber()));
        return new Questionnaire(ApiEnvelope.getString(object, "questionnaireVersion"), items);
    }

    @NotNull
    static AssessmentStatus parseStatus(@NotNull JsonObject object) {
        return new AssessmentStatus(
                ApiEnvelope.getString(object, "currentPeriodStart"),
                ApiEnvelope.getString(object, "currentPeriodDueDate"),
                Boolean.TRUE.equals(ApiEnvelope.getBoolean(object, "completed")),
                ApiEnvelope.getString(object, "status"),
                ApiEnvelope.getString(object, "nextAssessmentDate"),
                ApiEnvelope.getString(object, "lastCompletedAssessment"));
    }

    @NotNull
    static SubmitResult parseSubmitResult(@NotNull JsonObject object) {
        return new SubmitResult(
                ApiEnvelope.getString(object, "questionnaireVersion"),
                ApiEnvelope.getString(object, "assessmentPeriodStart"),
                ApiEnvelope.getDouble(object, "exhaustionScore"),
                ApiEnvelope.getDouble(object, "disengagementScore"),
                ApiEnvelope.getString(object, "submittedAt"));
    }

    @NotNull
    static List<HistoryEntry> parseHistory(@NotNull JsonElement objectElement) {
        List<HistoryEntry> history = new ArrayList<>();
        if (!objectElement.isJsonArray()) return history;
        for (JsonElement element : objectElement.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject entry = element.getAsJsonObject();
            history.add(new HistoryEntry(
                    ApiEnvelope.getString(entry, "questionnaireVersion"),
                    ApiEnvelope.getString(entry, "assessmentPeriodStart"),
                    ApiEnvelope.getDouble(entry, "exhaustionScore"),
                    ApiEnvelope.getDouble(entry, "disengagementScore"),
                    ApiEnvelope.getString(entry, "submittedAt")));
        }
        return history;
    }

    @NotNull
    static Map<String, Double> parseShapMap(@Nullable JsonObject object) {
        Map<String, Double> result = new LinkedHashMap<>();
        if (object == null) return result;
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isNumber()) {
                result.put(entry.getKey(), entry.getValue().getAsDouble());
            }
        }
        return result;
    }
}
