package org.luminants.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

/** Plays the Luminants lobby soundtrack through Minecraft's sound engine. */
final class LobbyMusic {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("luminants", "lobby_matchmaking");
    private static final SoundEvent SOUND = SoundEvent.createVariableRangeEvent(ID);

    private LobbySound playing;

    static void register() {
        Registry.register(BuiltInRegistries.SOUND_EVENT, ID, SOUND);
    }

    void tick(Minecraft minecraft, LobbyRuntime runtime) {
        float volume = minecraft.gui.screen() instanceof LuminantsScreen ? runtime.lobbyMusicVolume() : 0.0F;
        if (volume <= 0.0F) {
            stop(minecraft);
            return;
        }

        if (playing == null || !minecraft.getSoundManager().isActive(playing)) {
            playing = new LobbySound(volume);
            SoundEngine.PlayResult result = minecraft.getSoundManager().play(playing);
            if (result == SoundEngine.PlayResult.NOT_STARTED) {
                playing = null;
            }
        } else {
            playing.setTargetVolume(volume);
        }
    }

    void stop(Minecraft minecraft) {
        if (playing == null) return;
        minecraft.getSoundManager().stop(playing);
        playing = null;
    }

    private static final class LobbySound extends AbstractTickableSoundInstance {
        private float targetVolume;

        LobbySound(float volume) {
            super(SOUND, SoundSource.MASTER, SoundInstance.createUnseededRandom());
            this.looping = true;
            this.relative = true;
            this.attenuation = SoundInstance.Attenuation.NONE;
            this.pitch = 1.0F;
            this.volume = volume;
            this.targetVolume = volume;
        }

        void setTargetVolume(float volume) {
            targetVolume = volume;
        }

        @Override
        public void tick() {
            volume += (targetVolume - volume) * 0.18F;
            if (Math.abs(targetVolume - volume) < 0.001F) volume = targetVolume;
        }
    }
}
