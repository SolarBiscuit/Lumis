package com.solarbiscuit.atmosphera.lumis.color;

import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 0.13.0: per-block scale on how much light colour and glow an emitter gives ({@code colored_light.emitter_scale}):
 * the emitter's level in Lumis's colour volume and glow mist is scaled, the game's own light level is not.
 * 0.14.0: an id may hold one {@code *} in its path ({@code silentgems:*_glowrose}); exact ids win over patterns,
 * patterns over a whole mod. The option is checked once a frame ({@link #refresh}, TA-14.1), not on every lookup.
 */
final class EmitterScale {
    private record Glob(String namespace, String prefix, String suffix, float value) {
        boolean matches(ResourceLocation id) {
            String path = id.getPath();
            return namespace.equals(id.getNamespace()) && path.length() >= prefix.length() + suffix.length()
                    && path.startsWith(prefix) && path.endsWith(suffix);
        }
    }

    private record Rules(List<? extends String> option, Map<String, Float> exact, List<Glob> globs,
                         Map<String, Float> mods, Map<Block, Float> cache) {
    }

    private static volatile Rules rules;

    private EmitterScale() {
    }

    static int level(BlockState state, int level) {
        float s = of(state.getBlock());
        if (s == 1f || level <= 0) {
            return level;
        }
        // 0.18.0 (A-008): a scale of 0 means no color at all (it left level 1).
        return s <= 0f ? 0 : Math.max(1, Math.min(15, Math.round(level * s)));
    }

    /** Render thread, once a frame: a changed option rebuilds the colour volumes. */
    static void refresh() {
        List<? extends String> option = LumisConfig.emitterScale.get();
        Rules r = rules;
        if (r == null || option != r.option()) {
            rules = parse(option);
            if (r != null) {
                ColoredLight.recolour();
            }
        }
    }

    private static float of(Block block) {
        Rules r = rules;
        if (r == null) {
            r = parse(LumisConfig.emitterScale.get());
            rules = r;
        }
        Float cached = r.cache().get(block);
        if (cached != null) {
            return cached;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        Float s = r.exact().get(id.toString());
        if (s == null) {
            for (Glob g : r.globs()) {
                if (g.matches(id)) {
                    s = g.value();
                    break;
                }
            }
        }
        if (s == null) {
            s = r.mods().getOrDefault(id.getNamespace(), 1f);
        }
        r.cache().put(block, s);
        return s;
    }

    private static Rules parse(List<? extends String> option) {
        Map<String, Float> exact = new HashMap<>();
        List<Glob> globs = new java.util.ArrayList<>();
        Map<String, Float> mods = new HashMap<>();
        for (String entry : option) {
            int eq = entry.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = entry.substring(0, eq).trim();
            try {
                float parsed = Float.parseFloat(entry.substring(eq + 1).trim());
                if (Float.isNaN(parsed)) {
                    throw new NumberFormatException("NaN"); // parses, but is no scale (0.18.0)
                }
                float value = Math.max(0f, Math.min(2f, parsed));
                int colon = key.indexOf(':');
                int star = key.indexOf('*');
                if (key.endsWith(":*")) {
                    mods.put(key.substring(0, key.length() - 2), value);
                } else if (colon > 0 && star > colon && key.indexOf('*', star + 1) < 0) {
                    globs.add(new Glob(key.substring(0, colon), key.substring(colon + 1, star), key.substring(star + 1), value));
                } else {
                    exact.put(key, value);
                }
            } catch (NumberFormatException e) {
                Lumis.LOGGER.warn("[Lumis] emitter_scale: not a number in \"{}\"", entry);
            }
        }
        return new Rules(option, Map.copyOf(exact), List.copyOf(globs), Map.copyOf(mods),
                new java.util.concurrent.ConcurrentHashMap<>());
    }
}
