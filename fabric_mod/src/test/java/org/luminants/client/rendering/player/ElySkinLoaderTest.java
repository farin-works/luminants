package org.luminants.client.rendering.player;

import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ElySkinLoaderTest {
    private static final String STORAGE = "/storage/skins/0123456789abcdef0123456789abcdef.png";

    @Test
    void acceptsOnlyPublicNicknameSyntax() {
        assertTrue(ElySkinLoader.validNickname("Player_123"));
        assertFalse(ElySkinLoader.validNickname(null));
        assertFalse(ElySkinLoader.validNickname("../test"));
        assertFalse(ElySkinLoader.validNickname("abcdefghijklmnopq"));
        assertFalse(ElySkinLoader.validNickname("аrka"));
    }

    @Test
    void upgradesOnlyExactElyStorageRedirect() throws IOException {
        assertEquals("https://ely.by" + STORAGE,
                ElySkinLoader.secureStorageRedirect("http://ely.by" + STORAGE).toString());
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("https://elsewhere.example" + STORAGE));
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("https://ely.by:443" + STORAGE));
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("https://ely.by" + STORAGE + "?secret=1"));
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("https://user@ely.by" + STORAGE));
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("https://ely.by/storage/skins/../other.png"));
        assertThrows(IOException.class, () -> ElySkinLoader.secureStorageRedirect("file://" + STORAGE));
    }

    @Test
    void rejectsOversizedOrWrongDimensionHeadersBeforeNativeDecode() throws IOException {
        assertEquals(64, ElySkinLoader.validateSkinHeader(header(64, 64)));
        assertEquals(32, ElySkinLoader.validateSkinHeader(header(64, 32)));
        assertThrows(IOException.class, () -> ElySkinLoader.validateSkinHeader(header(128, 64)));
        assertThrows(IOException.class, () -> ElySkinLoader.validateSkinHeader(header(64, 100_000)));
        assertThrows(IOException.class, () -> ElySkinLoader.validateSkinHeader(new byte[512 * 1024 + 1]));
        assertThrows(IOException.class, () -> ElySkinLoader.validateSkinHeader(new byte[20]));
    }

    private static byte[] header(int width, int height) {
        return ByteBuffer.allocate(33).putLong(0x89504E470D0A1A0AL)
                .putInt(13).putInt(0x49484452).putInt(width).putInt(height).array();
    }
}
