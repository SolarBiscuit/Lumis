package com.solarbiscuit.atmosphera.lumis.atmosphere;

import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * 0.18.0 (LR-9, with VU-6's weather part): what rain adds to the light shafts' mist. Full rain makes it three times as
 * thick at 100 % ({@code light_shafts.mist_in_rain}). Vanilla's rain level always reaches 1, so with a weather mod
 * (Stratos) the spell's intensity counts instead: a drizzle adds about half of what steady rain adds. Without one the
 * weight is the rain level itself, so 100 % is the picture of 0.17. The default is 50 % (the user's choice from storm
 * shots, 2026-12-22): twice as thick in full rain.
 */
final class RainMist {
    /** The intensity of ordinary rain in the lib's Weather service (its default without a weather mod). */
    static final float ORDINARY = 0.8f;
    private static final Weather.Sample WEATHER = new Weather.Sample();

    private RainMist() {
    }

    /** How much the mist grows: 1 dry, 3 in full rain at 100 %. */
    static float factor(float option, float weight) {
        return 1f + 2f * option * weight;
    }

    /** The rain's weight, 0..1: the rain level, or a weather mod's intensity (which already follows that level). */
    static float weight(float rainLevel, boolean spell, float intensity) {
        float w = spell ? intensity / ORDINARY : rainLevel;
        return w > 0f ? Math.min(1f, w) : 0f;
    }

    /** The weight now. Render thread. */
    static float weight(ClientLevel level, float partialTick) {
        Weather.current(level, partialTick, WEATHER);
        return weight(level.getRainLevel(partialTick), WEATHER.modelled, WEATHER.intensity);
    }

    static float factor(float weight) {
        return factor(LumisConfig.shaftRainMist.get().floatValue(), weight);
    }
}
