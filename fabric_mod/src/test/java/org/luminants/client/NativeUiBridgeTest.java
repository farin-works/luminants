package org.luminants.client;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class NativeUiBridgeTest {
    private static final URI TRUSTED = URI.create("http://127.0.0.1:41417/");

    @Test void onlyTheExactMainDocumentOriginAndPathAreAllowed() {
        assertTrue(NativeUiBridge.trustedDocument("http://127.0.0.1:41417/", TRUSTED));
        assertTrue(NativeUiBridge.trustedDocument("http://127.0.0.1:41417/?perf=1", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("http://localhost:41417/", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("http://127.0.0.1:41418/", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("http://127.0.0.1:41417/other", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("http://127.0.0.1:41417/?other=1", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("http://evil.test/redirect", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument("about:blank", TRUSTED));
        assertFalse(NativeUiBridge.trustedDocument(null, TRUSTED));
    }

    @Test void onlyExplicitCommandsCanReachNativeDispatcher() {
        assertTrue(NativeUiBridge.allowedCommand("settings.apply"));
        assertTrue(NativeUiBridge.allowedCommand("state.get"));
        assertTrue(NativeUiBridge.allowedCommand("game.exit"));
        assertFalse(NativeUiBridge.allowedCommand("process.execute"));
        assertFalse(NativeUiBridge.allowedCommand("filesystem.read"));
        assertFalse(NativeUiBridge.allowedCommand("queue.join"));
    }
}
