package org.luminants.client.mixin;

import net.minecraft.client.Minecraft;
import org.luminants.client.LuminantsClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Release the native lobby's video and GPU resources before Minecraft shuts down. */
@Mixin(Minecraft.class)
public abstract class MinecraftShutdownMixin {
    @Inject(method = "stop", at = @At("HEAD"))
    private void luminants$beforeMinecraftStop(CallbackInfo ci) {
        LuminantsClient.closeLobbyBeforeMinecraftStop((Minecraft) (Object) this);
    }
}
