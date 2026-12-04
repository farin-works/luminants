package org.luminants.client;

import com.google.gson.JsonObject;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefPaintEvent;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Screen-local telemetry. HTTP workers read snapshots without touching Minecraft or CEF. */
final class LobbyPerformance {
    static final int TARGET_FRAME_RATE = 60;
    private static final long SAMPLE_NANOS = 1_000_000_000L;
    private static final System.Logger LOGGER = System.getLogger(LobbyPerformance.class.getName());

    private volatile boolean windowActive = true;
    private volatile int minecraftFps;
    private volatile Double cefPaintFps;
    private volatile BrowserPaint browserPaint;
    private record RateTarget(int rate) { }
    private record ConfirmedRate(RateTarget target, int rate) { }
    private record Retry(RateTarget target, long afterNanos) { }
    private volatile RateTarget targetFrameRate = new RateTarget(TARGET_FRAME_RATE);
    private long lastSampleNanos;
    private long lastPaintCount;

    void attach(CefBrowser browser, long nowNanos) {
        detach();
        BrowserPaint paint = new BrowserPaint(browser, () -> targetFrameRate);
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

    /** Minecraft's client thread updates the target; the CEF paint thread applies it. */
    void setTargetFrameRate(int frameRate) {
        int validated = switch (frameRate) {
            case 30, 45, 60, 90, 120 -> frameRate;
            default -> TARGET_FRAME_RATE;
        };
        if (targetFrameRate.rate() == validated) return;
        // Each change has a distinct identity, even 60 -> 90 -> 60. A
        // delayed native readback must not confirm a superseded request.
        targetFrameRate = new RateTarget(validated);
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
        RateTarget target = targetFrameRate;
        ConfirmedRate confirmed = paint == null ? null : paint.confirmedFrameRate;
        json.addProperty("browserTargetFrameLimit", target.rate());
        json.addProperty("browserFrameLimit", confirmed != null && confirmed.target() == target ? confirmed.rate() : null);
        json.addProperty("windowActive", windowActive);
        return json;
    }

    private static final class BrowserPaint {
        private final CefBrowser browser;
        private final Supplier<RateTarget> targetFrameRate;
        private final AtomicLong count = new AtomicLong();
        private final AtomicReference<RateTarget> requestedFrameRate = new AtomicReference<>();
        private final Consumer<CefPaintEvent> listener = this::onPaint;
        private volatile boolean closed;
        private volatile ConfirmedRate confirmedFrameRate;
        private volatile Retry retry;

        private BrowserPaint(CefBrowser browser, Supplier<RateTarget> targetFrameRate) {
            this.browser = browser;
            this.targetFrameRate = targetFrameRate;
        }

        private void onPaint(CefPaintEvent event) {
            if (closed || event.getPopup() || event.getDirtyRects().length == 0) return;
            count.incrementAndGet();
            RateTarget target = targetFrameRate.get();
            RateTarget previous = requestedFrameRate.get();
            if (previous == target) return;
            Retry scheduled = retry;
            if (scheduled != null && scheduled.target() == target && System.nanoTime() - scheduled.afterNanos() < 0) return;
            if (!requestedFrameRate.compareAndSet(previous, target)) return;
            // OnPaint proves that native creation has completed. This callback
            // is on CEF's UI thread; no JNI calls or future waits on Minecraft's
            // render thread, and no shared CefClient lifecycle handler to replace.
            try {
                browser.setWindowlessFrameRate(target.rate());
                browser.getWindowlessFrameRate().whenComplete((rate, failure) -> {
                    if (closed || requestedFrameRate.get() != target || targetFrameRate.get() != target) return;
                    if (failure != null || rate == null || rate <= 0) {
                        failed(target, "Could not confirm lobby Chromium frame rate", failure);
                    } else {
                        confirmedFrameRate = new ConfirmedRate(target, rate);
                        LOGGER.log(System.Logger.Level.INFO, "Lobby Chromium windowless frame limit: " + rate);
                    }
                });
            } catch (RuntimeException | LinkageError failure) {
                failed(target, "Could not set lobby Chromium frame rate", failure);
            }
        }

        private void failed(RateTarget target, String message, Throwable failure) {
            // Native backends can fail permanently. Do not retry/log on every
            // paint; a new target may still be requested immediately.
            retry = new Retry(target, System.nanoTime() + SAMPLE_NANOS);
            if (requestedFrameRate.compareAndSet(target, null)) LOGGER.log(System.Logger.Level.WARNING, message, failure);
        }
    }
}
