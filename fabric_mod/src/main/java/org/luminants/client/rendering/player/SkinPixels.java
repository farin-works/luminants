package org.luminants.client.rendering.player;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;

/** Normalize the legacy skin atlas to the modern layout used by the vanilla PlayerModel. */
final class SkinPixels {
    private SkinPixels() {}

    static NativeImage decode(byte[] png) throws IOException {
        ElySkinLoader.validateSkinHeader(png);
        NativeImage image = NativeImage.read(png);
        try {
            if (image.getWidth() != 64 || (image.getHeight() != 32 && image.getHeight() != 64)) {
                throw new IOException("Unexpected decoded skin dimensions");
            }
            if (image.getHeight() == 32) {
                NativeImage modern = new NativeImage(64, 64, true);
                try {
                    modern.copyFrom(image);
                    modern.fillRect(0, 32, 64, 32, 0);
                    // Mirror the six old right-leg and right-arm faces onto the
                    // independent left-limb slots of the 64x64 skin atlas.
                    int[][] copies = {
                            {4, 16, 16, 32, 4, 4}, {8, 16, 16, 32, 4, 4},
                            {0, 20, 24, 32, 4, 12}, {4, 20, 16, 32, 4, 12},
                            {8, 20, 8, 32, 4, 12}, {12, 20, 16, 32, 4, 12},
                            {44, 16, -8, 32, 4, 4}, {48, 16, -8, 32, 4, 4},
                            {40, 20, 0, 32, 4, 12}, {44, 20, -8, 32, 4, 12},
                            {48, 20, -16, 32, 4, 12}, {52, 20, -8, 32, 4, 12}
                    };
                    for (int[] face : copies) {
                        modern.copyRect(face[0], face[1], face[2], face[3],
                                face[4], face[5], true, false);
                    }
                    clearUnusedLegacyOverlay(modern);
                } catch (RuntimeException | Error failure) {
                    modern.close();
                    throw failure;
                }
                image.close();
                image = modern;
            }
            // Match vanilla base-layer opacity while retaining transparent overlay pixels.
            makeOpaque(image, 0, 0, 32, 16);
            makeOpaque(image, 0, 16, 64, 32);
            makeOpaque(image, 16, 48, 48, 64);
            return image;
        } catch (IOException | RuntimeException | Error failure) {
            image.close();
            throw failure;
        }
    }

    private static void clearUnusedLegacyOverlay(NativeImage image) {
        // Older skins commonly contain an entirely opaque unused hat area.
        // Only remove its alpha if no transparent pixel signals an actual overlay.
        for (int y = 0; y < 32; y++) {
            for (int x = 32; x < 64; x++) {
                if ((image.getPixel(x, y) >>> 24) < 128) return;
            }
        }
        for (int y = 0; y < 32; y++) {
            for (int x = 32; x < 64; x++) {
                image.setPixel(x, y, image.getPixel(x, y) & 0x00FFFFFF);
            }
        }
    }

    private static void makeOpaque(NativeImage image, int x0, int y0, int x1, int y1) {
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                image.setPixel(x, y, image.getPixel(x, y) | 0xFF000000);
            }
        }
    }
}
