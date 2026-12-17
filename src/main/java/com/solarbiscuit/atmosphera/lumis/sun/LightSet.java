package com.solarbiscuit.atmosphera.lumis.sun;

import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;

/**
 * 0.15.10: the light options of one body, the sun's ("Sun" group) or the moon's ("Moon" group). Every reader takes
 * {@link #active()}: the sun's while it is above the horizon, the moon's below it, the same switch as
 * {@link SunModel}'s direction. The swap is invisible: everything it feeds is multiplied by {@link SunModel#strength},
 * which is 0 between 2 degrees below and 2 degrees above the horizon.
 * <p>
 * The moon has no shading strength of its own here: its strength ("Moonlight") is already in {@link SunModel#strength},
 * where the block glow in the mist reads it too, so {@link #shading()} is 1 at night.
 */
public final class LightSet {
    private static LightSet sun;
    private static LightSet moon;

    /** Null for the moon (see the class comment). */
    private final AtmosOption<Double> shading;
    private final AtmosOption<Double> boost;
    private final AtmosOption<Double> shadeDepth;
    private final AtmosOption<Double> shadeTint;
    private final AtmosOption<Double> entity;
    private final AtmosOption<Double> shadowStrength;
    private final AtmosOption<Double> shadowSoftness;
    private final AtmosOption<Double> shaftStrength;

    private LightSet(AtmosOption<Double> shading, AtmosOption<Double> boost, AtmosOption<Double> shadeDepth,
                     AtmosOption<Double> shadeTint, AtmosOption<Double> entity, AtmosOption<Double> shadowStrength,
                     AtmosOption<Double> shadowSoftness, AtmosOption<Double> shaftStrength) {
        this.shading = shading;
        this.boost = boost;
        this.shadeDepth = shadeDepth;
        this.shadeTint = shadeTint;
        this.entity = entity;
        this.shadowStrength = shadowStrength;
        this.shadowSoftness = shadowSoftness;
        this.shaftStrength = shaftStrength;
    }

    /** After {@code LumisConfig.register()}. */
    public static void init() {
        sun = new LightSet(LumisConfig.sunStrength, LumisConfig.sunBoost, LumisConfig.shadeDepth, LumisConfig.shadeTint,
                LumisConfig.entityStrength, LumisConfig.shadowStrength, LumisConfig.shadowSoftness,
                LumisConfig.shaftStrength);
        moon = new LightSet(null, LumisConfig.moonBoost, LumisConfig.moonShadeDepth, LumisConfig.moonShadeTint,
                LumisConfig.moonEntityStrength, LumisConfig.moonShadowStrength, LumisConfig.moonShadowSoftness,
                LumisConfig.moonShaftStrength);
    }

    /** The sun's options while the sun is up, the moon's while it is down (render thread, after SunModel.update). */
    public static LightSet active() {
        return SunModel.sunHeight >= 0f ? sun : moon;
    }

    /** How strong the shading is (the sun's "Sun shading strength"; 1 for the moon). */
    public float shading() {
        return shading == null ? 1f : shading.get().floatValue();
    }

    /** Extra brightness on faces turned to the light. */
    public float boost() {
        return boost.get().floatValue();
    }

    /** How dark faces turned away get, 0..1 (0.6 of it comes off their sky light). */
    public float shadeDepth() {
        return shadeDepth.get().floatValue();
    }

    /** How blue the shade is, 0..1. */
    public float shadeTint() {
        return shadeTint.get().floatValue();
    }

    /** How far the entity light turns towards the light, 0..1. */
    public float entity() {
        return entity.get().floatValue();
    }

    /** How much light a shadow takes away, 0..1. */
    public float shadowStrength() {
        return shadowStrength.get().floatValue();
    }

    /** How soft shadow edges get with the distance to the caster, 0..1. */
    public float shadowSoftness() {
        return shadowSoftness.get().floatValue();
    }

    /** How bright the light shafts in the air are, 0..2. */
    public float shaftStrength() {
        return shaftStrength.get().floatValue();
    }
}
