package org.luminants.client;

import org.cef.browser.CefBrowser;
import org.cef.browser.CefPaintEvent;
import org.cef.handler.CefRenderHandler;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class LobbyPerformanceTest {
    @Test void requestsRateOnlyAfterMainViewPaintAndMeasuresActualPaintFrequency() {
        FakeBrowser fake = new FakeBrowser();
        LobbyPerformance performance = new LobbyPerformance();
        performance.attach(fake.browser, 0L);
        assertEquals(0, fake.requestedRate.get());
        assertTrue(performance.snapshot().get("browserFrameLimit").isJsonNull());

        fake.paint(true, true);
        fake.paint(false, false);
        assertEquals(0, fake.rateRequests.get());

        // The pending native readback must not block the paint callback.
        fake.paint(false, true);
        fake.paint(false, true);
        assertEquals(60, fake.requestedRate.get());
        assertEquals(1, fake.rateRequests.get());
        assertTrue(performance.snapshot().get("browserFrameLimit").isJsonNull());

        fake.rateReadback.complete(60);
        performance.sample(60, false, 1_000_000_000L);
        var sample = performance.snapshot();
        assertEquals(60, sample.get("minecraftFps").getAsInt());
        assertEquals(2.0, sample.get("cefPaintFps").getAsDouble());
        assertEquals(60, sample.get("browserFrameLimit").getAsInt());
        assertFalse(sample.get("windowActive").getAsBoolean());
        assertFalse(performance.windowActive());

        fake.paint(false, true);
        performance.sample(59, true, 1_500_000_000L);
        assertEquals(2.0, performance.snapshot().get("cefPaintFps").getAsDouble());
        performance.sample(59, true, 3_000_000_000L);
        assertEquals(0.5, performance.snapshot().get("cefPaintFps").getAsDouble());
        assertTrue(performance.windowActive());
    }

    @Test void detachedBrowserCannotPublishLateNativeReadback() {
        FakeBrowser first = new FakeBrowser();
        FakeBrowser second = new FakeBrowser();
        LobbyPerformance performance = new LobbyPerformance();
        performance.attach(first.browser, 0L);
        var staleListener = first.listener.get();
        first.paint(false, true);
        performance.attach(second.browser, 0L);
        assertNull(first.listener.get());

        first.rateReadback.complete(30);
        staleListener.accept(first.event(false, true));
        assertTrue(performance.snapshot().get("browserFrameLimit").isJsonNull());
        assertEquals(1, first.rateRequests.get());
        assertEquals(0, second.rateRequests.get());

        performance.detach();
        assertNull(second.listener.get());
        assertTrue(performance.snapshot().get("cefPaintFps").isJsonNull());
    }

    @Test void changingLobbyRateUpdatesCefWithoutOverwritingGameFps() {
        FakeBrowser fake = new FakeBrowser();
        LobbyPerformance performance = new LobbyPerformance();
        performance.attach(fake.browser, 0L);
        fake.paint(false, true);
        assertEquals(60, fake.requestedRate.get());

        performance.setTargetFrameRate(90);
        assertTrue(performance.snapshot().get("browserFrameLimit").isJsonNull());
        fake.paint(false, true);
        assertEquals(90, fake.requestedRate.get());
        assertEquals(2, fake.rateRequests.get());
        assertEquals(90, performance.snapshot().get("browserTargetFrameLimit").getAsInt());

        // A user-configured 144 gameplay FPS is telemetry, not a setting the
        // CEF limiter is permitted to alter.
        performance.sample(144, true, 1_000_000_000L);
        assertEquals(144, performance.snapshot().get("minecraftFps").getAsInt());
        performance.setTargetFrameRate(999);
        fake.paint(false, true);
        assertEquals(60, fake.requestedRate.get());
    }

    private static final class FakeBrowser {
        private final AtomicReference<Consumer<CefPaintEvent>> listener = new AtomicReference<>();
        private final AtomicInteger requestedRate = new AtomicInteger();
        private final AtomicInteger rateRequests = new AtomicInteger();
        private final CompletableFuture<Integer> rateReadback = new CompletableFuture<>();
        private final CefRenderHandler handler = proxy(CefRenderHandler.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "setOnPaintListener" -> {
                    @SuppressWarnings("unchecked") var callback = (Consumer<CefPaintEvent>) args[0];
                    listener.set(callback);
                }
                case "removeOnPaintListener" -> assertSame(listener.getAndSet(null), args[0]);
                default -> throw new AssertionError(method.getName());
            }
            return null;
        });
        private final CefBrowser browser = proxy(CefBrowser.class, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "getRenderHandler" -> handler;
                case "setWindowlessFrameRate" -> {
                    requestedRate.set((Integer) args[0]);
                    rateRequests.incrementAndGet();
                    yield null;
                }
                case "getWindowlessFrameRate" -> rateReadback;
                default -> throw new AssertionError(method.getName());
            };
        });

        private CefPaintEvent event(boolean popup, boolean dirty) {
            return new CefPaintEvent(browser, popup,
                    dirty ? new Rectangle[]{new Rectangle(0, 0, 1, 1)} : new Rectangle[0],
                    ByteBuffer.allocate(4), 1, 1);
        }

        private void paint(boolean popup, boolean dirty) { listener.get().accept(event(popup, dirty)); }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
