package com.solarbiscuit.atmosphera.lumis.glow;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.mesh.BitField;
import com.solarbiscuit.atmosphera.lib.mesh.BlockMeshHook;
import com.solarbiscuit.atmosphera.lib.mesh.MeshHooks;
import com.solarbiscuit.atmosphera.lib.mesh.VertexBits;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lib.state.AtmosState;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.Tags;
import net.minecraftforge.event.TagsUpdatedEvent;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 0.13.0 "Glow": glowing ores ({@code lumis:ore_glow}). Blocks tagged {@code forge:ores} (vanilla and every mod that
 * tags its ores: Mekanism, Powah, Silent's Gems...) plus the {@code glow.ore_blocks} list get one material bit while
 * Xenon meshes them; in the terrain shader the texels of such a block that stand out from the host stone (coloured
 * or bright specks) are lifted towards their own colour at full brightness, whatever the light there, so they show in
 * dark caves. Visual only: no light level, no gameplay change. The lens bloom gives them a halo.
 */
public final class OreGlow {
    public static AtmosFeature feature;
    private static BitField bit;
    /** Per block-state id: glows. Rebuilt on the render thread, read by mesh threads. */
    private static volatile boolean[] table = new boolean[0];
    private static List<? extends String> builtFor;

    private OreGlow() {
    }

    public static void register() {
        try {
            bit = VertexBits.material(Lumis.MOD_ID, "emissive", 1);
        } catch (IllegalStateException e) {
            Lumis.LOGGER.warn("[Lumis] Glowing ores are off: {}", e.getMessage());
            return;
        }
        feature = AtmosFeature.builder(Lumis.MOD_ID, "ore_glow")
                .uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.MESH_BITS)
                .switchedBy(LumisConfig.oreGlow)
                .register();
        int flag = bit.set(0, 1);
        MeshHooks.registerBlock(feature, new BlockMeshHook() {
            @Override
            public int materialBits(BlockState state, BlockPos pos, BlockAndTintGetter level) {
                boolean[] t = table;
                int id = Block.getId(state);
                return id >= 0 && id < t.length && t[id] ? flag : 0;
            }
        });
        int lit = ShaderSnippets.PASS_SOLID | ShaderSnippets.PASS_CUTOUT;
        // Order 60: after the sun shading (20), the light colour (25) and the wet sheen (30), so the glow is on top.
        ShaderSnippets.register(feature, ShaderHook.FRAG_PRE_FOG, lit, 60, GLSL.replace("ORE_GLOW_BIT", bit.glslMacro()));
        FrameUniforms.vec4("lumis_Glow", "x: ore glow strength, yzw: unused", out -> {
            out[0] = LumisConfig.oreGlowStrength.get().floatValue();
            out[1] = 0f;
            out[2] = 0f;
            out[3] = 0f;
        });
        MinecraftForge.EVENT_BUS.addListener((TagsUpdatedEvent e) -> {
            if (e.getUpdateCause() == TagsUpdatedEvent.UpdateCause.CLIENT_PACKET_RECEIVED) {
                rebuild("tags");
            }
        });
        // 0.14.0 (TA-17d): on a server the tags arrive later (the rebuild above); the login one only counts in
        // singleplayer, where the client already holds the integrated server's tags.
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingIn e) -> {
            if (net.minecraft.client.Minecraft.getInstance().hasSingleplayerServer()) {
                rebuild("login");
            }
        });
        AtmosState.addListener((state, tier) -> {
            if (!LumisConfig.oreGlowBlocks.get().equals(builtFor)) { // by content (0.18.0, B-019)
                rebuild("settings");
            }
        });
    }

    private static void rebuild(String when) {
        List<? extends String> extra = LumisConfig.oreGlowBlocks.get();
        builtFor = extra;
        Set<String> add = new HashSet<>();
        Set<String> addMods = new HashSet<>();
        Set<String> remove = new HashSet<>();
        Set<String> removeMods = new HashSet<>();
        for (String raw : extra) {
            String entry = raw.trim();
            boolean not = entry.startsWith("!");
            if (not) {
                entry = entry.substring(1).trim();
            }
            boolean mod = entry.endsWith(":*");
            String key = mod ? entry.substring(0, entry.length() - 2) : entry;
            (not ? (mod ? removeMods : remove) : (mod ? addMods : add)).add(key);
        }
        boolean[] next = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
        int blocks = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
            String name = id.toString();
            boolean glow = block.defaultBlockState().is(Tags.Blocks.ORES) || add.contains(name) || addMods.contains(id.getNamespace());
            if (remove.contains(name) || removeMods.contains(id.getNamespace())) {
                glow = false;
            }
            if (!glow) {
                continue;
            }
            blocks++;
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                int sid = Block.getId(state);
                if (sid >= 0 && sid < next.length) {
                    next[sid] = true;
                }
            }
        }
        boolean[] previous = table;
        table = next;
        Lumis.LOGGER.info("[Lumis] Glowing ores ({}): {} blocks", when, blocks);
        // 0.18.0 (B-019): no chunk rebuild while ores do not glow (turning them on rebuilds the chunks anyway).
        if (feature.isActive() && !java.util.Arrays.equals(previous, next)) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null && mc.levelRenderer != null) {
                mc.levelRenderer.allChanged();
            }
        }
    }

    /**
     * Fragment, before fog: the texel's own colour against its block's: specks that are coloured (saturation) or bright
     * glow; the grey host stone does not. diffuseColor already holds texture x vertex light x the other features.
     */
    private static final String GLSL = """
                if (ORE_GLOW_BIT(v_AtmosMaterialBits) != 0u && lumis_Glow.x > 0.0) {
                    vec3 lumisOre = texture(u_BlockTex, v_TexCoord, v_MaterialMipBias).rgb;
                    float lumisHi = max(lumisOre.r, max(lumisOre.g, lumisOre.b));
                    float lumisLo = min(lumisOre.r, min(lumisOre.g, lumisOre.b));
                    float lumisSat = (lumisHi - lumisLo) / max(lumisHi, 1e-3);
                    float lumisSpeck = max(smoothstep(0.2, 0.5, lumisSat) * smoothstep(0.25, 0.6, lumisHi),
                            smoothstep(0.78, 0.95, lumisHi) * 0.6);
                    // A soft glow: 0.45 of the speck's own colour at full brightness, never darker than it is lit.
                    vec3 lumisGlow = lumisOre * (0.45 * lumisSpeck * lumis_Glow.x);
                    diffuseColor.rgb = max(diffuseColor.rgb, diffuseColor.rgb * (1.0 - lumisSpeck) + lumisGlow);
                }
            """;
}
