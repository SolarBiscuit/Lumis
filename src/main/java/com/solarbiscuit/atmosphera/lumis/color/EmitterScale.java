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
 * 0.13.0: per-block scale on how much light colour and glow an emitter gives ({@code colored_light.emitter_scale},
 * default {@code botania:*=0.75}): the emitter's level in Lumis's colour volume and glow mist is scaled, the game's own
 * light level is not. Cached per block; rebuilt when the option changes. 0.13.4: any thread (NeoVoxy's mesh threads
 * ask for the distant colour volume, which ignored the scale before): the rules and their cache are one immutable
 * snapshot, replaced when the option changes.
 */
final class EmitterScale {
    private record Rules(List<? extends String> option, Map<String, Float> exact, Map<String, Float> mods,
                         Map<Block, Float> cache) {
    }

    private static volatile Rules rules;

    private EmitterScale() {
    }

    /** The level this emitter counts with: its light level scaled (at least 1 while it gives light). */
    static int level(BlockState state, int level) {
        float s = of(state.getBlock());
        if (s == 1f || level <= 0) {
            return level;
        }
        return Math.max(1, Math.min(15, Math.round(level * s)));
    }

    private static float of(Block block) {
        List<? extends String> option = LumisConfig.emitterScale.get();
        Rules r = rules;
        if (r == null || option != r.option()) {
            boolean changed = r != null;
            r = parse(option);
            rules = r;
            if (changed) {
                // Emitters already indexed keep their old level until rescanned: rebuild the colour volumes.
                ColoredLight.recolour();
            }
        }
        Float cached = r.cache().get(block);
        if (cached != null) {
            return cached;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        Float s = r.exact().get(id.toString());
        if (s == null) {
            s = r.mods().getOrDefault(id.getNamespace(), 1f);
        }
        r.cache().put(block, s);
        return s;
    }

    private static Rules parse(List<? extends String> option) {
        Map<String, Float> exact = new HashMap<>();
        Map<String, Float> mods = new HashMap<>();
        for (String entry : option) {
            int eq = entry.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = entry.substring(0, eq).trim();
            try {
                float value = Math.max(0f, Math.min(2f, Float.parseFloat(entry.substring(eq + 1).trim())));
                if (key.endsWith(":*")) {
                    mods.put(key.substring(0, key.length() - 2), value);
                } else {
                    exact.put(key, value);
                }
            } catch (NumberFormatException e) {
                Lumis.LOGGER.warn("[Lumis] emitter_scale: not a number in \"{}\"", entry);
            }
        }
        return new Rules(option, Map.copyOf(exact), Map.copyOf(mods), new java.util.concurrent.ConcurrentHashMap<>());
    }
}
