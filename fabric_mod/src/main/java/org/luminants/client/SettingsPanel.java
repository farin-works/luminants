package org.luminants.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.wispforest.owo.ui.component.ButtonComponent;
import io.wispforest.owo.ui.component.LabelComponent;
import io.wispforest.owo.ui.component.SlimSliderComponent;
import io.wispforest.owo.ui.component.UIComponents;
import io.wispforest.owo.ui.container.FlowLayout;
import io.wispforest.owo.ui.container.ScrollContainer;
import io.wispforest.owo.ui.container.UIContainers;
import io.wispforest.owo.ui.core.Color;
import io.wispforest.owo.ui.core.HorizontalAlignment;
import io.wispforest.owo.ui.core.Insets;
import io.wispforest.owo.ui.core.Sizing;
import io.wispforest.owo.ui.core.Surface;
import io.wispforest.owo.ui.core.UIComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import org.luminants.client.ui.theme.LobbyTheme;

import java.util.ArrayList;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Fullscreen settings layer within the same live lobby composition. Owo owns
 * focus, clipping and mouse capture; Minecraft Options change only on Apply.
 */
final class SettingsPanel {
    private static final int FOREGROUND = LobbyTheme.FOREGROUND;
    private static final int MUTED = LobbyTheme.MUTED;
    private static final int ACCENT = LobbyTheme.ACCENT;
    private static final int ROW_EVEN = 0x181A1C24;
    private static final int ROW_ODD = 0x2B1A1C24;
    private static final Map<UIComponent, WeakReference<View>> ACTIVE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private SettingsPanel() { }

    static UIComponent create(LobbyRuntime runtime, Runnable onExit) {
        View view = new View(runtime, onExit);
        ACTIVE.put(view.root, new WeakReference<>(view));
        return view.root;
    }

    /** Let the screen delegate Escape without disturbing the active Minecraft screen. */
    static boolean escape(UIComponent root) {
        View view = owner(root);
        if (view == null) return false;
        switch (SettingsInputPolicy.onEscape(view.openSelect != null, view.fullscreenDialog,
                view.leaveDialog)) {
            case CLOSE_DROPDOWN -> {
                view.openSelect = null;
                view.redraw();
            }
            case REVERT_FULLSCREEN, CLOSE_LEAVE_DIALOG, CLOSE_SETTINGS -> view.close();
        }
        return true;
    }

    /** Reconcile confirmation expiry; ordinary backend refreshes leave drafts untouched. */
    static void tick(UIComponent root) {
        View view = owner(root);
        if (view == null || !view.fullscreenDialog || view.runtime.fullscreenConfirmationPending()) return;
        view.fullscreenDialog = false;
        view.draft.refresh(view.runtime.snapshot());
        view.redraw();
    }

    private static View owner(UIComponent root) {
        WeakReference<View> ref = ACTIVE.get(root);
        return ref == null ? null : ref.get();
    }

    private static final class View {
        private final LobbyRuntime runtime;
        private final Runnable onExit;
        private final SettingsDraft draft;
        private final FlowLayout root = UIContainers.verticalFlow(Sizing.fill(), Sizing.fill());
        private final FlowLayout rows = UIContainers.verticalFlow(Sizing.fill(), Sizing.content());
        private final FlowLayout content;
        private final LabelComponent feedback = UIComponents.label(uiText("Параметры Minecraft и Luminants"));
        private SettingsDraft.Category category = SettingsDraft.Category.GENERAL;
        private boolean fullscreenDialog;
        private boolean leaveDialog;
        private String openSelect;

        View(LobbyRuntime runtime, Runnable onExit) {
            this.runtime = runtime;
            this.onExit = onExit;
            runtime.refreshNativeOptions();
            this.draft = new SettingsDraft(runtime.snapshot());
            int viewport = Minecraft.getInstance().getWindow().getGuiScaledWidth();
            int columnPercent = SettingsLayout.columnPercent(viewport);
            int tabWidth = SettingsLayout.tabWidth(viewport);
            this.content = UIContainers.verticalFlow(Sizing.fill(columnPercent), Sizing.expand());

            // One blur quad over the background layer, then 12% black; the
            // settings descendants are painted afterwards without blur.
            root.surface(backdrop(runtime.snapshot()));
            root.horizontalAlignment(HorizontalAlignment.CENTER);
            root.padding(Insets.of(16));
            root.gap(10);

            FlowLayout title = UIContainers.horizontalFlow(Sizing.fill(columnPercent), Sizing.fixed(28));
            title.child(text("НАСТРОЙКИ", FOREGROUND));
            title.child(UIComponents.spacer());
            title.child(button("ЗАКРЫТЬ  ×", this::close, 98, 22));
            root.child(title);

            FlowLayout tabs = UIContainers.horizontalFlow(Sizing.fill(columnPercent), Sizing.fixed(28));
            tabs.gap(2);
            for (SettingsDraft.Category next : SettingsDraft.Category.values()) {
                String label = switch (next) {
                    case GENERAL -> "ОБЩИЕ";
                    case CONTROLS -> "УПРАВЛЕНИЕ";
                    case GRAPHICS -> "ГРАФИКА";
                    case AUDIO -> "ЗВУК";
                };
                tabs.child(button(label, () -> {
                    if (category == next || fullscreenDialog) return;
                    openSelect = null;
                    category = next;
                    redraw();
                }, tabWidth, 24));
            }
            tabs.surface(Surface.flat(0x20101014));
            root.child(tabs);

            ScrollContainer<FlowLayout> scroll = UIContainers.verticalScroll(Sizing.fill(), Sizing.fill(), rows);
            scroll.scrollbarThiccness(2).scrollbar(ScrollContainer.Scrollbar.flat(Color.ofArgb(MUTED)));
            content.child(scroll);
            root.child(content);

            FlowLayout actions = UIContainers.horizontalFlow(Sizing.fill(columnPercent), Sizing.fixed(34));
            actions.horizontalAlignment(HorizontalAlignment.CENTER);
            actions.gap(6);
            actions.child(button("СБРОС КАТЕГОРИИ", () -> {
                if (fullscreenDialog || leaveDialog) return;
                draft.reset(category);
                redraw();
            }, 145, 26));
            actions.child(button("ОТМЕНА", () -> {
                if (fullscreenDialog || leaveDialog) return;
                draft.cancel();
                redraw();
            }, 95, 26));
            actions.child(button("ПРИМЕНИТЬ", this::apply, 113, 26));
            root.child(actions);
            feedback.color(Color.ofArgb(MUTED));
            root.child(feedback);
            redraw();
        }

        private void redraw() {
            rows.clearChildren();
            if (leaveDialog) {
                group("НЕСОХРАНЁННЫЕ ИЗМЕНЕНИЯ");
                rows.child(text("Параметры этой вкладки ещё не применены.", FOREGROUND));
                FlowLayout action = UIContainers.horizontalFlow(Sizing.fill(), Sizing.fixed(36));
                action.gap(8);
                action.child(button("ОСТАТЬСЯ", () -> {
                    leaveDialog = false;
                    redraw();
                }, 115, 26));
                action.child(button("БЕЗ СОХРАНЕНИЯ", () -> {
                    draft.cancel();
                    leaveDialog = false;
                    onExit.run();
                }, 160, 26));
                action.child(button("ПРИМЕНИТЬ", () -> {
                    leaveDialog = false;
                    if (!draft.apply(runtime)) {
                        redraw();
                        feedback.text(uiText("Не удалось применить изменения. Проверьте параметры."));
                        return;
                    }
                    root.surface(backdrop(runtime.snapshot()));
                    if (runtime.fullscreenConfirmationPending()) {
                        fullscreenDialog = true;
                        redraw();
                    } else onExit.run();
                }, 124, 26));
                rows.child(action);
                return;
            }
            if (fullscreenDialog) {
                group("ПОДТВЕРЖДЕНИЕ РЕЖИМА ЭКРАНА");
                rows.child(text("Сохранить новый полноэкранный режим? Через 12 секунд он вернётся автоматически.", FOREGROUND));
                FlowLayout action = UIContainers.horizontalFlow(Sizing.fill(), Sizing.fixed(36));
                action.gap(8);
                action.child(button("СОХРАНИТЬ", () -> settleFullscreen(true), 120, 26));
                action.child(button("ВЕРНУТЬ", () -> settleFullscreen(false), 120, 26));
                rows.child(action);
                return;
            }

            switch (category) {
                case GENERAL -> {
                    group("ИНТЕРФЕЙС LUMINANTS");
                    lobbyRow("reducedMotion", "Упрощённые анимации", "boolean");
                }
                case CONTROLS -> {
                    group("МЫШЬ И УПРАВЛЕНИЕ");
                    nativeRows("controls");
                }
                case GRAPHICS -> {
                    group("ЭКРАН");
                    nativeRows("display");
                    group("ГРАФИКА MINECRAFT");
                    nativeRows("graphics");
                    group("ЛОББИ LUMINANTS");
                    lobbyRow("lobbyFrameRate", "Лимит FPS в лобби", "fps");
                    lobbyRow("videoEnabled", "Видеофон", "boolean");
                    lobbyRow("skinAnimationEnabled", "Анимация персонажа", "boolean");
                    lobbyRow("effectsQuality", "Качество эффектов", "select");
                }
                case AUDIO -> {
                    group("ЗВУКИ MINECRAFT");
                    nativeRows("sound");
                    group("МУЗЫКА ИНТЕРФЕЙСА LUMINANTS");
                    lobbyRow("musicEnabled", "Музыка лобби", "boolean");
                    lobbyRow("musicVolume", "Громкость музыки лобби", "volume");
                }
            }
            feedback.text(uiText(draft.stale()
                    ? "Параметры Minecraft изменились. Отмените черновик и повторите изменения."
                    : draft.dirty() ? "Есть несохранённые изменения" : "Все изменения сохранены"));
        }

        private void group(String name) {
            LabelComponent label = text(name, MUTED);
            label.margins(Insets.top(12));
            rows.child(label);
        }

        private void nativeRows(String section) {
            JsonObject fields = draft.fields();
            for (var entry : fields.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject metadata = entry.getValue().getAsJsonObject();
                if (!section.equals(string(metadata, "section"))) continue;
                if (metadata.has("available") && !metadata.get("available").getAsBoolean()) continue;
                String key = entry.getKey();
                JsonElement value = draft.value(true, key);
                String kind = string(metadata, "kind");
                FlowLayout row = row(string(metadata, "label"));
                row.child(control(true, key, kind, value, metadata));
                rows.child(row);
                if (key.equals(openSelect)) rows.child(choices(true, key, kind, metadata));
            }
        }

        private void lobbyRow(String key, String label, String kind) {
            FlowLayout row = row(label);
            row.child(control(false, key, kind, draft.value(false, key), null));
            rows.child(row);
            if (key.equals(openSelect)) rows.child(choices(false, key, kind, null));
        }

        private FlowLayout row(String label) {
            FlowLayout result = UIContainers.horizontalFlow(Sizing.fill(), Sizing.fixed(34));
            result.verticalAlignment(io.wispforest.owo.ui.core.VerticalAlignment.CENTER);
            result.padding(Insets.horizontal(10));
            result.surface(Surface.flat(rows.children().size() % 2 == 0 ? ROW_EVEN : ROW_ODD));
            result.child(UIComponents.label(uiText(label)).color(Color.ofArgb(FOREGROUND))
                    .sizing(Sizing.fill(49), Sizing.content()));
            return result;
        }

        private UIComponent control(boolean nativeOption, String key, String kind,
                                    JsonElement value, JsonObject metadata) {
            FlowLayout box = UIContainers.horizontalFlow(Sizing.fill(51), Sizing.fixed(25));
            box.horizontalAlignment(HorizontalAlignment.RIGHT);
            box.verticalAlignment(io.wispforest.owo.ui.core.VerticalAlignment.CENTER);
            box.gap(6);
            if ("boolean".equals(kind)) {
                boolean enabled = value != null && value.getAsBoolean();
                box.child(button(enabled ? "ВКЛ" : "ВЫКЛ", () -> {
                    draft.edit(nativeOption, key, new JsonPrimitive(!enabled));
                    redraw();
                }, 88, 23));
            } else if ("select".equals(kind) || "fps".equals(kind)) {
                String selected = value == null ? "" : value.getAsString();
                box.child(button(selected + "  ▾", () -> {
                    openSelect = key.equals(openSelect) ? null : key;
                    redraw();
                }, 127, 23));
            } else {
                double min = metadata == null ? 0 : number(metadata, "min", 0);
                double max = metadata == null ? 1 : number(metadata, "max", 1);
                double step = metadata == null ? .05 : number(metadata, "step", 1);
                double current = value == null ? min : value.getAsDouble();
                boolean integer = "integer".equals(kind);
                LabelComponent currentLabel = UIComponents.label(uiText(format(current, key)));
                currentLabel.color(Color.ofArgb(MUTED));
                var slider = UIComponents.slimSlider(SlimSliderComponent.Axis.HORIZONTAL);
                slider.sizing(Sizing.fill(71), Sizing.fixed(16));
                slider.min(min).max(max).stepSize(step).value(current);
                slider.onChanged().subscribe(next -> {
                    JsonPrimitive edited = integer ? new JsonPrimitive((int)Math.round(next)) : new JsonPrimitive(next);
                    draft.edit(nativeOption, key, edited);
                    currentLabel.text(uiText(format(next, key)));
                    feedback.text(uiText("Есть несохранённые изменения"));
                });
                box.child(slider);
                box.child(currentLabel.sizing(Sizing.fixed(58), Sizing.content()));
            }
            return box;
        }

        private FlowLayout choices(boolean nativeOption, String key, String kind, JsonObject metadata) {
            List<String> values = new ArrayList<>();
            if ("fps".equals(kind)) {
                values.addAll(List.of("30", "45", "60", "90", "120", "144", "165", "240"));
            }
            else if (!nativeOption) values.addAll(List.of("LOW", "MEDIUM", "HIGH"));
            else if (metadata != null && metadata.has("choices")) {
                JsonArray options = metadata.getAsJsonArray("choices");
                for (JsonElement option : options) {
                    if (option.isJsonPrimitive() && !"CUSTOM".equals(option.getAsString()))
                        values.add(option.getAsString());
                }
            }
            FlowLayout list = UIContainers.verticalFlow(Sizing.fill(), Sizing.content());
            list.padding(Insets.of(3));
            list.gap(2);
            list.horizontalAlignment(HorizontalAlignment.RIGHT);
            list.surface(Surface.flat(0xF019191E));
            for (String choice : values) list.child(button(choice, () -> {
                draft.edit(nativeOption, key, "fps".equals(kind)
                        ? new JsonPrimitive(Integer.parseInt(choice)) : new JsonPrimitive(choice));
                openSelect = null;
                redraw();
            }, 146, 22));
            return list;
        }

        private void apply() {
            if (fullscreenDialog || leaveDialog) return;
            if (!draft.apply(runtime)) {
                feedback.text(uiText("Изменения не применены. Проверьте настройки и повторите попытку."));
                return;
            }
            root.surface(backdrop(runtime.snapshot()));
            if (runtime.fullscreenConfirmationPending()) {
                fullscreenDialog = true;
            }
            redraw();
        }

        private void settleFullscreen(boolean keep) {
            JsonObject snapshot = runtime.snapshot();
            if (!snapshot.has("fullscreenConfirmation") || snapshot.get("fullscreenConfirmation").isJsonNull()) {
                fullscreenDialog = false;
                redraw();
                return;
            }
            JsonObject confirmation = snapshot.getAsJsonObject("fullscreenConfirmation");
            runtime.finishFullscreenConfirmation(confirmation.get("id").getAsLong(), keep);
            fullscreenDialog = false;
            draft.refresh(runtime.snapshot());
            redraw();
        }

        private void close() {
            if (fullscreenDialog) {
                settleFullscreen(false);
                return;
            }
            if (leaveDialog) {
                leaveDialog = false;
                redraw();
                return;
            }
            if (draft.dirty()) {
                leaveDialog = true;
                redraw();
                return;
            }
            onExit.run();
        }
    }

    private static LabelComponent text(String text, int color) {
        return UIComponents.label(uiText(text)).color(Color.ofArgb(color));
    }

    private static ButtonComponent button(String label, Runnable action, int width, int height) {
        ButtonComponent button = UIComponents.button(uiText(label), ignored -> action.run());
        button.sizing(Sizing.fixed(width), Sizing.fixed(height));
        button.textShadow(false);
        button.renderer(ButtonComponent.Renderer.flat(0xA021222A, ACCENT, 0x66393940));
        return button;
    }

    private static String string(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : "";
    }

    private static Component uiText(String value) {
        return LobbyTheme.text(value);
    }

    private static Surface backdrop(JsonObject snapshot) {
        JsonObject settings = snapshot.has("settings") && snapshot.get("settings").isJsonObject()
                ? snapshot.getAsJsonObject("settings") : new JsonObject();
        String effectsQuality = string(settings, "effectsQuality");
        return Surface.blur(SettingsLayout.blurQuality(effectsQuality), 10)
                .and(Surface.flat(0x1F000000));
    }

    private static double number(JsonObject obj, String key, double fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsDouble() : fallback;
    }

    private static String format(double v, String key) {
        if (key.startsWith("volume") || "musicVolume".equals(key) || "uiVolume".equals(key))
            return Math.round(v * 100) + "%";
        if ("guiScale".equals(key) && v == 0) return "АВТО";
        if (v == Math.rint(v)) return Long.toString(Math.round(v));
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }
}
