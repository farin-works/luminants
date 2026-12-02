package org.luminants.client;

import com.google.gson.JsonObject;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefPaintEvent;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Screen-local telemetry. HTTP workers read snapshots without touching Minecraft or CEF. */
final class LobbyPerformance {
    static final int TARGET_FRAME_RATE = 60;
    private static final long SAMPLE_NANOS = 1_000_000_000L;
    private static final System.Logger LOGGER = System.getLogger(LobbyPerformance.class.getName());

    private volatile boolean windowActive = true;
    private volatile int minecraftFps;
    private volatile Double cefPaintFps;
    private volatile BrowserPaint browserPaint;
    private long lastSampleNanos;
    private long lastPaintCount;

    void attach(CefBrowser browser, long nowNanos) {
        detach();
        BrowserPaint paint = new BrowserPaint(browser);
        browserPaint = paint;
        lastPaintCount = 0;
        lastSampleNanos = nowNanos;
        // MCEF Modern 0.3.3's CustomCefBrowserOsr.addOnPaintListener is a
        // no-op. This browser belongs exclusively to this screen; the setter
        // registers our listener without modifying the library's texture path.
        try {
            browser.getRenderHandler().setOnPaintListener(paint.listener);
        } catch (RuntimeException | LinkageError failure) {
            detach();
            LOGGER.log(System.Logger.Level.WARNING, "Could not attach lobby paint listener", failure);
        }
    }

    void detach() {
        BrowserPaint paint = browserPaint;
        browserPaint = null;
        cefPaintFps = null;
        if (paint != null) {
            paint.closed = true;
            try {
                paint.browser.getRenderHandler().removeOnPaintListener(paint.listener);
            } catch (RuntimeException | LinkageError failure) {
                LOGGER.log(System.Logger.Level.WARNING, "Could not detach lobby paint listener", failure);
            }
        }
    }

    // Called only on Minecraft's client thread. A tick also updates focus
    // during periods when Minecraft has reduced its render frequency.
    void sample(int minecraftFps, boolean windowActive, long nowNanos) {
        this.windowActive = windowActive;
        this.minecraftFps = minecraftFps;
        BrowserPaint paint = browserPaint;
        if (paint == null) return;
        long elapsed = nowNanos - lastSampleNanos;
        if (elapsed < SAMPLE_NANOS) return;
        long count = paint.count.get();
        cefPaintFps = (count - lastPaintCount) * (1_000_000_000.0 / elapsed);
        lastPaintCount = count;
        lastSampleNanos = nowNanos;
    }

    boolean windowActive() { return windowActive; }

    JsonObject snapshot() {
        JsonObject json = new JsonObject();
        json.addProperty("minecraftFps", minecraftFps);
        json.addProperty("cefPaintFps", cefPaintFps);
        BrowserPaint paint = browserPaint;
        json.addProperty("browserFrameLimit", paint == null ? null : paint.confirmedFrameRate);
        json.addProperty("windowActive", windowActive);
        return json;
    }

    private static final class BrowserPaint {
        private final CefBrowser browser;
        private final AtomicLong count = new AtomicLong();
        private final AtomicBoolean frameRateRequested = new AtomicBoolean();
        private final Consumer<CefPaintEvent> listener = this::onPaint;
        private volatile boolean closed;
        private volatile Integer confirmedFrameRate;

        private BrowserPaint(CefBrowser browser) { this.browser = browser; }

        private void onPaint(CefPaintEvent event) {
            if (closed || event.getPopup() || event.getDirtyRects().length == 0) return;
            count.incrementAndGet();
            if (!frameRateRequested.compareAndSet(false, true)) return;
            // OnPaint proves that native creation has completed. This callback
            // is on CEF's UI thread; no JNI calls or future waits on Minecraft's
            // render thread, and no shared CefClient lifecycle handler to replace.
            try {
                browser.setWindowlessFrameRate(TARGET_FRAME_RATE);
                browser.getWindowlessFrameRate().whenComplete((rate, failure) -> {
                    if (!closed && failure == null && rate != null && rate > 0) {
                        confirmedFrameRate = rate;
                        LOGGER.log(System.Logger.Level.INFO, "Lobby Chromium windowless frame limit: " + rate);
                    }
                });
            } catch (RuntimeException | LinkageError failure) {
                LOGGER.log(System.Logger.Level.WARNING, "Could not set lobby Chromium frame rate", failure);
            }
        }
    }
}
