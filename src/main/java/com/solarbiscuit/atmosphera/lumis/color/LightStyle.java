package com.solarbiscuit.atmosphera.lumis.color;

import java.util.HashMap;
import java.util.Map;

/**
 * The look of colored block light (0.20.0, {@code colored_light.style}): what each light source's color becomes before it goes into the color
 * volumes, so terrain, distant LODs, entities, particles, the glow in the air and the lens all take the same one. Colors are tints relative to a torch,
 * as in {@link EmitterColors}, and always end at luminance 1: a style changes hues, never how bright the light is. Resource packs' colors are left alone.
 */
public enum LightStyle {
    /** By temperature: embers are deeper than candles, candles than torches, lamps are near white, and dyes and gems stay soft. */
    NATURAL("Natural", 0.80f, 0.55f),
    /** The colors of 0.5 to 0.19, unchanged. */
    VIVID("Vivid", 1f, 1f),
    /** Amber fires and saturated color, as in a painted dungeon. */
    FANTASY("Fantasy", 1.35f, 1.45f);

    private final String label;
    /** How much of the color of warm and of all other lights stays (chroma). */
    private final float warm;
    private final float other;
    private final Map<String, float[]> own = new HashMap<>();

    LightStyle(String label, float warm, float other) {
        this.label = label;
        this.warm = warm;
        this.other = other;
    }

    static {
        NATURAL.put(1.12f, 0.96f, 0.80f, "candle");
        NATURAL.put(1.10f, 0.97f, 0.82f, "campfire", "fire");
        NATURAL.put(1.60f, 0.58f, 0.24f, "redstone_torch");
        NATURAL.put(1.48f, 0.72f, 0.30f, "lava", "lava_cauldron", "magma_block");
        NATURAL.put(0.62f, 0.95f, 1.22f, "soul_torch");
        NATURAL.put(1.08f, 1.00f, 0.80f, "glowstone");
        NATURAL.put(1.12f, 0.96f, 0.80f, "shroomlight");
        NATURAL.put(0.98f, 1.00f, 1.02f, "redstone_lamp");
        NATURAL.put(0.86f, 1.02f, 1.18f, "sea_lantern", "beacon", "conduit");
        NATURAL.put(0.94f, 1.00f, 1.10f, "end_rod");
        FANTASY.put(1.28f, 0.95f, 0.45f, "flame", "torch", "campfire", "fire");
        FANTASY.put(1.34f, 0.88f, 0.58f, "candle");
        FANTASY.put(1.95f, 0.26f, 0.22f, "redstone_torch");
        FANTASY.put(1.70f, 0.58f, 0.14f, "lava", "lava_cauldron", "magma_block");
        FANTASY.put(0.12f, 0.88f, 1.75f, "soul_torch");
        FANTASY.put(1.34f, 1.05f, 0.25f, "glowstone");
        FANTASY.put(1.45f, 0.80f, 0.35f, "redstone_lamp");
        FANTASY.put(0.25f, 1.12f, 1.55f, "sea_lantern", "conduit");
        FANTASY.put(0.55f, 1.05f, 1.45f, "beacon");
        FANTASY.put(1.00f, 0.80f, 1.60f, "end_rod");
    }

    private void put(float r, float g, float b, String... keys) {
        for (String key : keys) {
            own.put(key, new float[]{r, g, b});
        }
    }

    /**
     * @param rgb the source's color
     * @param key what it is: a vanilla light's name, "flame" or "candle", or "" for a color of another origin (dye, gem, texture)
     */
    float[] apply(float[] rgb, String key) {
        if (this == VIVID) {
            return rgb;
        }
        float[] mine = own.get(key);
        if (mine != null) {
            return mine;
        }
        float l = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2];
        if (l < 1e-4f) {
            return rgb;
        }
        float k = rgb[0] > rgb[2] && rgb[1] > rgb[2] ? warm : other;
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            out[i] = Math.max(0f, 1f + (rgb[i] / l - 1f) * k);
        }
        return out;
    }

    @Override
    public String toString() {
        return label;
    }
}
