package org.luminants.client.rendering.player;

import com.mojang.blaze3d.platform.NativeImage;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SkinPixelsTest {
    @Test
    void modernSkinPreservesSecondLayerAndForcesOpaqueBase() throws IOException {
        BufferedImage source = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        source.setRGB(8, 8, 0x00112233);
        source.setRGB(40, 8, 0x80445566);
        try (NativeImage skin = SkinPixels.decode(png(source))) {
            assertEquals(64, skin.getHeight());
            assertEquals(0xFF112233, skin.getPixel(8, 8));
            assertEquals(0x80445566, skin.getPixel(40, 8));
        }
    }

    @Test
    void legacySkinMirrorsLimbsAndRemovesUnusedOpaqueHat() throws IOException {
        BufferedImage source = new BufferedImage(64, 32, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 32; y++) {
            for (int x = 32; x < 64; x++) source.setRGB(x, y, 0xFFAA3311);
        }
        try (NativeImage skin = SkinPixels.decode(png(source))) {
            assertEquals(64, skin.getWidth());
            assertEquals(64, skin.getHeight());
            assertEquals(0xFFAA3311, skin.getPixel(44, 20));
            assertEquals(0xFFAA3311, skin.getPixel(36, 52));
            assertEquals(0, skin.getPixel(40, 8) >>> 24);
        }
    }

    private static byte[] png(BufferedImage source) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(source, "png", bytes));
        return bytes.toByteArray();
    }
}
