package org.luminants.client.mixin;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.luminants.client.LuminantsClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {
    private TitleScreenMixin(Component component) {
        super(component);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void luminants$addLobbyButton(CallbackInfo ci) {
        if (LuminantsClient.isDisabled()) return;
        addRenderableWidget(Button.builder(Component.literal("LUMINANTS"),
                        ignored -> LuminantsClient.openLobby())
                .bounds(width - 126, height - 35, 116, 20).build());
    }
}
