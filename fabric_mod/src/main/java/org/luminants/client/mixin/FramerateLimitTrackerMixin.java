package org.luminants.client.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import net.minecraft.client.Minecraft;
import org.luminants.client.LuminantsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Customize the lobby render cap without changing Minecraft's world FPS option. */
@Mixin(FramerateLimitTracker.class)
public abstract class FramerateLimitTrackerMixin {
    @Inject(method = "getFramerateLimit", at = @At("RETURN"), cancellable = true)
    private void luminants$lobbyFrameLimit(CallbackInfoReturnable<Integer> cir) {
        FramerateLimitTracker tracker = (FramerateLimitTracker) (Object) this;
        // The native 26.2 tracker returns 60 in a menu, even when the video
        // setting differs. Preserve its iconified and inactivity throttles.
        if (tracker.getThrottleReason() != FramerateLimitTracker.FramerateThrottleReason.OUT_OF_LEVEL_MENU) return;

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null && minecraft.gui.screen() instanceof LuminantsScreen lobby) {
            cir.setReturnValue(lobby.frameRateLimit());
        }
    }
}
