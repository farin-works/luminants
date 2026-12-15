package org.luminants.client.scene;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.player.PlayerSkin;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.function.Supplier;

/** Native picture-in-picture avatar preview; never creates or mutates a world entity. */
public final class PlayerScene implements AutoCloseable {
    private static final float HEIGHT = 1.8f;
    private final PreviewPose pose = new PreviewPose(System::nanoTime);
    private GameProfile profile;
    private Supplier<PlayerSkin> skinLookup;

    /** Coordinates are actual GUI pixels, not transformed logical coordinates. */
    public void extract(GuiGraphicsExtractor graphics, Minecraft minecraft,
                        int x, int y, int w, int h, boolean reduced, boolean accepted) {
        if (w <= 0 || h <= 0) {
            reset();
            return;
        }
        GameProfile current = minecraft.getGameProfile();
        if (!current.equals(profile)) {
            profile = current;
            skinLookup = minecraft.getSkinManager().createLookup(current, false);
        }
        PlayerSkin skin = null;
        try {
            skin = skinLookup.get();
        } catch (RuntimeException unavailable) {
            // A failed asynchronous skin request must not take down the lobby.
            // Do not log player/profile data or repeatedly fetch in extraction.
        }
        if (skin == null) skin = DefaultPlayerSkin.get(current);
        PreviewPose.Sample sample = pose.sample(reduced, accepted);

        // Extraction is deferred: each submitted state must own its values.
        AvatarRenderState state = new AvatarRenderState();
        state.entityType = EntityTypes.PLAYER;
        state.skin = skin;
        state.boundingBoxWidth = 0.6f;
        state.boundingBoxHeight = HEIGHT;
        state.eyeHeight = 1.62f;
        state.bodyRot = sample.bodyYaw();
        state.yRot = sample.headYaw();
        state.xRot = sample.headPitch();
        state.ageInTicks = sample.breathingTicks();
        state.showCape = false;
        // The native avatar renderer chooses wide/slim from the skin and enables
        // all six outer layers by default. No leg animation: planted stance.
        float scale = Math.min(h * 0.84f / HEIGHT, w * 0.80f / 1.1f);
        graphics.entity(state, scale, new Vector3f(0, HEIGHT / 2, 0),
                new Quaternionf().rotateZ((float) Math.PI), new Quaternionf(),
                x, y, x + w, y + h);
    }

    public void reset() {
        pose.reset();
    }

    @Override
    public void close() {
        reset();
        skinLookup = null;
        profile = null;
    }
}
