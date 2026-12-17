package com.example.radiomod;

import dev.ryanhcode.sable.companion.SableCompanion;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.client.sounds.SoundBufferLibrary;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

public class RadioClient {
    static final double RANGE = 50;
    private static final Map<RadioBlockEntity, RadioSound> SOUNDS = new WeakHashMap<>();

    static void openScreen(RadioBlockEntity radio) {
        Minecraft.getInstance().setScreen(new RadioScreen(radio));
    }

    static double distance(RadioBlockEntity radio) {
        var player = Minecraft.getInstance().player;
        if (player == null) return Double.MAX_VALUE;
        // если радио на корабле, получаем его настоящую позицию в мире
        Vec3 pos = SableCompanion.INSTANCE.projectOutOfSubLevel(
                radio.getLevel(), Vec3.atCenterOf(radio.getBlockPos()));
        return pos.distanceTo(player.getEyePosition());
    }

    static void tick(RadioBlockEntity radio) {
        RadioSound sound = SOUNDS.get(radio);
        if (sound != null && sound.matches()) return;
        if (radio.playing && distance(radio) <= RANGE) {
            RadioSound next = new RadioSound(radio);
            SOUNDS.put(radio, next);
            Minecraft.getInstance().getSoundManager().play(next);
        }
    }

    static class RadioSound extends AbstractTickableSoundInstance {
        private final RadioBlockEntity radio;
        private final String url;
        private final long start;

        RadioSound(RadioBlockEntity radio) {
            super(SoundEvent.createVariableRangeEvent(
                            ResourceLocation.fromNamespaceAndPath(RadioMod.ID, "radio")),
                    SoundSource.RECORDS, SoundInstance.createUnseededRandom());
            this.radio = radio;
            this.url = radio.url;
            this.start = radio.startTime;
            this.relative = true;               // громкость считаем сами
            this.attenuation = Attenuation.NONE;
            updateVolume();
        }

        boolean matches() {
            return radio.playing && radio.url.equals(url) && radio.startTime == start;
        }

        private void updateVolume() {
            double d = distance(radio);
            volume = d > RANGE ? 0f : (float) Math.min(1.0, 1.2 * (1.0 - d / RANGE) + 0.05);
        }

        @Override
        public void tick() {
            var level = Minecraft.getInstance().level;
            if (radio.isRemoved() || radio.getLevel() != level || !matches()) {
                stop();
                return;
            }
            updateVolume();
            if (volume < dbgMin) dbgMin = volume;
            if (volume > dbgMax) dbgMax = volume;
            if (++dbgTicks >= 100) {
                com.mojang.logging.LogUtils.getLogger().info(
                        "Radio: 100 ticks took {} ms, volume min={} max={}",
                        (System.nanoTime() - dbgT0) / 1_000_000, dbgMin, dbgMax);
                dbgTicks = 0; dbgMin = 9f; dbgMax = -1f; dbgT0 = System.nanoTime();
            }
        }

        private int dbgTicks;
        private float dbgMin = 9f, dbgMax = -1f;
        private long dbgT0 = System.nanoTime();

        @Override
        public boolean canStartSilent() { return true; }

        @Override
        public CompletableFuture<AudioStream> getStream(SoundBufferLibrary buffers, Sound sound, boolean looping) {
            var level = radio.getLevel();
            return CompletableFuture.supplyAsync(() -> {
                try {
                    MediaResolver.Source source = MediaResolver.load(url);
                    // пропускаем уже проигранное, чтобы все слышали одно и то же место
                    double skip = Math.max(0, level.getGameTime() - start) / 20.0;
                    // Decode ahead on a dedicated worker so MP3/AAC frame decoding
                    // never stalls Minecraft's real-time audio thread.
                    AudioStream decoded = source.open(skip);
                    // AAC is decoded completely into RAM by AacStream before this point.
                    // Adding another producer/consumer queue only creates an unnecessary
                    // synchronization boundary on the real-time mixer thread.
                    return decoded instanceof AacStream ? decoded : new BufferedAudioStream(decoded);
                } catch (Exception e) {
                    com.mojang.logging.LogUtils.getLogger().error("Radio: не удалось загрузить {}", url, e);
                    var mc = Minecraft.getInstance();
                    mc.execute(() -> {
                        if (mc.player != null) mc.player.displayClientMessage(
                                net.minecraft.network.chat.Component.literal("Радио: " + e.getMessage()), false);
                    });
                    throw new java.util.concurrent.CompletionException(e);
                }
            }, Util.ioPool());
        }
    }
}
