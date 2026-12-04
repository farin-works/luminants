package org.luminants.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TestWorldServiceTest {
    @TempDir Path saves;

    @Test void collisionsAreSkippedAndExistingSavesNeverSelected() throws IOException {
        UUID existing = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID fresh = UUID.fromString("00000000-0000-0000-0000-000000000002");
        Path existingDirectory = Files.createDirectory(saves.resolve("luminants-test-" + existing));
        Path levelData = Files.writeString(existingDirectory.resolve("level.dat"), "existing save");
        var ids = new ArrayDeque<>(List.of(existing, fresh));
        assertEquals("luminants-test-" + fresh, TestWorldService.allocateSaveId(saves, ids::removeFirst));
        assertTrue(Files.isDirectory(saves.resolve("luminants-test-" + fresh)));
        assertThrows(IOException.class, () -> TestWorldService.allocateSaveId(saves, () -> existing));
        assertEquals("existing save", Files.readString(levelData));
    }

    @Test void existingFilesCannotBeUsedAsWorldDirectories() throws IOException {
        UUID existing = UUID.fromString("00000000-0000-0000-0000-000000000003");
        Path file = Files.writeString(saves.resolve("luminants-test-" + existing), "keep");
        assertThrows(IOException.class, () -> TestWorldService.allocateSaveId(saves, () -> existing));
        assertEquals("keep", Files.readString(file));
    }

    @Test void vanillaStorageAcceptsAnAtomicallyReservedEmptyDirectory() throws Exception {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000004");
        // This exercises the same storage/lock API as WorldOpenFlows without reading NBT,
        // loading data packs, starting an integrated server or needing a data fixer.
        var storage = new LevelStorageSource(saves, saves.resolve("backups"),
                LevelStorageSource.parseValidator(saves.resolve("allowed_symlinks.txt")), null);
        String name = TestWorldService.allocateSaveId(storage.getBaseDir(), () -> id);
        try (var access = storage.validateAndCreateAccess(name)) {
            assertEquals(name, access.getLevelId());
            assertFalse(access.hasWorldData());
            assertTrue(Files.isRegularFile(saves.resolve(name).resolve("session.lock")));
        }
    }

    @Test void launchRequiresAcknowledgementAndLaterTicks() {
        var delay = new TestWorldService.LaunchDelay();
        assertFalse(delay.tick(1_000_000_000L));
        delay.arm(1_000_000_000L);
        assertFalse(delay.tick(1_000_000_001L));
        assertFalse(delay.tick(1_100_000_000L));
        assertTrue(delay.tick(1_150_000_000L));
        delay.reset();
        assertFalse(delay.tick(2_000_000_000L));
        delay.arm(2_000_000_000L);
        assertFalse(delay.tick(2_200_000_000L));
        assertTrue(delay.tick(2_200_000_001L));
    }

    @Test void launchRequiresVerifiedConnectedReadyProfile() {
        assertTrue(LobbyRuntime.testWorldAuthorized(false, true, true, "READY", "CONNECTED", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(true, true, true, "READY", "CONNECTED", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, false, true, "READY", "CONNECTED", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, true, false, "READY", "CONNECTED", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, true, true, "ERROR", "CONNECTED", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, true, true, "READY", "RECONNECTING", "READY", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, true, true, "READY", "CONNECTED", "LOADING", "Player"));
        assertFalse(LobbyRuntime.testWorldAuthorized(false, true, true, "READY", "CONNECTED", "READY", " "));
    }

    @Test void worldUsesVanillaSurvivalNormalSuperflatDefaults() {
        var settings = TestWorldService.levelSettings("luminants-test-00000000-0000-0000-0000-000000000001");
        assertEquals("Luminants Test World 00000000-0000-0000-0000-000000000001", settings.levelName());
        assertEquals(GameType.SURVIVAL, settings.gameType());
        assertEquals(Difficulty.NORMAL, settings.difficultySettings().difficulty());
        assertFalse(settings.difficultySettings().hardcore());
        assertFalse(settings.difficultySettings().locked());
        assertFalse(settings.allowCommands());
        assertEquals(WorldDataConfiguration.DEFAULT, settings.dataConfiguration());
        assertEquals("minecraft:flat", TestWorldService.worldPreset().identifier().toString());
        var options = TestWorldService.worldOptions();
        assertTrue(options.generateStructures());
        assertFalse(options.generateBonusChest());
        assertFalse(options.isOldCustomizedWorld());
    }
}
