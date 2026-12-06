package siatelemetryplugin.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Shared parsing for the common SIA-Core response envelope used by every
 * verified endpoint in this contract: {@code {"code":"000","object":...}}.
 * A response is only ever treated as successful when it parses as a JSON
 * object, carries {@code code == "000"}, and has an {@code object} member —
 * malformed/unexpected shapes are never guessed at or partially trusted.
 */
public final class ApiEnvelope {

    public static final String SUCCESS_CODE = "000";

    private ApiEnvelope() {
    }

    /**
     * Parses {@code body} as the standard envelope and returns the
     * {@code object} member only when {@code code == "000"} and
     * {@code object} is itself a JSON object. Returns {@code null} for any
     * other shape (parse failure, missing fields, non-"000" code, or a
     * non-object {@code object} member) — callers must never fabricate
     * fields from a null result.
     */
    @Nullable
    public static JsonObject parseSuccessObject(@Nullable String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonElement root = JsonParser.parseString(body);
            if (!root.isJsonObject()) return null;
            JsonObject r = root.getAsJsonObject();
            if (!r.has("code") || !r.get("code").isJsonPrimitive()) return null;
            if (!SUCCESS_CODE.equals(r.get("code").getAsString())) return null;
            if (!r.has("object") || !r.get("object").isJsonObject()) return null;
            return r.getAsJsonObject("object");
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns the given string member, or {@code null} if absent/not a string-compatible primitive. */
    @Nullable
    public static String getString(@NotNull JsonObject object, @NotNull String member) {
        return object.has(member) && !object.get(member).isJsonNull() && object.get(member).isJsonPrimitive()
                ? object.get(member).getAsString() : null;
    }

    @Nullable
    public static Double getDouble(@NotNull JsonObject object, @NotNull String member) {
        return object.has(member) && !object.get(member).isJsonNull() && object.get(member).isJsonPrimitive()
                ? object.get(member).getAsDouble() : null;
    }

    @Nullable
    public static Boolean getBoolean(@NotNull JsonObject object, @NotNull String member) {
        return object.has(member) && !object.get(member).isJsonNull() && object.get(member).isJsonPrimitive()
                ? object.get(member).getAsBoolean() : null;
    }

    @Nullable
    public static Integer getInt(@NotNull JsonObject object, @NotNull String member) {
        return object.has(member) && !object.get(member).isJsonNull() && object.get(member).isJsonPrimitive()
                ? object.get(member).getAsInt() : null;
    }
}
