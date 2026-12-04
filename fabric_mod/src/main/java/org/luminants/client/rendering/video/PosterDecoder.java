package org.luminants.client.rendering.video;

import com.mojang.blaze3d.platform.NativeImage;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import javax.imageio.ImageIO;

/** Minecraft's NativeImage.read only accepts PNG headers; the source poster is JPEG. */
final class PosterDecoder {
    private PosterDecoder() {}

    static NativeImage read(InputStream input) throws IOException {
        BufferedImage image = ImageIO.read(input);
        if (image == null) throw new IOException("Unsupported lobby poster format");
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096) {
            throw new IOException("Unexpected lobby poster dimensions");
        }
        NativeImage pixels = new NativeImage(width, height, false);
        try {
            // getRGB returns ARGB. Write explicit RGBA bytes, independent of
            // the native machine's integer byte order.
            ByteBuffer rgba = pixels.getPixelBytes().order(ByteOrder.BIG_ENDIAN);
            int[] row = new int[width];
            for (int y = 0; y < height; y++) {
                image.getRGB(0, y, width, 1, row, 0, width);
                for (int argb : row) rgba.putInt((argb << 8) | (argb >>> 24));
            }
            return pixels;
        } catch (RuntimeException | Error failure) {
            pixels.close();
            throw failure;
        }
    }
}
