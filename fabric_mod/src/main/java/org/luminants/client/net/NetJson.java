package org.luminants.client.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** Strict, small Gson helpers; malformed server data never becomes guessed UI state. */
final class NetJson {
    private NetJson() { }

    static JsonObject parse(String text) {
        try {
            JsonElement value = JsonParser.parseString(text);
            if (!value.isJsonObject()) throw invalid();
            return value.getAsJsonObject();
        } catch (RuntimeException ex) {
            throw invalid();
        }
    }

    static JsonObject object(JsonObject data, String key) {
        JsonElement v = data.get(key);
        if (v == null || !v.isJsonObject()) throw invalid();
        return v.getAsJsonObject();
    }

    static JsonObject optionalObject(JsonObject data, String key) {
        JsonElement v = data.get(key);
        if (v == null || v instanceof JsonNull) return null;
        if (!v.isJsonObject()) throw invalid();
        return v.getAsJsonObject();
    }

    static String string(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw invalid();
        return e.getAsString();
    }

    static String optionalString(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e == null || e.isJsonNull() ? null : string(obj, key);
    }

    static UUID uuid(JsonObject obj, String key) {
        String value = string(obj, key);
        try {
            UUID parsed = UUID.fromString(value);
            // UUID.fromString is intentionally lenient on short component widths.
            if (!parsed.toString().equalsIgnoreCase(value)) throw invalid();
            return parsed;
        } catch (IllegalArgumentException e) { throw invalid(); }
    }

    static UUID optionalUuid(JsonObject obj, String key) {
        return optionalString(obj, key) == null ? null : uuid(obj, key);
    }

    static Instant instant(JsonObject obj, String key) {
        try { return Instant.parse(string(obj, key)); }
        catch (DateTimeParseException ex) { throw invalid(); }
    }

    static Instant optionalInstant(JsonObject obj, String key) {
        return optionalString(obj, key) == null ? null : instant(obj, key);
    }

    static int integer(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw invalid();
        try { return Integer.parseInt(e.getAsString()); }
        catch (NumberFormatException ex) { throw invalid(); }
    }

    static Integer optionalInteger(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e == null || e.isJsonNull() ? null : integer(obj, key);
    }

    static boolean bool(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) throw invalid();
        return e.getAsBoolean();
    }

    static Boolean optionalBool(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e == null || e.isJsonNull() ? null : bool(obj, key);
    }

    static <T> List<T> array(JsonObject obj, String key, Function<JsonObject, T> mapper) {
        JsonElement e = obj.get(key);
        if (!(e instanceof JsonArray values) || values.size() > 200) throw invalid();
        ArrayList<T> result = new ArrayList<>(values.size());
        for (JsonElement value : values) {
            if (!value.isJsonObject()) throw invalid();
            result.add(mapper.apply(value.getAsJsonObject()));
        }
        return List.copyOf(result);
    }

    static BackendError invalid() { return new BackendError(BackendError.Code.PROTOCOL_ERROR); }
}
