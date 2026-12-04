package org.luminants.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.dimaskama.mcef.api.MCEFApi;
import net.dimaskama.mcef.api.MCEFBrowser;
import org.luminants.client.mixin.McefClientAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.network.chat.Component;
import org.joml.Matrix3x2f;

import java.io.IOException;
import java.util.concurrent.CompletionException;

/**
 * One MCEF browser inside Minecraft's own render pipeline. Chromium owns only
 * presentation and pointer/keyboard input; backend identity remains in Java.
 */
public final class LuminantsScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger(LuminantsScreen.class);
    private static final int MAX_DOCUMENT_LOAD_ATTEMPTS = 3;
    private static final long DOCUMENT_RETRY_NANOS = 7_000_000_000L;
    private static final long HANDSHAKE_TIMEOUT_NANOS = 30_000_000_000L;
    private final LobbyRuntime runtime;
    private final LobbyPerformance performance = new LobbyPerformance();
    private LocalUiServer localUi;
    private NativeUiBridge nativeUi;
    private MCEFBrowser browser;
    private boolean browserInitializationPending;
    private String initializationError;
    private boolean disposed;
    private int documentLoadAttempts;
    private long nextDocumentLoadNanos;
    private long browserCreatedNanos;
    private boolean ipcReadyReported;

    LuminantsScreen(LobbyRuntime runtime) {
        super(Component.literal("Luminants"));
        this.runtime = runtime;
    }

    @Override
    protected void init() {
        if (disposed) return;
        samplePerformance();
        if (localUi == null) {
            try {
                localUi = new LocalUiServer(runtime);
            } catch (IOException failure) {
                initializationError = "Luminants UI не найден. Соберите fabric_mod/ui перед запуском.";
                return;
            }
        }
        if (browser != null) {
            browser.resize(physicalWidth(), physicalHeight());
            browser.setFocus(true);
            return;
        }
        if (browserInitializationPending) return;
        browserInitializationPending = true;
        // Completion is posted back to the Minecraft render thread.
        MCEFApi.getInstanceFuture().whenComplete((api, error) ->
                Minecraft.getInstance().execute(() -> {
                    browserInitializationPending = false;
                    if (disposed || Minecraft.getInstance().gui.screen() != this || localUi == null) return;
                    if (error != null || api == null) {
                        initializationError = "Не удалось запустить Chromium (MCEF Modern).";
                        return;
                    }
                    MCEFBrowser created = null;
                    try {
                        // MCEF calls createImmediately() before returning a browser.
                        // Install the message router on its shared client BEFORE
                        // creating that browser, so the renderer gets luminantsQuery.
                        nativeUi = new NativeUiBridge(
                                ((McefClientAccessor) api).luminants$getCefClient(), localUi, runtime, performance);
                        created = api.createBrowser("about:blank", false);
                        nativeUi.attachBrowser(created.getCefBrowser());
                        performance.attach(created.getCefBrowser(), System.nanoTime());
                        created.resize(physicalWidth(), physicalHeight());
                        created.setFocus(true);
                        browser = created;
                        browserCreatedNanos = System.nanoTime();
                        // The MCEF wrapper calls createImmediately(), but CEF creates
                        // the native browser asynchronously. N_LoadURL before that
                        // callback is a no-op. Navigate from tick once it has an ID.
                        LOGGER.info("Luminants MCEF browser created; awaiting native document");
                    } catch (RuntimeException | LinkageError failed) {
                        LOGGER.warn("Luminants MCEF browser setup failed: {}", failed.getClass().getSimpleName());
                        performance.detach();
                        if (nativeUi != null) {
                            try { nativeUi.close(); }
                            catch (RuntimeException | LinkageError ignored) { }
                            nativeUi = null;
                        }
                        if (created != null) {
                            try {
                                created.close();
                            } catch (RuntimeException ignored) {
                                // Report the initialization failure even if cleanup fails.
                            }
                        }
                        browser = null;
                        initializationError = "Встроенный браузер недоступен.";
                    }
                })
        );
    }

    @Override
    public void tick() {
        samplePerformance();
        runtime.refreshNativeOptions();
        loadOwnedDocument();
        if (nativeUi != null) nativeUi.tick();
    }

    private void loadOwnedDocument() {
        if (disposed || browser == null || nativeUi == null || localUi == null || initializationError != null) return;
        if (nativeUi.initialSnapshotReceived()) {
            if (!ipcReadyReported) {
                ipcReadyReported = true;
                LOGGER.info("Luminants native UI IPC ready");
            }
            return;
        }
        long now = System.nanoTime();
        if (now - browserCreatedNanos >= HANDSHAKE_TIMEOUT_NANOS) {
            String reason = !localUi.documentServed() ? "HTML_NOT_LOADED"
                    : !localUi.javascriptServed() ? "JS_NOT_LOADED" : nativeUi.handshakeDiagnostic();
            initializationError = switch (reason) {
                case "HTML_NOT_LOADED" -> "Chromium не загрузил страницу Luminants.";
                case "JS_NOT_LOADED" -> "Chromium не загрузил скрипты Luminants.";
                case "NO_QUERY" -> "Chromium не создал канал IPC Luminants.";
                case "UNTRUSTED_CONTEXT" -> "Chromium отклонил проверку документа Luminants.";
                default -> "Chromium не завершил обмен данными с Minecraft.";
            };
            LOGGER.warn("Native UI handshake failed: {}", reason);
            return;
        }
        if (now < nextDocumentLoadNanos || documentLoadAttempts >= MAX_DOCUMENT_LOAD_ATTEMPTS) return;
        // Once Chromium has fetched React's JavaScript or sent a query, allow
        // that page to finish initializing. Repeated loadURL calls would cancel
        // the pending promise and recreate its renderer context every 4 seconds.
        if (documentLoadAttempts > 0 && (localUi.javascriptServed()
                || !"NO_QUERY".equals(nativeUi.handshakeDiagnostic()))) return;
        try {
            var cef = browser.getCefBrowser();
            // A valid native browser ID confirms onAfterCreated has run.
            if (cef.getIdentifier() <= 0) {
                if (now - browserCreatedNanos > 12_000_000_000L) {
                    initializationError = "Chromium не завершил создание браузера.";
                    LOGGER.warn("MCEF browser creation timed out");
                }
                return;
            }
            String url = localUi.url();
            if (Boolean.getBoolean("luminants.debug.perf")) url += "?perf=1";
            documentLoadAttempts++;
            nextDocumentLoadNanos = now + DOCUMENT_RETRY_NANOS;
            cef.loadURL(url);
            LOGGER.info("Requested Luminants UI document in native browser (attempt {})", documentLoadAttempts);
        } catch (RuntimeException | LinkageError failure) {
            initializationError = "Не удалось загрузить страницу Luminants.";
            LOGGER.warn("Native UI document navigation failed");
        }
    }

    /** Read by the client-only frame limiter mixin while this is the active screen. */
    public int frameRateLimit() {
        return runtime.lobbyFrameRate();
    }

    private void samplePerformance() {
        Minecraft minecraft = Minecraft.getInstance();
        performance.setTargetFrameRate(frameRateLimit());
        performance.sample(minecraft.getFps(),
                minecraft.isWindowActive() && !minecraft.getWindow().isIconified(), System.nanoTime());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0xFF101014);
        if (browser != null && nativeUi != null && nativeUi.initialSnapshotReceived() && initializationError == null) {
            GpuTextureView view = browser.getTextureView();
            if (view != null) {
                graphics.guiRenderState.addGuiElement(new BlitRenderState(
                        RenderPipelines.GUI_TEXTURED,
                        TextureSetup.singleTexture(view,
                                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR)),
                        new Matrix3x2f(graphics.pose()),
                        0, 0, width, height,
                        0.0F, 1.0F, 0.0F, 1.0F,
                        0xFFFFFFFF,
                        graphics.scissorStack.peek()
                ));
                graphics.requestCursor(browser.getCursorType());
                return;
            }
        }
        graphics.centeredText(font, "LUMINANTS", width / 2, height / 2 - 24, 0xFFF3F5F8);
        String browserStage = "Подготовка встроенного интерфейса...";
        MCEFApi.Initialization progress = LuminantsClient.mcefInitialization();
        if (progress != null) {
            browserStage = switch (progress.getStage()) {
                case NOT_STARTED -> "Подготовка компонентов браузера...";
                case DOWNLOADING -> "Загрузка нативного Chromium для интерфейса...";
                case EXTRACTING -> "Распаковка компонентов Chromium...";
                case INSTALL -> "Установка компонентов Chromium...";
                case INITIALIZING -> "Инициализация Chromium...";
                case DONE -> "Запуск интерфейса Luminants...";
            };
        }
        graphics.centeredText(font,
                initializationError == null ? browserStage : initializationError,
                width / 2, height / 2 + 6, initializationError == null ? 0xFFB8BEC8 : 0xFFFF516E);
        JsonObject status = runtime.snapshot();
        if (initializationError == null && status.has("error") && status.get("error").isJsonObject()) {
            JsonObject problem = status.getAsJsonObject("error");
            String explanation = LobbyRuntime.jsonString(problem, "message");
            if (!explanation.isBlank()) {
                graphics.centeredText(font, explanation, width / 2, height / 2 + 27, 0xFFFF516E);
            }
        }

    }

    @Override
    public void onClose() {
        // Root lobby cannot be closed with Escape.
    }

    @Override
    public void removed() {
        if (disposed) return;
        disposed = true;
        MCEFBrowser closingBrowser = browser;
        browser = null;
        LocalUiServer closingUi = localUi;
        localUi = null;
        NativeUiBridge closingNative = nativeUi;
        nativeUi = null;
        try {
            performance.detach();
            try {
                if (closingNative != null) closingNative.close();
            } finally {
                if (closingBrowser != null) closingBrowser.close();
            }
        } finally {
            if (closingUi != null) closingUi.close();
        }
    }

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
        if (browser != null) browser.onMouseClicked(physical(event), doubled);
        return true;
    }

    @Override public boolean mouseReleased(MouseButtonEvent event) {
        if (browser != null) browser.onMouseReleased(physical(event));
        return true;
    }

    @Override public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (browser != null) browser.onMouseScrolled((int) (mouseX * xScale()), (int) (mouseY * yScale()), verticalAmount);
        return true;
    }

    @Override public void mouseMoved(double x, double y) {
        if (browser != null) browser.onMouseMoved((int) (x * xScale()), (int) (y * yScale()));
    }

    // Minecraft Screen.width/height and mouse coordinates use GUI-scaled
    // pixels. Chromium CSS and its texture must use *physical framebuffer*
    // pixels, or a 1280x720 game at GUI scale 3 renders a 426x240 browser
    // magnified threefold, with cropped buttons and scrollbars.
    private int physicalWidth() {
        return Math.max(1, Minecraft.getInstance().getWindow().getWidth());
    }

    private int physicalHeight() {
        return Math.max(1, Minecraft.getInstance().getWindow().getHeight());
    }

    private double xScale() {
        return physicalWidth() / (double) Math.max(1, width);
    }

    private double yScale() {
        return physicalHeight() / (double) Math.max(1, height);
    }

    private MouseButtonEvent physical(MouseButtonEvent event) {
        return new MouseButtonEvent(event.x() * xScale(), event.y() * yScale(), event.buttonInfo());
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (browser != null) browser.onKeyPressed(event);
        return true;
    }

    @Override public boolean keyReleased(KeyEvent event) {
        if (browser != null) browser.onKeyReleased(event);
        return true;
    }

    @Override public boolean charTyped(CharacterEvent event) {
        if (browser != null) browser.onCharTyped(event);
        return true;
    }

    @Override public boolean shouldCloseOnEsc() { return false; }
    @Override public boolean isPauseScreen() { return false; }
}
