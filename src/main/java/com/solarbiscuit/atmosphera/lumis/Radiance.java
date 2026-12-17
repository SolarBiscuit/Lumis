package com.solarbiscuit.atmosphera.lumis;

import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lumis.shadow.SunShadows;

/**
 * 0.16.0 "Radiance" measurement build (docs/roadmaps/LUMIS-ROADMAP.md "0.16.0"): the file-only option
 * {@code radiance.variant} turns each visual upgrade on by its bit, live, so one game session can time and shoot
 * every variant against the old picture. 0 is 0.15.12's picture. 0.16.1 keeps the winners and removes this class.
 * <p>
 * The bits reach every shader through the frame block ({@code lumis_Radiance.x}) and {@link #GLSL}'s
 * {@code lumis_rad(bit)}.
 */
public final class Radiance {
    /** VU-10: smoothstep edge and contact-hardened penumbra of the sun shadow. */
    public static final int PENUMBRA = 1;
    /** VU-10: world-locked micro-relief on the shadow edge. */
    public static final int RELIEF = 2;
    /** VU-7: block light's share taken in the fragment, after the shadow, so torches stay warm in daytime shade. */
    public static final int BLOCK_SHARE = 4;
    /** VU-8: Karis-weighted bright pass. */
    public static final int KARIS = 8;
    /** VU-8: bloom levels weighted on the way up (coarse levels less). */
    public static final int UPSAMPLE = 16;
    /** VU-8: bloom laid over the picture without clipping, keeping its own color. */
    public static final int COMPOSITE = 32;
    /** VU-9: bloom threshold lowered where the color volume holds strong block light. */
    public static final int HUE_THRESHOLD = 64;
    /** VU-11: four lateral taps round shadow corners (HIGH shadows only). */
    public static final int CORNERS = 128;
    /** VU-4: sun-ray mask gap contrast (squared open-sky share). */
    public static final int RAY_GAPS = 256;
    /** LR-4: the sun's look (two-lobe lens glow, gold bloom core, fainter radial streaks, warmer sunlight). */
    public static final int SUN = 512;
    /** LR-4: the wet-ground sun highlight as a normalized lobe with Fresnel. */
    public static final int WET_SUN = 1024;

    /** GLSL helper, guarded so several snippets can carry it. */
    public static final String GLSL = """
            #ifndef LUMIS_RAD
            #define LUMIS_RAD
            bool lumis_rad(int bit) { return (int(lumis_Radiance.x) & bit) != 0; }
            #endif
            """;

    private Radiance() {
    }

    /** The bits as set in the file (read every frame; Forge reloads the file while the game runs). */
    public static int bits() {
        return LumisConfig.radianceVariant == null ? 0 : LumisConfig.radianceVariant.get();
    }

    public static boolean on(int bit) {
        return (bits() & bit) != 0;
    }

    /** Before any feature registers shaders: the frame slot must be in the block they are built with. */
    public static void register() {
        FrameUniforms.vec4("lumis_Radiance", "x: radiance.variant bits (0.16.0 measurement build; VU-11 only with HIGH shadows)", out -> {
            int b = bits();
            if (LumisConfig.shadowQuality.get() != SunShadows.Quality.HIGH) {
                b &= ~CORNERS;
            }
            out[0] = b;
            out[1] = 0f;
            out[2] = 0f;
            out[3] = 0f;
        });
    }
}
