package org.luminants.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.sounds.SoundSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Fabric entrypoint for the title-screen lobby. */
public final class LuminantsClient implements ClientModInitializer {
    private static volatile LobbyRuntime runtime;
    private static boolean firstTitle = true;
    private static boolean vanillaMusicMuted;
    private final LobbyMusic lobbyMusic = new LobbyMusic();
    public static boolean isDisabled() {
        return Boolean.getBoolean("luminants.mod.disabled");
    }

    @Override
    public void onInitializeClient() {
        if (isDisabled()) return;
        LobbyMusic.register();
        ClientTickEvents.END_CLIENT_TICK.register(minecraft -> {
            if (!vanillaMusicMuted) {
                // Luminants owns lobby music independently of Minecraft's Music slider.
                // Persist the vanilla slider at 0 on every game launch.
                minecraft.options.getSoundSourceOptionInstance(SoundSource.MUSIC).set(0.0);
                minecraft.options.save();
                vanillaMusicMuted = true;
            }
            if (runtime == null && minecraft.getUser() != null) {
                runtime = new LobbyRuntime(minecraft);
                runtime.start();
            }
            if (firstTitle && runtime != null && minecraft.gui.screen() instanceof TitleScreen) {
                firstTitle = false;
                minecraft.gui.setScreen(new LuminantsScreen(runtime));
            }
            if (runtime != null) {
                runtime.tickTestWorld();
                lobbyMusic.tick(minecraft, runtime);
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(minecraft -> {
            lobbyMusic.stop(minecraft);
            if (runtime != null) runtime.close();
        });
    }

    public static void openLobby() {
        if (isDisabled()) return;
        Minecraft minecraft = Minecraft.getInstance();
        if (runtime != null && !(minecraft.gui.screen() instanceof LuminantsScreen)) {
            minecraft.gui.setScreen(new LuminantsScreen(runtime));
        }
    }

    /**
     * Minecraft.stop() does not automatically remove its active Screen.
     * Release native lobby textures and decoder on the render thread before
     * shutdown; subsequent removal is idempotent.
     */
    public static void closeLobbyBeforeMinecraftStop(Minecraft minecraft) {
        if (!RenderSystem.isOnRenderThread()) return;
        if (minecraft.gui != null && minecraft.gui.screen() instanceof LuminantsScreen lobbyScreen) {
            try {
                lobbyScreen.removed();
            } catch (RuntimeException ignored) {
                // Resource teardown must never prevent Minecraft shutdown.
            }
        }
    }

    static void handleUiNavigation(String action) {
        Minecraft minecraft = Minecraft.getInstance();
        switch (action) {
            case "exit" -> minecraft.stop();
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

}
