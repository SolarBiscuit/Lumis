package com.solarbiscuit.atmosphera.lumis.util;

import com.solarbiscuit.atmosphera.lib.compat.lod.LodUnits;
import com.solarbiscuit.atmosphera.lumis.Lumis;

/**
 * 0.13.11: Lumis's texture units for samplers on NeoVoxy LOD terrain, claimed from the lib ({@link LodUnits}, lib 0.12.0)
 * instead of hard-coded. Claimed when this class loads, which is at mod construction: the LOD snippets that put the
 * numbers into their {@code binding =} are registered there. The preferred units are the ones Lumis used since 0.10.0,
 * so nothing moves unless another mod already holds one. With all of 8-15 taken the preferred unit is used anyway
 * (and logged): an overlap, as before 0.13.11, rather than a shader that does not compile.
 */
public final class LodTextureUnits {
    /** The far sun-shadow horizon map ({@code lumis_FarShadowLod}, 2D). */
    public static final int FAR_SHADOW = claim("lumis:far_shadow", 13);
    /** The near coloured-light volume ({@code lumis_HueLod}, 3D). */
    public static final int HUE = claim("lumis:hue", 15);
    /** The far coloured-light volume ({@code lumis_HueFarLod}, 3D). */
    public static final int HUE_FAR = claim("lumis:hue_far", 14);

    private LodTextureUnits() {
    }

    private static int claim(String name, int preferred) {
        int unit = LodUnits.claim(name, preferred);
        if (unit < 0) {
            Lumis.LOGGER.warn("No free LOD texture unit for {}; using {} (it may overlap another mod's sampler).", name,
                    preferred);
            return preferred;
        }
        return unit;
    }
}
