package org.luminants.client.rendering.video;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.FrameGrabber;

import static org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_RGBA;

/** Worker-owned native decoder; the frame returned by JavaCV is valid until the next grab. */
final class WebmDecoder implements AutoCloseable {
    static final int WIDTH = 1920;
    static final int HEIGHT = 1080;
    static final int FRAME_BYTES = WIDTH * HEIGHT * 4;
    static final long FRAME_INTERVAL_MICROS = 1_000_000 / 30;

    private final FFmpegFrameGrabber grabber;
    private long timestamp;

    WebmDecoder(InputStream input) throws IOException {
        // No seek cache: each loop opens a fresh classpath stream instead.
        grabber = new FFmpegFrameGrabber(input, 0);
        try {
            grabber.setFormat("webm");
            grabber.setImageMode(FrameGrabber.ImageMode.COLOR);
            grabber.setPixelFormat(AV_PIX_FMT_RGBA);
            grabber.setVideoOption("threads", Integer.toString(Math.max(1,
                    Math.min(4, Runtime.getRuntime().availableProcessors() - 2))));
            grabber.start();
            if (grabber.getImageWidth() != WIDTH || grabber.getImageHeight() != HEIGHT) {
                throw new IOException("Unexpected lobby video dimensions");
            }
        } catch (IOException | RuntimeException | LinkageError error) {
            try {
                grabber.close();
            } catch (Exception | LinkageError cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    boolean readInto(byte[] rgba) throws IOException {
        if (rgba.length != FRAME_BYTES) throw new IllegalArgumentException("Invalid frame buffer");
        Frame frame = grabber.grabImage();
        if (frame == null) return false;
        if (frame.imageWidth != WIDTH || frame.imageHeight != HEIGHT
                || frame.imageChannels != 4 || frame.imageDepth != Frame.DEPTH_UBYTE
                || frame.image == null || frame.image.length != 1
                || !(frame.image[0] instanceof ByteBuffer pixels)) {
            throw new IOException("Unexpected decoded lobby video format");
        }
        copyRows(pixels, frame.imageStride, WIDTH * 4, HEIGHT, rgba);
        timestamp = frame.timestamp;
        return true;
    }

    long timestampMicros() {
        return timestamp;
    }

    static void copyRows(ByteBuffer input, int stride, int rowBytes, int height, byte[] output)
            throws IOException {
        if (stride < rowBytes || rowBytes <= 0 || height <= 0
                || (long) rowBytes * height != output.length
                || (long) stride * (height - 1) + rowBytes > input.limit()) {
            throw new IOException("Invalid decoded frame stride");
        }
        if (stride == rowBytes) {
            input.get(0, output, 0, output.length);
        } else {
            for (int y = 0; y < height; y++) {
                input.get(y * stride, output, y * rowBytes, rowBytes);
            }
        }
    }

    @Override
    public void close() throws IOException {
        grabber.close();
    }
}
