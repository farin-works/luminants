package org.luminants.client.rendering.player;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.core.ClientAsset;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Native menu avatar. Vanilla's GUI entity dispatcher chooses its wide or slim
 * PlayerModel from the render state, without a Player entity or a ClientLevel.
 * Public Ely.by PNG downloads are permitted only for a verified nickname set
 * by the screen. All texture and GUI operations remain on the client thread.
 */
public final class PlayerPreview implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlayerPreview.class);
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private final Identifier textureId = Identifier.fromNamespaceAndPath(
            "luminants", "dynamic/lobby_skin_" + NEXT_ID.incrementAndGet());
    private final ThreadPoolExecutor loader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            runnable -> Thread.ofPlatform().daemon(true).name("luminants-skin").unstarted(runnable),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private final long createdAt = System.nanoTime();
    private Future<?> pendingLoad;
    private String nickname;
    private long generation;
    private boolean closed;
    private ElySkinLoader.Skin pendingSkin;
    private PlayerSkin customSkin;
    private boolean textureRegistered;
    private boolean animated = true;
    private float dragYaw = -12.0f;

    public PlayerPreview() {}

    /**
     * Accept only the currently verified account nickname, or null to clear it.
     * Calling with the same value each frame does not issue additional requests.
     */
    public synchronized void setNickname(String verifiedNickname) {
        if (closed) return;
        String next = ElySkinLoader.validNickname(verifiedNickname) ? verifiedNickname : null;
        if (Objects.equals(nickname, next)) return;
        nickname = next;
        long expected = ++generation;
        if (pendingLoad != null) pendingLoad.cancel(true);
        loader.purge();
        pendingSkin = null;
        releaseSkin();
        if (next != null) {
            pendingLoad = loader.submit(() -> {
                try {
                    ElySkinLoader.Skin skin = ElySkinLoader.fetch(next);
                    synchronized (PlayerPreview.this) {
                        if (!closed && generation == expected) pendingSkin = skin;
                    }
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                } catch (IOException | RuntimeException unavailable) {
                    LOGGER.debug("Ely.by skin unavailable ({})", unavailable.getClass().getSimpleName());
                }
            });
        }
    }

    /** Add a horizontal drag angle in degrees; permits full 360-degree rotation. */
    public void rotate(float deltaDegrees) {
        if (!closed && Float.isFinite(deltaDegrees)) {
            dragYaw = (dragYaw + deltaDegrees) % 360.0f;
        }
    }

    /** Disable idle motion without disabling manual rotation. */
    public void setAnimated(boolean animated) {
        this.animated = animated;
    }

    /** Extract the full body inside the supplied GUI rectangle. */
    public void extract(GuiGraphicsExtractor graphics, int x, int y, int width, int height) {
        if (closed || width <= 0 || height <= 0) return;
        applyPendingSkin();
        double seconds = animated ? (System.nanoTime() - createdAt) / 1_000_000_000.0 : 0.0;
        AvatarRenderState avatar = new AvatarRenderState();
        avatar.entityType = EntityTypes.PLAYER;
        avatar.skin = customSkin == null ? DefaultPlayerSkin.getDefaultSkin() : customSkin;
        avatar.boundingBoxWidth = 0.6f;
        avatar.boundingBoxHeight = 1.8f;
        avatar.eyeHeight = 1.62f;
        avatar.lightCoords = LightCoordsUtil.FULL_BRIGHT;
        avatar.ageInTicks = (float) (seconds * 20.0);
        avatar.bodyRot = 180.0f + dragYaw + (float) (Math.sin(seconds * 0.65) * 2.5);
        avatar.yRot = (float) (Math.sin(seconds * 0.85) * 3.0);
        avatar.xRot = (float) (Math.sin(seconds * 0.55) * 1.5);
        avatar.showHat = true;
        avatar.showJacket = true;
        avatar.showLeftPants = true;
        avatar.showRightPants = true;
        avatar.showLeftSleeve = true;
        avatar.showRightSleeve = true;
        avatar.showCape = false;

        float scale = Math.min(width / 1.05f, height / 2.05f);
        Quaternionf cameraTilt = new Quaternionf().rotateX((float) Math.toRadians(5));
        Quaternionf rotation = new Quaternionf().rotateZ((float) Math.PI).mul(cameraTilt);
        graphics.entity(avatar, scale, new Vector3f(0, avatar.boundingBoxHeight / 2.0f, 0),
                rotation, cameraTilt, x, y, x + width, y + height);
    }

    private void applyPendingSkin() {
        ElySkinLoader.Skin result;
        synchronized (this) {
            result = pendingSkin;
            pendingSkin = null;
        }
        if (result == null) return;
        NativeImage pixels = null;
        DynamicTexture texture = null;
        try {
            pixels = SkinPixels.decode(result.png());
            texture = new DynamicTexture(() -> "Luminants Ely.by skin", pixels);
            pixels = null; // DynamicTexture owns the image.
            Minecraft.getInstance().getTextureManager().register(textureId, texture);
            textureRegistered = true;
            texture = null; // TextureManager owns the texture.
            customSkin = PlayerSkin.insecure(new ClientAsset.ResourceTexture(textureId, textureId),
                    null, null, result.slim() ? PlayerModelType.SLIM : PlayerModelType.WIDE);
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            if (texture != null) texture.close();
            if (pixels != null) pixels.close();
            releaseSkin();
            LOGGER.warn("Could not upload the lobby player skin; using default skin", unavailable);
        }
    }

    private void releaseSkin() {
        customSkin = null;
        if (textureRegistered) {
            Minecraft.getInstance().getTextureManager().release(textureId);
            textureRegistered = false;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        generation++;
        if (pendingLoad != null) pendingLoad.cancel(true);
        loader.shutdownNow();
        pendingSkin = null;
        releaseSkin();
    }
}
