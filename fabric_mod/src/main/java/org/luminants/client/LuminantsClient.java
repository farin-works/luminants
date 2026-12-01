package org.luminants.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.dimaskama.mcef.api.MCEFApi;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Fabric entrypoint for the title-screen lobby. */
public final class LuminantsClient implements ClientModInitializer {
    private static volatile LobbyRuntime runtime;
    private static volatile MCEFApi.Initialization mcefInitialization;
    private static boolean firstTitle = true;
    private static boolean vanillaRequested;

    @Override
    public void onInitializeClient() {
        // Native Chromium initializes asynchronously; the render thread never awaits it.
        mcefInitialization = MCEFApi.initialize();
        ClientTickEvents.END_CLIENT_TICK.register(minecraft -> {
            if (runtime == null && minecraft.getUser() != null) {
                runtime = new LobbyRuntime(minecraft);
                runtime.start();
            }
            if (firstTitle && !vanillaRequested && runtime != null && minecraft.gui.screen() instanceof TitleScreen) {
                firstTitle = false;
                minecraft.gui.setScreen(new LuminantsScreen(runtime));
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(minecraft -> {
            if (runtime != null) runtime.close();
        });
    }

    public static void openLobby() {
        Minecraft minecraft = Minecraft.getInstance();
        if (runtime != null && !(minecraft.gui.screen() instanceof LuminantsScreen)) {
            vanillaRequested = false;
            minecraft.gui.setScreen(new LuminantsScreen(runtime));
        }
    }

    static MCEFApi.Initialization mcefInitialization() {
        return mcefInitialization;
    }

    /**
     * Minecraft.stop() does not remove the current Screen. Release Chromium
     * before MCEF Modern's later CLIENT_STOPPING callback disposes CefApp.
     * The window-close path calls stop() from the render thread. Never queue
     * a late native teardown that might run after CefApp has been disposed.
     */
    public static void closeLobbyBeforeMinecraftStop(Minecraft minecraft) {
        if (!RenderSystem.isOnRenderThread()) return;
        if (minecraft.gui != null && minecraft.gui.screen() instanceof LuminantsScreen lobbyScreen) {
            try {
                lobbyScreen.removed();
            } catch (RuntimeException ignored) {
                // A native browser teardown failure must not prevent stop().
            }
        }
    }

    static void handleUiNavigation(String action) {
        Minecraft minecraft = Minecraft.getInstance();
        switch (action) {
            case "exit" -> minecraft.stop();
            case "openVanilla" -> {
                vanillaRequested = true;
                minecraft.gui.setScreen(new TitleScreen());
            }
            case "openLauncher" -> {
                // Launcher supplies its own native executable path on launch.
                // It is not a URL or a command passed by browser JavaScript.
                String path = System.getProperty("luminants.launcher.path", "");
                if (!path.isBlank()) {
                    try {
                        Path executable = Path.of(path).toAbsolutePath().normalize();
                        if (Files.isRegularFile(executable) && Files.isExecutable(executable)) {
                            new ProcessBuilder(executable.toString()).start();
                            return;
                        }
                    } catch (IOException | RuntimeException ignored) {
                        // Show a useful action instead of pretending the launcher opened.
                    }
                }
                if (runtime != null) {
                    runtime.panelError("Запустите Luminants Launcher вручную и войдите в Ely.by.");
                }
            }
            default -> { }
        }
    }

    static void returnToVanilla() {
        handleUiNavigation("openVanilla");
    }
}
