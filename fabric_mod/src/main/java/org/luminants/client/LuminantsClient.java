package org.luminants.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.gui.screens.TitleScreen;
import org.luminants.client.ui.LobbyScreen;

public final class LuminantsClient implements ClientModInitializer {
    @Override public void onInitializeClient() {
        org.luminants.client.match.MatchTransport.register();
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> ClientRuntime.stop());
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof TitleScreen) {
                client.execute(() -> {
                    if (client.gui.screen() == screen) client.gui.setScreen(new LobbyScreen());
                });
            }
        });
    }
}
