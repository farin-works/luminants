package org.luminants.client;

import org.junit.jupiter.api.Test;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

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
        assertTrue(NativeUiBridge.allowedCommand("settings.confirmFullscreen"));
        assertTrue(NativeUiBridge.allowedCommand("settings.revertFullscreen"));
        assertTrue(NativeUiBridge.allowedCommand("lobby.startTestWorld"));
        assertFalse(NativeUiBridge.allowedCommand("process.execute"));
        assertFalse(NativeUiBridge.allowedCommand("filesystem.read"));
        assertFalse(NativeUiBridge.allowedCommand("queue.join"));
    }

    @Test void testWorldCommandAcceptsNoArguments() {
        JsonObject args = new JsonObject();
        assertTrue(NativeUiBridge.noTestWorldArgs(args));
        args.addProperty("path", "../existing-world");
        assertFalse(NativeUiBridge.noTestWorldArgs(args));
        args.remove("path");
        args.addProperty("name", "existing-world");
        assertFalse(NativeUiBridge.noTestWorldArgs(args));
        assertFalse(NativeUiBridge.noTestWorldArgs(null));
    }

    @Test void statePatchUsesActualSnapshotVersionAndMarksRemovedFields() {
        JsonObject previous = new JsonObject();
        previous.addProperty("version", 8);
        previous.addProperty("phase", "READY");
        previous.addProperty("error", "old");
        JsonObject next = new JsonObject();
        next.addProperty("version", 11);
        next.addProperty("phase", "READY");
        JsonObject event = NativeUiBridge.stateEvent(previous, next);
        assertEquals(11, event.get("version").getAsLong());
        var changes = event.getAsJsonObject("changes");
        assertFalse(changes.has("phase"));
        assertTrue(changes.get("error").isJsonNull());
    }

    @Test void settingsRevisionsRequireExactNonNegativeIntegers() {
        assertEquals(0L, NativeUiBridge.parseSettingsRevision(new JsonPrimitive(0)));
        assertEquals(123L, NativeUiBridge.parseSettingsRevision(new JsonPrimitive(123)));
        assertNull(NativeUiBridge.parseSettingsRevision(new JsonPrimitive(-1)));
        assertNull(NativeUiBridge.parseSettingsRevision(new JsonPrimitive(1.5)));
        assertNull(NativeUiBridge.parseSettingsRevision(new JsonPrimitive("123")));
        assertNull(NativeUiBridge.parseSettingsRevision(new JsonPrimitive(true)));
    }
}
