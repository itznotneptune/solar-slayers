package dev.solarslayers.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvent;

/**
 * Interface-category sounds at a volume percent. Minecraft caps one sound at 100% before applying the Master and
 * Interface sliders (SoundEngine.calculateVolume), so above 100% the same sound is started several times in the same
 * tick, which plays louder.
 */
public final class Sounds {
    private Sounds() {}

    public static void play(SoundEvent sound, float pitch, int percent) {
        if (percent <= 0) return;
        Minecraft mc = Minecraft.getInstance();
        int copies = Math.max(1, (int) Math.ceil(percent / 100.0));
        float each = percent / 100f / copies;
        for (int i = 0; i < copies; i++) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(sound, pitch, each));
        }
    }
}
