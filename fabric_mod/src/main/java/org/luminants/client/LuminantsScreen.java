package org.luminants.client;

import com.google.gson.JsonObject;
import io.wispforest.owo.ui.base.BaseOwoScreen;
import io.wispforest.owo.ui.component.UIComponents;
import io.wispforest.owo.ui.container.FlowLayout;
import io.wispforest.owo.ui.container.UIContainers;
import io.wispforest.owo.ui.core.*;
import java.util.function.BooleanSupplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
import org.luminants.client.rendering.video.VideoBackground;
import org.luminants.client.rendering.player.PlayerPreview;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import org.luminants.client.ui.animation.StartupSequence;
import org.luminants.client.ui.component.StartupOverlay;
import org.luminants.client.ui.page.LobbyPages;
import org.luminants.client.ui.screen.LobbyNavigation;
import org.luminants.client.ui.screen.LobbyNavigation.Tab;

import static org.luminants.client.ui.page.LobbyData.*;
import static org.luminants.client.ui.theme.LobbyTheme.*;

/** Native lobby; all widgets run on the Minecraft client thread. */
public final class LuminantsScreen extends BaseOwoScreen<FlowLayout> {
    private final LobbyRuntime runtime;
    private StartupSequence startup;
    private long startupStarted;
    private boolean startupSurfaceMounted;
    private final VideoBackground video = new VideoBackground();
    private final PlayerPreview player = new PlayerPreview();
    private boolean playerDragging;
    private Boolean videoEnabled, skinAnimated;
    private String previewNickname;
    private final LobbyNavigation navigation = new LobbyNavigation();
    private JsonObject state = new JsonObject();
    private long version = Long.MIN_VALUE, lastOptionsRefresh;
    private boolean disposed, rebuildRequested = true;
    private String countryDraft = "";
    private String localError = "";
    private int builtWidth, builtHeight;
    private FlowLayout settingsBackdrop;
    private UIComponent settingsView;

    LuminantsScreen(LobbyRuntime runtime) {
        super(Component.literal("Luminants"));
        this.runtime = runtime;
    }

    @Override protected OwoUIAdapter<FlowLayout> createAdapter() {
        return OwoUIAdapter.create(this, UIContainers::verticalFlow);
    }

    @Override protected void build(FlowLayout root) {
        if (startup == null) {
            startupStarted = System.nanoTime();
            startup = new StartupSequence(startupStarted);
        }
        refreshSnapshot();
        rebuild(root);
    }

    @Override protected void init() {
        super.init();
        if (builtWidth != width || builtHeight != height) rebuildRequested = true;
    }

    @Override public void tick() {
        super.tick();
        if (disposed || uiAdapter == null) return;
        long now = System.nanoTime();
        runtime.tickFullscreenConfirmation();
        if (settingsView != null) SettingsPanel.tick(settingsView);
        if (now - lastOptionsRefresh >= 1_000_000_000L) {
            runtime.refreshNativeOptions();
            lastOptionsRefresh = now;
        }
        var previous = startup.stage();
        if (runtime.version() != version) {
            refreshSnapshot();
            if (navigation.current() != Tab.SETTINGS && !(startupSurfaceMounted && loadingStartup())) rebuildRequested = true;
        } else updateStartup();
        if (startup.stage() != previous && navigation.current() != Tab.SETTINGS
                && !(startupSurfaceMounted && loadingStartup())) rebuildRequested = true;
        // Never destroy a draft on a resize or network state revision.
        if (rebuildRequested && navigation.current() == Tab.SETTINGS && settingsView != null) {
            builtWidth = width; builtHeight = height;
            prepareSettingsBackdrop();
            rebuildRequested = false;
        }
        if (rebuildRequested) rebuild(uiAdapter.rootComponent);
    }

    private void refreshSnapshot() {
        state = runtime.snapshot();
        version = state.has("version") ? state.get("version").getAsLong() : runtime.version();
        updateStartup();
        var settings = object(state,"settings");
        boolean nextVideo = bool(settings,"videoEnabled",true);
        boolean nextAnimation = bool(settings,"skinAnimationEnabled",true)
                && !bool(settings,"reducedMotion",false);
        if (videoEnabled == null || videoEnabled != nextVideo) {
            videoEnabled = nextVideo;
            video.setEnabled(nextVideo);
        }
        if (skinAnimated == null || skinAnimated != nextAnimation) {
            skinAnimated = nextAnimation;
            player.setAnimated(nextAnimation);
        }
        String nextNickname = verified(state) ? string(object(state,"profile"),"nickname","") : null;
        if (!java.util.Objects.equals(previewNickname,nextNickname)) {
            previewNickname = nextNickname;
            player.setNickname(nextNickname);
        }
    }

    private void updateStartup() {
        startup.update(verified(state), "ERROR".equals(string(state,"phase","")),
                "RECONNECTING".equals(string(state,"connection","")),
                bool(object(state,"settings"),"reducedMotion",false), System.nanoTime());
    }

    private boolean blocked() {
        return bool(state,"testWorldPending",false) || runtime.fullscreenConfirmationPending();
    }

    private void navigate(Tab target) {
        if (navigation.navigate(target, startup.shown(), blocked())) {
            playerDragging = false;
            rebuildRequested = true;
        }
    }

    private boolean loadingStartup() {
        return !startup.shown() && startup.stage() != StartupSequence.Stage.ERROR;
    }

    private void rebuild(FlowLayout root) {
        builtWidth = width; builtHeight = height; rebuildRequested = false;
        startupSurfaceMounted = false;
        root.surface(Surface.BLANK);
        root.clearChildren();
        root.padding(Insets.none());
        root.gap(0);
        navigation.enforceStartup(startup.shown());
        if (navigation.current() != Tab.SETTINGS) {
            settingsBackdrop = null;
            settingsView = null;
        }
        if (bool(state,"testWorldPending",false)) {
            overlay(root,"СОЗДАНИЕ ЛОКАЛЬНОГО МИРА","Суперплоский мир · Выживание · Нормальная сложность",false);
            return;
        }
        if (startup.stage() == StartupSequence.Stage.ERROR && !startup.shown()) {
            String message = string(object(state,"error"),"message","Не удалось подтвердить сессию Luminants");
            overlay(root,"ОШИБКА ПОДКЛЮЧЕНИЯ",message,true);
            return;
        }
        if (startup.stage() == StartupSequence.Stage.AUTHORIZING || startup.stage() == StartupSequence.Stage.REVEALING
                || startup.stage() == StartupSequence.Stage.RECONNECTING && !startup.shown()) {
            startupSurfaceMounted = true;
            root.surface(StartupOverlay.surface(
                    () -> System.nanoTime()-startupStarted,
                    () -> bool(object(state,"settings"),"reducedMotion",false),
                    () -> 1-startup.reveal(System.nanoTime())));

            return;
        }
        if (navigation.current() == Tab.SETTINGS) {
            prepareSettingsBackdrop();
            settingsView = SettingsPanel.create(runtime, () -> navigate(Tab.PLAY));
            root.child(settingsView);
            return;
        }
        root.child(lobbyShell(navigation.current()));
    }

    private FlowLayout lobbyShell(Tab displayTab) {
        var shell = column(Sizing.fill(),Sizing.fill(),6);
        shell.padding(Insets.of(6));
        shell.child(header(displayTab));
        if (!verified(state)) {
            var notice = row(Sizing.fill(),Sizing.fixed(22),4);
            notice.surface(Surface.flat(SOFT));
            notice.child(label("Соединение потеряно",DANGER));
            notice.child(UIComponents.spacer());
            notice.child(button("Повторить",false,true,Sizing.content(6),20,() -> perform(runtime::retryConnection)));
            shell.child(notice);
        }
        String warning = !localError.isBlank() ? localError : string(state,"testWorldError","");
        if (!warning.isBlank()) shell.child(label(warning,DANGER));
        var body = row(Sizing.fill(),Sizing.expand(),6);
        int sideWidth = Math.max(100, Math.min(154,width/4));
        body.child(LobbyPages.modes(state,sideWidth,mode -> perform(() -> runtime.selectMode(mode))));
        if (displayTab == Tab.PLAY) body.child(LobbyPages.play(state, Math.max(98,width/4)));
        else body.child(LobbyPages.details(displayTab.name(),state,() -> perform(runtime::refreshRequested),
                page -> perform(() -> runtime.selectLeaderboardPage(page)),
                country -> perform(() -> runtime.changeCountry(country)),
                countryDraft,value -> countryDraft=value));
        shell.child(body);
        shell.child(footer());
        return shell;
    }

    private void prepareSettingsBackdrop() {
        settingsBackdrop = lobbyShell(Tab.PLAY);
        settingsBackdrop.inflate(Size.of(Math.max(1,width),Math.max(1,height)));
        settingsBackdrop.mount(null,0,0);
    }

    private FlowLayout header(Tab displayTab) {
        var header = row(Sizing.fill(),Sizing.fixed(28),3);
        header.surface(Surface.flat(SURFACE));
        header.padding(Insets.horizontal(4));
        header.child(logo(Math.max(42,Math.min(92,width/6))));
        header.child(UIComponents.spacer());
        for (var target : Tab.values()) {
            header.child(button(target.title(),displayTab==target,true,Sizing.content(5),24,() -> navigate(target)));
        }
        header.child(UIComponents.spacer());
        header.child(button("×",false,true,Sizing.fixed(22),22,() -> perform(() -> runtime.nativeNavigation("exit"))));
        return header;
    }

    private FlowLayout footer() {
        var footer = row(Sizing.fill(),Sizing.fixed(32),5);
        footer.surface(Surface.flat(SURFACE));
        footer.padding(Insets.horizontal(6));
        var profile = column(Sizing.expand(),Sizing.content(),2);
        profile.child(title(string(object(state,"profile"),"nickname","LUMINANTS")));
        profile.child(label(verified(state)?"● CONNECTED":"○ OFFLINE",verified(state)?SUCCESS:MUTED));
        footer.child(profile);
        var find = primary("FIND MATCH",verified(state)&&!blocked(),Sizing.fixed(Math.max(86,Math.min(140,width/3))),26,this::startTestWorld);
        find.tooltip(Component.literal("Временно создаёт новый локальный Superflat-мир"));
        footer.child(find);
        var shortcuts = row(Sizing.expand(),Sizing.content(),3);
        shortcuts.horizontalAlignment(HorizontalAlignment.RIGHT);
        shortcuts.child(button("История",false,true,Sizing.content(5),22,() -> navigate(Tab.HISTORY)));
        footer.child(shortcuts);
        return footer;
    }

    private void overlay(FlowLayout root, String title, String subtitle, boolean error) {
        var layer = column(Sizing.fill(),Sizing.fill(),8);
        layer.verticalAlignment(VerticalAlignment.CENTER);
        layer.horizontalAlignment(HorizontalAlignment.CENTER);
        layer.surface(Surface.flat(0x48101014));
        layer.child(logo(Math.max(100,Math.min(220,width/2))));
        layer.child(title(title));
        var description = label(subtitle,error?DANGER:MUTED);
        description.maxWidth(Math.max(100,width-36));
        layer.child(description);
        if (error) {
            var controls = row(Sizing.content(),Sizing.fixed(24),5);
            controls.child(button("Повторить",false,true,Sizing.content(8),24,() -> perform(runtime::retryConnection)));
            controls.child(button("Лаунчер",false,true,Sizing.content(8),24,() -> perform(() -> runtime.nativeNavigation("openLauncher"))));
            controls.child(button("Выйти",false,true,Sizing.content(8),24,() -> perform(() -> runtime.nativeNavigation("exit"))));
            layer.child(controls);
        }
        root.child(layer);
    }

    private void perform(BooleanSupplier command) {
        if (disposed) return;
        boolean ok;
        try {
            ok = command.getAsBoolean();
        } catch (RuntimeException failure) {
            ok = false;
        }
        if (disposed) return;
        localError = ok ? "" : "Команда не выполнена.";
        refreshSnapshot();
        if (navigation.current() != Tab.SETTINGS) rebuildRequested = true;
    }

    private void startTestWorld() {
        if (blocked() || !verified(state)) return;
        if (!runtime.reserveTestWorld()) {
            localError = "Сейчас нельзя создать тестовый мир.";
        } else {
            runtime.acknowledgeTestWorld();
            localError = "";
        }
        refreshSnapshot();
        rebuildRequested = true;
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics,int mouseX,int mouseY,float partialTick) {
        var settings = object(state,"settings");
        boolean activeWindow = Minecraft.getInstance().isWindowActive()
                && !Minecraft.getInstance().getWindow().isIconified();
        boolean reduced = bool(settings,"reducedMotion",false);
        video.setPaused(!activeWindow || bool(state,"testWorldPending",false));
        if (!activeWindow) playerDragging = false;
        float progress = startup == null ? 0 : startup.reveal(System.nanoTime());
        video.extract(graphics,width,height,reduced ? 1f : 1.08f - .08f*progress);
        graphics.fill(0,0,width,height,0x20101014);
        FlowLayout playerArea = playerArea();
        if (playerArea != null) {
            int inset = 6;
            int top = playerArea.y()+30;
            player.extract(graphics,playerArea.x()+inset,top,
                    Math.max(1,playerArea.width()-2*inset),Math.max(1,playerArea.height()-36));
        }
        if (settingsView != null && settingsBackdrop != null) {
            // Draw only; the detached tree is never registered as an input target.
            settingsBackdrop.draw(OwoUIGraphics.of(graphics), -1000, -1000, partialTick, 0);
            graphics.nextStratum();
        }
        super.extractRenderState(graphics,mouseX,mouseY,partialTick);
    }

    private FlowLayout playerArea() {
        if (!startup.shown() || uiAdapter == null || bool(state,"testWorldPending",false)) return null;
        var root = settingsView != null ? settingsBackdrop : uiAdapter.rootComponent;
        return root == null ? null : root.childById(FlowLayout.class,"lobby-player");
    }

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
        if (rebuildRequested) return true;
        var area = playerArea();
        if (navigation.current() == Tab.PLAY && area != null && event.button() == 0
                && area.isInBoundingBox(event.x(),event.y()) && !blocked()) {
            playerDragging = true;
            return true;
        }
        return super.mouseClicked(event,doubled);
    }

    @Override public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (rebuildRequested) return true;
        if (playerDragging && event.button() == 0) {
            player.rotate((float)dx*1.8f);
            return true;
        }
        return super.mouseDragged(event,dx,dy);
    }

    @Override public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == 0 && playerDragging) {
            playerDragging = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (rebuildRequested) return true;
        if (event.isEscape()) {
            if (navigation.current() == Tab.SETTINGS && settingsView != null) {
                if (!SettingsPanel.escape(settingsView) && !runtime.fullscreenConfirmationPending()) navigate(Tab.PLAY);
                return true;
            }
            if (navigation.current() != Tab.PLAY) {
                navigate(Tab.PLAY);
                return true;
            }
        }
        return super.keyPressed(event);
    }

    public int frameRateLimit() { return runtime.lobbyFrameRate(); }
    boolean isDisposed() { return disposed; }
    @Override public void onClose() {}
    @Override public boolean shouldCloseOnEsc() { return false; }
    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() {
        if (disposed) return;
        disposed = true;
        runtime.cancelFullscreenConfirmation();
        video.close();
        player.close();
        settingsBackdrop = null;
        settingsView = null;
        super.removed();
        dispose();
    }
}
