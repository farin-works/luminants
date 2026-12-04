package org.luminants.client.ui.page;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Read-only view of LobbyRuntime's validated snapshot. */
public final class LobbyData {
    public record Mode(String id, String label) {}
    public static final List<Mode> MODES = List.of(
            new Mode("vanilla_end_game", "Vanilla End Game"), new Mode("sumo", "Sumo"),
            new Mode("boxing", "Boxing"), new Mode("uhc", "UHC"),
            new Mode("pot_nodebuff", "Pot / NoDebuff"));
    private static final Map<String,String> TIERS = Map.ofEntries(
            Map.entry("CADET","Курсант"), Map.entry("DEBUTANT","Дебютант"),
            Map.entry("ASPIRANT","Аспирант"), Map.entry("CONTENDER","Претендент"),
            Map.entry("DUELIST","Дуэлянт"), Map.entry("COMBATANT","Комбатант"),
            Map.entry("RESONANT","Резонант"), Map.entry("RADIANT","Радиант"),
            Map.entry("LUMINANT","Люминант"));
    private static final Map<String,String> RESULTS = Map.ofEntries(
            Map.entry("WIN","Победа"), Map.entry("LOSS","Поражение"), Map.entry("DRAW","Ничья"),
            Map.entry("CANCELLED","Отмена"), Map.entry("TECHNICAL_FAILURE","Технический сбой"),
            Map.entry("TECHNICAL_WIN","Тех. победа"), Map.entry("TECHNICAL_LOSS","Тех. поражение"));

    private LobbyData() {}

    public static JsonObject object(JsonObject parent, String key) {
        var e = parent == null ? null : parent.get(key);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    }

    public static JsonArray items(JsonObject parent) {
        var e = parent == null ? null : parent.get("items");
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    public static String string(JsonObject parent, String key, String fallback) {
        try {
            var e = parent == null ? null : parent.get(key);
            return e == null || e.isJsonNull() || !e.isJsonPrimitive() ? fallback : e.getAsString();
        } catch (RuntimeException invalid) { return fallback; }
    }

    public static int number(JsonObject parent, String key, int fallback) {
        try {
            var e = parent == null ? null : parent.get(key);
            return e == null || e.isJsonNull() ? fallback : e.getAsInt();
        } catch (RuntimeException invalid) { return fallback; }
    }

    public static boolean bool(JsonObject parent, String key, boolean fallback) {
        try {
            var e = parent == null ? null : parent.get(key);
            return e == null || e.isJsonNull() ? fallback : e.getAsBoolean();
        } catch (RuntimeException invalid) { return fallback; }
    }

    public static String modeName(String id) {
        return MODES.stream().filter(mode -> mode.id.equals(id)).findFirst().map(Mode::label).orElse(id);
    }

    public static String tier(JsonObject row) {
        JsonObject tier = object(row,"tier");
        if (tier.isEmpty()) return "—";
        if (bool(tier,"calibrating",false) || number(row,"matchesPlayed",10) < 10) return "Калибровка";
        String name = string(tier,"name","—");
        return TIERS.getOrDefault(name, name);
    }

    public static String result(String id) { return RESULTS.getOrDefault(id, id); }

    public static String winrate(JsonObject row) {
        int wins = number(row,"wins",-1), losses = number(row,"losses",-1);
        if (wins < 0 || losses < 0 || (long)wins + losses == 0) return "—";
        return String.format(Locale.ROOT, "%.1f%%", 100d * wins / ((long)wins + losses));
    }

    public static String date(String raw) {
        if (raw.length() < 10) return "—";
        try {
            var date = LocalDate.parse(raw.substring(0,10));
            return String.format(Locale.ROOT, "%02d.%02d.%04d", date.getDayOfMonth(), date.getMonthValue(), date.getYear());
        } catch (RuntimeException invalid) { return "—"; }
    }

    public static String emptyMessage(JsonObject snapshot, String status, String empty) {
        return switch (string(snapshot,status,"")) {
            case "LOADING" -> "Загрузка данных…";
            case "ERROR" -> "Не удалось загрузить данные. Нажмите «Обновить».";
            case "READY", "EMPTY" -> empty;
            default -> "Данные пока недоступны";
        };
    }

    public static boolean verified(JsonObject snapshot) {
        return bool(snapshot,"authenticated",false) && bool(snapshot,"backendAvailable",false)
                && "READY".equals(string(snapshot,"phase",""))
                && "CONNECTED".equals(string(snapshot,"connection",""));
    }
}
