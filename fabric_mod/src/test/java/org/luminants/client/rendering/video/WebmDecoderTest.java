package org.luminants.client.rendering.video;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.junit.jupiter.api.Assertions.*;

class WebmDecoderTest {
    @Test
    void originalJpegPosterDecodesToOpaqueRgba() throws Exception {
        try (InputStream stream = WebmDecoderTest.class.getResourceAsStream(
                "/assets/luminants/video/lobby_bg_poster.jpg")) {
            assertNotNull(stream);
            try (var poster = PosterDecoder.read(stream)) {
                assertEquals(1920, poster.getWidth());
                assertEquals(1080, poster.getHeight());
                assertEquals(255, poster.getPixel(0, 0) >>> 24);
            }
        }
    }

    @Test
    void copiesOnlyPixelsFromPaddedRows() throws IOException {
        ByteBuffer padded = ByteBuffer.wrap(new byte[]{1, 2, 3, 4, 90, 91, 5, 6, 7, 8, 92, 93});
        byte[] output = new byte[8];
        WebmDecoder.copyRows(padded, 6, 4, 2, output);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, output);
        assertThrows(IOException.class, () -> WebmDecoder.copyRows(padded, 10, 4, 2, output));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.WINDOWS})
    void decodesOriginal1080pWebmWithThirtyFpsPresentationTimestamps() throws Exception {
        String arch = System.getProperty("os.arch");
        org.junit.jupiter.api.Assumptions.assumeTrue("amd64".equals(arch) || "x86_64".equals(arch));
        try (InputStream stream = WebmDecoderTest.class.getResourceAsStream(
                "/assets/luminants/video/lobby_bg.webm")) {
            assertNotNull(stream, "Original WebM must be packaged as a resource");
            try (WebmDecoder decoder = new WebmDecoder(stream)) {
                byte[] rgba = new byte[WebmDecoder.FRAME_BYTES];
                assertTrue(decoder.readInto(rgba));
                long first = decoder.timestampMicros();
                long previous = first;
                assertEquals(255, Byte.toUnsignedInt(rgba[3]));
                for (int i = 1; i <= 30; i++) {
                    assertTrue(decoder.readInto(rgba), "Expected frame " + i);
                    long timestamp = decoder.timestampMicros();
                    assertTrue(timestamp > previous, "Source timestamps must increase");
                    assertEquals(255, Byte.toUnsignedInt(rgba[rgba.length - 1]));
                    previous = timestamp;
                }
                assertEquals(1_000_000.0, previous - first, 40_000.0);
            }
        }
    }
}
