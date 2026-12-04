package org.luminants.client.rendering.video;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.luminants.client.rendering.effects.CoverCrop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Screen-owned lobby video. All decoding happens on one bounded worker; all
 * texture creation, uploads, extraction and release happen on the client thread.
 * The poster remains available if the native library or video cannot be decoded.
 */
public final class VideoBackground implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(VideoBackground.class);
    private static final int BUFFER_COUNT = 3;
    private static final String VIDEO = "lobby_bg.webm";
    private static final String POSTER = "lobby_bg_poster.jpg";
    private final AtomicReference<NativeImage> pendingPoster = new AtomicReference<>();
    private volatile boolean closed;
    private boolean enabled = true;
    private boolean paused;
    private Thread posterWorker;
    private Thread retiringDecoder;
    private VideoSession session;
    private DynamicTexture posterTexture;
    private DynamicTexture videoTexture;
    private boolean videoUploaded;

    public VideoBackground() {}

    /** Freeze the presentation clock and leave at most three decoded frames queued. */
    public void setPaused(boolean paused) {
        this.paused = paused;
        if (session != null) session.clock.setPaused(paused, System.nanoTime());
    }

    /** Disabling video releases its GPU texture and stops decoding; keep the original poster. */
    public void setEnabled(boolean enabled) {
        if (closed || this.enabled == enabled) return;
        this.enabled = enabled;
        if (!enabled) stopSession();
    }

    public void extract(GuiGraphicsExtractor graphics, int width, int height) {
        extract(graphics, width, height, 1.0f);
    }

    /** Extract a centered, aspect-preserving full-screen video, optionally zoomed. */
    public void extract(GuiGraphicsExtractor graphics, int width, int height, float zoom) {
        if (closed || width <= 0 || height <= 0) return;
        if (posterWorker == null) {
            posterWorker = Thread.ofPlatform().daemon(true).name("luminants-poster")
                    .start(this::loadPoster);
        }
        if (enabled && session == null
                && (retiringDecoder == null || !retiringDecoder.isAlive())) {
            retiringDecoder = null;
            session = new VideoSession(paused);
        }

        NativeImage poster = pendingPoster.getAndSet(null);
        if (poster != null) {
            try {
                posterTexture = new DynamicTexture(() -> "Luminants lobby poster", poster);
            } catch (RuntimeException | LinkageError error) {
                poster.close();
                LOGGER.warn("Could not upload the lobby poster", error);
            }
        }

        if (session != null && session.failed) releaseVideoTexture();
        if (enabled && session != null && !session.failed && session.frames.hasReady()) {
            long now = System.nanoTime();
            session.clock.start(now);
            long elapsed = session.clock.elapsedMicros(now);
            FrameQueue.DecodedFrame newest = session.frames.newestDue(elapsed);
            if (newest != null) {
                try {
                    if (videoTexture == null) {
                        videoTexture = new DynamicTexture("Luminants lobby video",
                                WebmDecoder.WIDTH, WebmDecoder.HEIGHT, false);
                    }
                    // One bounded bulk copy and one GPU upload, only for the latest due PTS.
                    videoTexture.getPixels().getPixelBytes().clear().put(newest.rgba());
                    videoTexture.upload();
                    videoUploaded = true;
                } catch (RuntimeException | LinkageError error) {
                    session.failed = true;
                    session.stop();
                    releaseVideoTexture();
                    LOGGER.warn("Lobby video upload failed; using poster", error);
                } finally {
                    if (!session.failed) session.frames.release(newest.rgba());
                }
            }
        }

        DynamicTexture texture = enabled && session != null && !session.failed && videoUploaded
                ? videoTexture : posterTexture;
        if (texture == null) {
            graphics.fill(0, 0, width, height, 0xFF101014);
            return;
        }
        NativeImage pixels = texture.getPixels();
        CoverCrop crop = CoverCrop.of(pixels.getWidth(), pixels.getHeight(), width, height, zoom);
        graphics.blit(texture.getTextureView(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR),
                0, 0, width, height, crop.u0(), crop.u1(), crop.v0(), crop.v1());
    }

    private void loadPoster() {
        try (InputStream input = resource(POSTER)) {
            NativeImage poster = PosterDecoder.read(input);
            pendingPoster.set(poster);
            // Handle close racing publication of the worker-owned poster.
            if (closed) {
                NativeImage abandoned = pendingPoster.getAndSet(null);
                if (abandoned != null) abandoned.close();
            }
        } catch (IOException | RuntimeException | LinkageError error) {
            if (!closed) LOGGER.warn("Could not decode the lobby poster", error);
        }

    }

    private static final class VideoSession {
        private final FrameQueue frames = new FrameQueue(BUFFER_COUNT);
        private final PlaybackClock clock = new PlaybackClock();
        private final Thread worker;
        private volatile boolean stopped;
        private volatile boolean failed;

        private VideoSession(boolean paused) {
            clock.setPaused(paused, System.nanoTime());
            worker = Thread.ofPlatform().daemon(true).name("luminants-video").unstarted(this::decode);
            worker.start();
        }

        private void stop() {
            stopped = true;
            worker.interrupt();
            frames.clear();
        }

        private boolean running() {
            return !stopped && !failed && !Thread.currentThread().isInterrupted();
        }

        private void decode() {
            try {
                frames.initialize(WebmDecoder.FRAME_BYTES);
                PresentationTimeline timeline = new PresentationTimeline(WebmDecoder.FRAME_INTERVAL_MICROS);
                while (running()) {
                    timeline.nextLoop();
                    boolean sawFrame = false;
                    try (InputStream input = resource(VIDEO); WebmDecoder decoder = new WebmDecoder(input)) {
                        while (running()) {
                            byte[] rgba = frames.acquire();
                            boolean published = false;
                            try {
                                if (!running() || !decoder.readInto(rgba)) break;
                                sawFrame = true;
                                if (!running()) break;
                                frames.publish(timeline.timestamp(decoder.timestampMicros()), rgba);
                                published = true;
                            } finally {
                                if (!published) frames.release(rgba);
                            }
                        }
                    }
                    if (!sawFrame && running()) throw new IOException("Lobby video contains no images");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException | LinkageError error) {
                if (!stopped && !failed) {
                    failed = true;
                    LOGGER.warn("Native lobby video unavailable; using poster", error);
                }
            } finally {
                frames.clear();
            }
        }
    }

    private static InputStream resource(String name) throws IOException {
        for (String directory : new String[]{"video", "media", "web/media"}) {
            InputStream stream = VideoBackground.class.getResourceAsStream(
                    "/assets/luminants/" + directory + "/" + name);
            if (stream != null) return stream;
        }
        throw new IOException("Missing packaged lobby asset: " + name);
    }

    private void releaseVideoTexture() {
        videoUploaded = false;
        if (videoTexture != null) {
            videoTexture.close();
            videoTexture = null;
        }
    }

    private void stopSession() {
        if (session != null) {
            session.stop();
            retiringDecoder = session.worker;
            session = null;
        }
        releaseVideoTexture();
    }

    /** Idempotent. Do not join the decoder or call native decoder shutdown on the render thread. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        stopSession();
        if (posterWorker != null) posterWorker.interrupt();
        NativeImage poster = pendingPoster.getAndSet(null);
        if (poster != null) poster.close();
        if (posterTexture != null) {
            posterTexture.close();
            posterTexture = null;
        }
    }
}
