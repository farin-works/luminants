package org.luminants.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Supplier;

/** Client-thread-only navigation; never deletes or reopens an existing save. */
final class TestWorldService {
    private static final Logger LOGGER = LoggerFactory.getLogger(TestWorldService.class);
    private final Minecraft minecraft;
    private final LobbyRuntime runtime;
    private final LaunchDelay delay = new LaunchDelay();
    private LuminantsScreen source;
    private boolean returning;
    private boolean opening;
    private boolean entered;

    TestWorldService(Minecraft minecraft, LobbyRuntime runtime) {
        this.minecraft = minecraft;
        this.runtime = runtime;
    }

    boolean reserve() {
        if (source != null || returning || opening || !canStart()
                || !(minecraft.gui.screen() instanceof LuminantsScreen screen) || screen.isDisposed()) return false;
        source = screen;
        delay.reset();
        runtime.testWorldState(true, null);
        return true;
    }

    void acknowledge() {
        if (source != null) delay.arm(System.nanoTime());
    }

    void cancel() {
        if (source == null) return;
        source = null;
        delay.reset();
        runtime.testWorldState(false, "Запуск отменён: состояние лобби изменилось.");
    }

    private boolean canStart() {
        return minecraft.isRunning() && minecraft.level == null && minecraft.getSingleplayerServer() == null
                && minecraft.getConnection() == null && !runtime.fullscreenConfirmationPending()
                && runtime.canStartTestWorld();
    }

    void tick() {
        if (opening) return;
        if (source != null) {
            if (minecraft.gui.screen() != source || source.isDisposed() || !canStart()) {
                cancel();
                return;
            }
            if (delay.tick(System.nanoTime())) open();
            return;
        }
        if (!returning) return;
        if (minecraft.level != null) entered = true;
        if (minecraft.level == null && minecraft.getSingleplayerServer() == null) {
            if (minecraft.gui.screen() instanceof TitleScreen) {
                returning = false;
                if (!entered) runtime.testWorldState(false, "Minecraft не завершил загрузку мира.");
                minecraft.gui.setScreen(new LuminantsScreen(runtime));
            } else if (minecraft.gui.screen() instanceof LuminantsScreen) {
                returning = false;
                if (!entered) runtime.testWorldState(false, "Minecraft не завершил загрузку мира.");
            }
        }
    }

    private void open() {
        source = null;
        delay.reset();
        returning = true;
        entered = false;
        opening = true;
        try {
            var storage = minecraft.getLevelSource();
            String id = allocateSaveId(storage.getBaseDir(), UUID::randomUUID);
            minecraft.createWorldOpenFlows().createFreshLevel(id, levelSettings(id), worldOptions(),
                    registries -> registries.lookupOrThrow(Registries.WORLD_PRESET)
                            .getOrThrow(worldPreset()).value().createWorldDimensions(),
                    new LuminantsScreen(runtime));
            runtime.testWorldState(false, null);
        } catch (IOException | RuntimeException | LinkageError failure) {
            LOGGER.error("Unable to create Luminants test world", failure);
            runtime.testWorldState(false, "Ошибка подготовки сохранения или загрузки Minecraft.");
            if (minecraft.level == null && minecraft.getSingleplayerServer() == null) {
                returning = false;
                if (!(minecraft.gui.screen() instanceof LuminantsScreen screen) || screen.isDisposed())
                    minecraft.gui.setScreen(new LuminantsScreen(runtime));
            }
        } finally {
            opening = false;
        }
    }

    static LevelSettings levelSettings(String id) {
        return new LevelSettings("Luminants Test World " + id.substring("luminants-test-".length()), GameType.SURVIVAL,
                new LevelSettings.DifficultySettings(Difficulty.NORMAL, false, false),
                false, WorldDataConfiguration.DEFAULT);
    }

    static WorldOptions worldOptions() { return WorldOptions.defaultWithRandomSeed(); }

    static ResourceKey<WorldPreset> worldPreset() { return WorldPresets.FLAT; }

    /** Atomically claim an empty save directory. Vanilla owns the world data and locks. */
    static String allocateSaveId(Path savesDirectory, Supplier<UUID> ids) throws IOException {
        for (int attempt = 0; attempt < 16; attempt++) {
            String id = "luminants-test-" + ids.get();
            try {
                Files.createDirectory(savesDirectory.resolve(id));
                return id;
            } catch (FileAlreadyExistsException collision) {
                // This includes files and symlinks; never open or delete them.
            }
        }
        throw new IOException("Cannot allocate a unique test world save ID");
    }

    /** Give Chromium both a later client tick and wall-clock time to deliver IPC. */
    static final class LaunchDelay {
        private boolean armed;
        private int ticks;
        private long armedAt;

        void arm(long now) {
            if (armed) return;
            armed = true;
            armedAt = now;
        }

        boolean tick(long now) {
            return armed && ++ticks >= 2 && now - armedAt >= 150_000_000L;
        }

        void reset() { armed = false; ticks = 0; }
    }
}
