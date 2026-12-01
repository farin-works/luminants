package org.luminants.client.mixin;

import net.minecraft.client.Minecraft;
import org.luminants.client.LuminantsClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Close the active browser before MCEF Modern handles CLIENT_STOPPING. */
@Mixin(Minecraft.class)
public abstract class MinecraftShutdownMixin {
    @Inject(method = "stop", at = @At("HEAD"))
    private void luminants$beforeMinecraftStop(CallbackInfo ci) {
        LuminantsClient.closeLobbyBeforeMinecraftStop((Minecraft) (Object) this);
    }
}
