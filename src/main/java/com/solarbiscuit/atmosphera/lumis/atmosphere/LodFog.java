package com.solarbiscuit.atmosphera.lumis.atmosphere;

import com.solarbiscuit.atmosphera.lib.compat.lod.LodFogChain;
import net.minecraft.client.Minecraft;

/**
 * Fog hand-over to NeoVoxy's LODs (Lumis 0.10.0, NeoVoxy API 4 fog hook): the light shafts' height mist is marched to
 * at most {@code light_shafts.distance} blocks; past that, on LOD terrain, NeoVoxy's own distance fog used to take over
 * with its own colour and curve, on top of the march's capped haze. Now the same mist continues analytically in
 * NeoVoxy's LOD composite: optical depth of {@code density * exp(-(y - sea level) / 32)} from the march limit to the
 * LOD point along the view ray (exact for a straight ray over the height falloff, the region below sea level counted
 * at sea-level density), coloured like the composite's haze (fog colour by eye sky light, plus a little sunlight), and
 * NeoVoxy's own LOD fog is scaled down by the share the mist already covers. Lumis's composite then adds the march's
 * near haze and beams on top, so near and far are one fog.
 * <p>
 * The parameters come from the last frame's march ({@link LightShafts}); without a fresh march (mist off, sun down,
 * under water, shafts off) the hook does nothing and NeoVoxy's fog stays as it was.
 * <p>
 * 0.13.11: a provider in the lib's LOD fog chain ({@link LodFogChain}, lib 0.12.0) instead of the deprecated single
 * handler, so it shares NeoVoxy's composite with other mods' fog (Atmosphera's haze owns the LOD fog since 0.16.2; this
 * mist never does). Its two vec4s are wherever the chain puts them.
 */
final class LodFog {
    /**
     * Statements inside NeoVoxy's {@code voxyExt_fog(inout vec3 colour, vec3 position, float dist, inout float builtIn)};
     * {@code %1$d} and {@code %2$d} are this provider's two vec4s in {@code voxyExt_fogData}.
     */
    private static final String GLSL = """
            // Lumis: the light shafts' mist past the march limit. voxyExt_fogData[%1$d]: density, 1 / height scale,
            // sea level minus camera y, march limit; [%2$d]: rgb haze colour, w: mist share (0 = off).
            if (voxyExt_fogData[%2$d].w > 0.0) {
                vec4 lumisM = voxyExt_fogData[%1$d];
                if (dist > lumisM.w) {
                    float lumisDy = position.y / max(dist, 1e-3);
                    // 0.18.0 (A-020): the mean of exp(-max(height, 0) / scale) along the ray, from its integral: the
                    // height itself below sea level, (1 - exp) above. Clamping the two ends first gave a ray that
                    // crosses sea level too little mist.
                    float lumisA0 = lumisM.w * lumisDy - lumisM.z;
                    float lumisA1 = dist * lumisDy - lumisM.z;
                    float lumisI0 = min(lumisA0, 0.0) + (1.0 - exp(-max(lumisA0, 0.0) * lumisM.y)) / lumisM.y;
                    float lumisI1 = min(lumisA1, 0.0) + (1.0 - exp(-max(lumisA1, 0.0) * lumisM.y)) / lumisM.y;
                    float lumisAvg = abs(lumisA1 - lumisA0) < 0.05 ? exp(-max(lumisA0, 0.0) * lumisM.y)
                            : (lumisI1 - lumisI0) / (lumisA1 - lumisA0);
                    float lumisCover = voxyExt_fogData[%2$d].w * (1.0 - exp(-lumisM.x * (dist - lumisM.w) * lumisAvg));
                    colour = mix(colour, voxyExt_fogData[%2$d].rgb, lumisCover);
                    builtIn *= 1.0 - lumisCover;
                }
            }
            """;

    private LodFog() {
    }

    /** Mod construction (NeoVoxy builds its composite shaders with the chain). */
    static void register() {
        LodFogChain.register(new LodFogChain.Provider() {
            @Override
            public String id() {
                return "lumis:shaft_mist";
            }

            @Override
            public int vec4s() {
                return 2;
            }

            @Override
            public String glsl(int base) {
                return String.format(java.util.Locale.ROOT, GLSL, base, base + 1);
            }

            @Override
            public void data(float[] out, int base) {
                if (!LightShafts.tailFresh()) {
                    return;
                }
                double camY = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition().y;
                int i = base * 4;
                out[i] = LightShafts.tailDensity;
                out[i + 1] = 1f / 32f;
                out[i + 2] = (float) (LightShafts.tailBase - camY);
                out[i + 3] = LightShafts.tailLimit;
                out[i + 4] = LightShafts.TAIL_COLOUR[0];
                out[i + 5] = LightShafts.TAIL_COLOUR[1];
                out[i + 6] = LightShafts.TAIL_COLOUR[2];
                out[i + 7] = LightShafts.tailMist;
            }
        });
    }
}
