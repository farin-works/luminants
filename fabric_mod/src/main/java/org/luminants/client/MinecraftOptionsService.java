package org.luminants.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.GraphicsPreset;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.sounds.SoundSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The client thread alone reads/writes Minecraft Options. IPC requests consume
 * immutable JSON snapshots and submit a finite, typed allowlist of changes.
 */
final class MinecraftOptionsService {
    private record Def(String key, String section, String label, String kind,
                       double min, double max, double step, Object defaultValue,
                       List<String> choices, boolean restart) { }
    private record Update(String key, OptionInstance<Object> instance, Object value) { }
    record Bounds(double min, double max) { }

    private static Def bool(String key, String section, String label, boolean defaultValue) {
        return new Def(key, section, label, "boolean", 0, 1, 1, defaultValue, List.of(), false);
    }
    private static Def intNumber(String key, String section, String label, int min, int max, int step, int defaultValue) {
        return new Def(key, section, label, "integer", min, max, step, defaultValue, List.of(), false);
    }
    private static Def number(String key, String section, String label, double min, double max, double step, double defaultValue) {
        return new Def(key, section, label, "number", min, max, step, defaultValue, List.of(), false);
    }
    private static Def choice(String key, String section, String label, String defaultValue, String... options) {
        return new Def(key, section, label, "select", 0, 0, 0, defaultValue, List.of(options), false);
    }
    private static Def volume(String key, String label) {
        return number(key, "sound", label, 0, 1, .05, 1);
    }

    private static final List<Def> DEFINITIONS = List.of(
            bool("fullscreen", "display", "Полноэкранный режим", false),
            bool("vsync", "display", "Вертикальная синхронизация", true),
            intNumber("gameFps", "display", "Лимит FPS в игре", 10, 260, 10, 120),
            intNumber("guiScale", "display", "Масштаб интерфейса Minecraft", 0, 6, 1, 0),
            intNumber("fov", "display", "Поле зрения (FOV)", 30, 110, 1, 70),
            intNumber("renderDistance", "graphics", "Дальность прорисовки, чанки", 2, 32, 1, 12),
            intNumber("simulationDistance", "graphics", "Дальность симуляции, чанки", 5, 32, 1, 12),
            choice("graphicsPreset", "graphics", "Качество графики", "FANCY", "FAST", "FANCY", "FABULOUS", "CUSTOM"),
            number("entityDistance", "graphics", "Дальность сущностей", .5, 5, .25, 1),
            choice("particles", "graphics", "Частицы", "ALL", "ALL", "DECREASED", "MINIMAL"),
            choice("clouds", "graphics", "Облака", "FANCY", "OFF", "FAST", "FANCY"),
            intNumber("mipmap", "graphics", "Уровень Mipmap", 0, 4, 1, 4),
            number("brightness", "graphics", "Яркость", 0, 1, .05, .5),
            bool("cameraBob", "graphics", "Покачивание камеры", true),
            bool("entityShadows", "graphics", "Тени сущностей", true),
            number("mouseSensitivity", "controls", "Чувствительность мыши", 0, 1, .01, .5),
            bool("invertMouse", "controls", "Инверсия мыши по вертикали", false),
            bool("autoJump", "controls", "Автоматический прыжок", false),
            volume("volumeMaster", "Общая громкость"),
            volume("volumePlayers", "Звуки игроков"),
            volume("volumeHostile", "Враждебные сущности"),
            volume("volumeNeutral", "Дружественные сущности"),
            volume("volumeBlocks", "Блоки"),
            volume("volumeAmbient", "Окружение"),
            volume("volumeWeather", "Погода"),
            volume("volumeRecords", "Музыкальные блоки"),
            volume("volumeVoice", "Голосовой чат"),
            volume("volumeUi", "Звуки интерфейса Minecraft")
    );
    private static final Map<String, Def> BY_KEY = DEFINITIONS.stream()
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Def::key, entry -> entry));

    private final Minecraft minecraft;
    private volatile JsonObject current = new JsonObject();

    MinecraftOptionsService(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    JsonObject snapshot() {
        return current.deepCopy();
    }

    // Called only on Minecraft's client thread (periodically and around apply).
    boolean refresh() {
        Options options = minecraft.options;
        JsonObject fields = new JsonObject();
        for (Def def : DEFINITIONS) {
            OptionInstance<?> instance = option(options, def.key);
            if (instance == null) continue;
            JsonObject field = new JsonObject();
            field.addProperty("section", def.section);
            field.addProperty("label", def.label);
            field.addProperty("kind", def.kind);
            field.addProperty("available", true);
            field.addProperty("restartRequired", def.restart);
            Object value = instance.get();
            addValue(field, "value", value);
            addValue(field, "defaultValue", def.defaultValue);
            if (!def.choices.isEmpty()) {
                com.google.gson.JsonArray choices = new com.google.gson.JsonArray();
                for (String choice : def.choices) choices.add(choice);
                field.add("choices", choices);
            } else if (!"boolean".equals(def.kind)) {
                Bounds bounds = bounds(def, instance);
                field.addProperty("min", bounds.min());
                field.addProperty("max", bounds.max());
                field.addProperty("step", def.step);
            }
            fields.add(def.key, field);
        }
        JsonObject next = new JsonObject();
        next.add("fields", fields);
        boolean changed = !next.equals(current);
        if (changed) current = next;
        return changed;
    }

    private static void addValue(JsonObject target, String name, Object value) {
        if (value instanceof Number number) target.addProperty(name, number);
        else if (value instanceof Boolean bool) target.addProperty(name, bool);
        else if (value instanceof Enum<?> enumValue) target.addProperty(name, enumValue.name());
        else target.addProperty(name, String.valueOf(value));
    }

    /** Entire batch is type/range checked before the first OptionInstance.set(). */
    boolean apply(JsonObject requested) {
        return apply(requested, false);
    }

    boolean fullscreenValue() { return minecraft.options.fullscreen().get(); }

    void save() { minecraft.options.save(); }

    boolean apply(JsonObject requested, boolean provisionalFullscreen) {
        Options options = minecraft.options;
        List<Update> updates = validatedUpdates(requested);
        if (updates == null) return false;
        try {
            boolean changed = false;
            for (Update update : updates) {
                // Presets invoke vanilla callbacks which change other options;
                // explicit overrides must run after the preset, regardless of
                // incoming JSON insertion order. Recheck after those callbacks.
                if (Objects.equals(update.instance.get(), update.value)) continue;
                if (provisionalFullscreen && "fullscreen".equals(update.key)) {
                    // Persist unrelated options before toggling the provisional
                    // mode. The fullscreen value itself is saved only on confirm.
                    if (changed) options.save();
                    changed = false;
                    update.instance.set(update.value);
                    continue;
                }
                update.instance.set(update.value);
                changed = true;
            }
            if (changed) options.save();
            refresh();
            return true;
        } catch (RuntimeException failure) {
            System.getLogger(MinecraftOptionsService.class.getName())
                    .log(System.Logger.Level.WARNING, "Could not apply native Minecraft options", failure);
            refresh();
            return false;
        }
    }

    boolean validate(JsonObject requested) {
        return validatedUpdates(requested) != null;
    }

    private List<Update> validatedUpdates(JsonObject requested) {
        if (requested == null || requested.size() > DEFINITIONS.size()) return null;
        Options options = minecraft.options;
        List<Update> updates = new ArrayList<>();
        for (var entry : requested.entrySet()) {
            Def def = BY_KEY.get(entry.getKey());
            if (def == null) return null;
            OptionInstance<?> option = option(options, def.key);
            if (option == null) return null;
            Object value;
            try { value = parseValue(def, entry.getValue(), bounds(def, option)); }
            catch (RuntimeException invalid) { return null; }
            if (value == null) return null;
            @SuppressWarnings("unchecked")
            OptionInstance<Object> typed = (OptionInstance<Object>) option;
            // Minecraft's clamping/quantizing value sets may return a different
            // accepted value rather than an empty Optional. Reject that change
            // instead of reporting a successful setting that was never applied.
            if (!typed.values().validateValue(value).filter(value::equals).isPresent()) return null;
            updates.add(new Update(def.key, typed, value));
        }
        updates.sort(java.util.Comparator.comparingInt(update -> applyPriority(update.key)));
        return updates;
    }

    static int applyPriority(String key) {
        // Fullscreen can change GUI scale bounds and resize the browser.
        return "graphicsPreset".equals(key) ? 0 : "fullscreen".equals(key) ? 2 : 1;
    }

    private static Bounds bounds(Def def, OptionInstance<?> instance) {
        if (instance.values() instanceof OptionInstance.IntRangeBase range)
            return new Bounds(range.minInclusive(), range.maxInclusive());
        return new Bounds(def.min, def.max);
    }

    static Object parseValue(String key, JsonElement json, Bounds bounds) {
        Def def = BY_KEY.get(key);
        return def == null ? null : parseValue(def, json, bounds);
    }

    private static Object parseValue(Def def, JsonElement json, Bounds bounds) {
        if (json == null || !json.isJsonPrimitive()) return null;
        JsonPrimitive primitive = json.getAsJsonPrimitive();
        return switch (def.kind) {
            case "boolean" -> primitive.isBoolean() ? primitive.getAsBoolean() : null;
            case "integer" -> {
                if (!primitive.isNumber()) yield null;
                int value = primitive.getAsBigDecimal().intValueExact();
                yield value >= bounds.min() && value <= bounds.max() ? value : null;
            }
            case "number" -> {
                if (!primitive.isNumber()) yield null;
                double value = primitive.getAsDouble();
                yield Double.isFinite(value) && value >= bounds.min() && value <= bounds.max() ? value : null;
            }
            case "select" -> {
                if (!primitive.isString() || !def.choices.contains(primitive.getAsString())) yield null;
                String name = primitive.getAsString();
                yield switch (def.key) {
                    case "graphicsPreset" -> GraphicsPreset.valueOf(name);
                    case "clouds" -> CloudStatus.valueOf(name);
                    case "particles" -> ParticleStatus.valueOf(name);
                    default -> null;
                };
            }
            default -> null;
        };
    }

    /** Explicit mappings: new browser keys cannot read arbitrary game state. */
    private static OptionInstance<?> option(Options options, String key) {
        return switch (key) {
            case "fullscreen" -> options.fullscreen();
            case "vsync" -> options.enableVsync();
            case "gameFps" -> options.framerateLimit();
            case "guiScale" -> options.guiScale();
            case "fov" -> options.fov();
            case "renderDistance" -> options.renderDistance();
            case "simulationDistance" -> options.simulationDistance();
            case "graphicsPreset" -> options.graphicsPreset();
            case "entityDistance" -> options.entityDistanceScaling();
            case "particles" -> options.particles();
            case "clouds" -> options.cloudStatus();
            case "mipmap" -> options.mipmapLevels();
            case "brightness" -> options.gamma();
            case "cameraBob" -> options.bobView();
            case "entityShadows" -> options.entityShadows();
            case "mouseSensitivity" -> options.sensitivity();
            case "invertMouse" -> options.invertMouseY();
            case "autoJump" -> options.autoJump();
            case "volumeMaster" -> options.getSoundSourceOptionInstance(SoundSource.MASTER);
            case "volumePlayers" -> options.getSoundSourceOptionInstance(SoundSource.PLAYERS);
            case "volumeHostile" -> options.getSoundSourceOptionInstance(SoundSource.HOSTILE);
            case "volumeNeutral" -> options.getSoundSourceOptionInstance(SoundSource.NEUTRAL);
            case "volumeBlocks" -> options.getSoundSourceOptionInstance(SoundSource.BLOCKS);
            case "volumeAmbient" -> options.getSoundSourceOptionInstance(SoundSource.AMBIENT);
            case "volumeWeather" -> options.getSoundSourceOptionInstance(SoundSource.WEATHER);
            case "volumeRecords" -> options.getSoundSourceOptionInstance(SoundSource.RECORDS);
            case "volumeVoice" -> options.getSoundSourceOptionInstance(SoundSource.VOICE);
            case "volumeUi" -> options.getSoundSourceOptionInstance(SoundSource.UI);
            default -> null;
        };
    }
}
