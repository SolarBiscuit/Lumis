package com.solarbiscuit.atmosphera.lumis.color;

import static com.solarbiscuit.atmosphera.lib.util.AtmosMath.smoothstep;

/** Firelight that wavers ({@code colored_light.flicker}, 0.20.0), for what is tinted on the CPU. Pure, so that a test can call it. */
final class ColoredLightFlicker {
    private ColoredLightFlicker() {
    }

    /** 0.20.0: {@code lumis_fire} (HueGlsl) for a tint at a place {@code d2} (blocks squared) from the camera: 1 while the option is off. */
    static float at(double x, double y, double z, double d2, double seconds, float strength, float red, float blue) {
        if (strength <= 0f || d2 > 9216.0) {
            return 1f;
        }
        double at = (x * 38.0 + y * 29.0 + z * 45.0) * (2.0 * Math.PI / 4096.0);
        double t = seconds * (2.0 * Math.PI / 3600.0);
        double wave = Math.sin(t * 4010.0 + at) * 0.5 + Math.sin(t * 6473.0 + at * 2.0) * 0.3 + Math.sin(t * 1290.0 - at) * 0.2;
        return 1f + 0.25f * strength * (float) wave * smoothstep(-0.1f, 0.1f, red - blue) * (1f - smoothstep(2304f, 9216f, (float) d2));
    }
}
