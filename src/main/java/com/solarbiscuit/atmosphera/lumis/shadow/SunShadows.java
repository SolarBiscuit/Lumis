package com.solarbiscuit.atmosphera.lumis.shadow;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.TerrainSamplers;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import com.solarbiscuit.atmosphera.lumis.lightmap.DimensionProfiles;
import com.solarbiscuit.atmosphera.lumis.lightmap.LightmapGrader;
import com.solarbiscuit.atmosphera.lumis.sun.LightSet;
import com.solarbiscuit.atmosphera.lumis.sun.SunModel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Lumis 0.2 sun shadows ({@code lumis:sun_shadows}): the heightfield, the horizon map built from it, the terrain
 * shader contract ({@code atmos_sunVisibility}) and the entity shadow. Render thread.
 */
public final class SunShadows {
    public static AtmosFeature feature;

    public enum Quality {
        /** 256-block window (shadows to about 110 blocks), rebuilt at most 10 times a second while the sun moves. */
        LOW(256, 100_000_000L),
        /** 512-block window (about 240 blocks), 20 rebuilds a second. */
        MEDIUM(512, 50_000_000L),
        /** 1024-block window (about 490 blocks), 30 rebuilds a second. */
        HIGH(1024, 33_000_000L);

        final int size;
        final long interval;

        Quality(int size, long interval) {
            this.size = size;
            this.interval = interval;
        }
    }

    private static boolean running;
    private static ClientLevel farLevel;
    /** 0.13.8: options the per-entity path reads, taken once per frame in {@link #update} (were read per entity). */
    private static boolean entityShadows;
    private static float sunStrength;
    private static float shadeDepth;
    private static float softness;
    private static float strength;

    private SunShadows() {
    }

    public static void register() {
        // 0.13.2: leaving a level drops the references to it (they kept the old world in memory at the title screen).
        com.solarbiscuit.atmosphera.lib.client.AtmosClient.onLeaveLevel(() -> {
            farLevel = null;
            com.solarbiscuit.atmosphera.lumis.lightmap.DimensionProfiles.forgetLevel();
            // 0.13.4: the occupancy volume held the left level, and the distant heights their tiles and textures.
            OccupancyVolume.leaveLevel();
            if (!Lumis.stopping) {
                FarShadows.clear();
                // 0.18.0: and the near map (its textures stayed allocated at the title screen).
                HorizonMap.release();
                ColumnField.stop(SunShadows.class);
            }
            running = false;
        });
        feature = AtmosFeature.builder(Lumis.MOD_ID, "sun_shadows")
                .provides(Capability.SUN_SHADOWS)
                .uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.FACE_NORMAL)
                .switchedBy(LumisConfig.shadows)
                .enabledWhen(() -> LumisConfig.shadows.enabled().get() && LumisConfig.sunShading.enabled().get())
                .requiresGl(4, 6)
                .register();
        // 0.11.0: sunflecks under leaves read the column field's leaf flag.
        com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader.requireInTerrain(feature);
        TerrainSamplers.register(feature, "lumis_Horizon", HorizonMap::texture);
        // 0.10.0: distant shadows from NeoVoxy's LOD column tops, past the near window (a requested unit).
        TerrainSamplers.request(feature, "lumis_FarShadow", org.lwjgl.opengl.GL11C.GL_TEXTURE_2D,
                TerrainSamplers.Stage.FRAGMENT, 30, FarShadows::texture);
        FarShadows.register();
        ShaderSnippets.register(feature, ShaderHook.FRAG_DECL, ShaderSnippets.PASS_ALL, 5, ShadowGlsl.FRAG_DECL);

        FrameUniforms.vec4("lumis_ShadowWin", "xy: camera minus shadow window centre (x, z), z: window size, w: minY", out -> {
            Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            out[0] = (float) (camera.x - HorizonMap.centreX);
            out[1] = (float) (camera.z - HorizonMap.centreZ);
            out[2] = Math.max(16, ColumnField.size());
            out[3] = ColumnField.minY();
        });
        FrameUniforms.vec4("lumis_ShadowSun", "xy: horizontal direction to the sun, z: tan(elevation), w: penumbra per block", out -> {
            out[0] = HorizonMap.dirX;
            out[1] = HorizonMap.dirZ;
            out[2] = HorizonMap.tan;
            out[3] = 0.04f * LightSet.active().shadowSoftness(); // 0.15.10: the sun's or the moon's
        });
        FrameUniforms.vec4("lumis_FarShadowWin", "xy: camera minus far shadow window centre (x, z), z: window size (blocks), w: 1 / cell size", out -> {
            Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            out[0] = (float) (camera.x - FarShadows.windowCentreX);
            out[1] = (float) (camera.z - FarShadows.windowCentreZ);
            out[2] = FarShadows.N * FarShadows.CELL;
            out[3] = 1f / FarShadows.CELL;
        });
        FrameUniforms.vec4("lumis_FarShadowSun", "xy: horizontal direction to the sun, z: tan(elevation), w: strength (0 = off)", out -> {
            out[0] = FarShadows.dirX;
            out[1] = FarShadows.dirZ;
            out[2] = FarShadows.tan;
            float strength = running && FarShadows.texture() != 0 ? LightSet.active().shadowStrength() : 0f; // 0 allowed (0.18.0, B-021)
            // Negative: the debug view (0.10.4) draws the raw distant visibility on LODs.
            out[3] = LumisConfig.lodShadowDebug.get() && running && FarShadows.texture() != 0
                    ? -Math.max(0.01f, strength) : strength;
        });
        FrameUniforms.vec4("lumis_ShadowMix", "x: shadow strength (0 = none), y: fade length at the window edge, z: tan(elevation) now, w: sunflecks under leaves", out -> {
            out[0] = running && HorizonMap.valid ? LightSet.active().shadowStrength() : 0f;
            out[1] = 32f;
            out[2] = HorizonMap.sameDirection ? HorizonMap.tanNow : HorizonMap.tan;
            out[3] = LumisConfig.leafDapple.get().floatValue();
        });

    }

    /** Sun shadows are running and the horizon map is built (light shafts can march it). */
    public static boolean ready() {
        return running && HorizonMap.valid;
    }

    /** Half the heightfield window in blocks. */
    public static int windowRadius() {
        return ColumnField.size() / 2;
    }

    /** Once per frame, after {@link SunModel#update}. */
    public static void update(Minecraft mc) {
        ClientLevel level = mc.level;
        boolean want = level != null && feature.isActive() && level.dimensionType().hasSkyLight()
                && !com.solarbiscuit.atmosphera.lib.client.AtmosClient.leaving(level);
        if (want) {
            DimensionProfiles.Profile profile = DimensionProfiles.get(level);
            want = profile.sun() && profile.shadows();
        }
        if (level != farLevel) {
            // Heights belong to one world and dimension.
            FarShadows.clear();
            farLevel = level;
        }
        if (!want) {
            if (running) {
                running = false;
                HorizonMap.release();
                ColumnField.stop(SunShadows.class);
            }
            FarShadows.update(false, 0f, 0f, 0f);
            return;
        }
        running = true;
        entityShadows = LumisConfig.entityShadows.get();
        // 0.15.10: the sun's options by day, the moon's at night (after SunModel.update this frame).
        LightSet light = LightSet.active();
        sunStrength = light.shading();
        shadeDepth = light.shadeDepth();
        softness = light.shadowSoftness();
        strength = light.shadowStrength();
        // The heightfield is the lib's column field since Lumis 0.7.0 (lib 0.5.0): shared with Torrente and Gale.
        ColumnField.use(SunShadows.class, level, LumisConfig.shadowQuality.get().size);
        HorizonMap.update(SunModel.dirX, SunModel.dirY, SunModel.dirZ, LumisConfig.shadowQuality.get().interval);
        FarShadows.update(LumisConfig.lodShadows.get() && LumisConfig.shadowQuality.get() != Quality.LOW,
                SunModel.dirX, SunModel.dirY, SunModel.dirZ);
    }

    /**
     * Entities: lowers the sky-light part of the packed light where the entity stands in a sun shadow, by the amount
     * terrain in shadow loses. Runs after CheapLighting, Belt Slot and RatOpt (priority 1500), so only the sky field
     * is touched.
     */
    public static int entityLight(Entity entity, float partial, int packed) {
        // 0.18.0 (B-014): not an entity of another level (a mod's preview world): these are this world's heights.
        if (!running || !HorizonMap.valid || !entityShadows || SunModel.strength <= 0f || entity.level() != farLevel) {
            return packed;
        }
        int skyUv = (packed >>> 16) & 0xFFFF;
        if (skyUv == 0) {
            return packed;
        }
        // entity.getPosition(partial) without the Vec3 (this runs per entity per frame).
        double x = Mth.lerp(partial, entity.xo, entity.getX());
        double y = Mth.lerp(partial, entity.yo, entity.getY());
        double z = Mth.lerp(partial, entity.zo, entity.getZ());
        float vis = visibility(x, y + entity.getBbHeight() * 0.6, z);
        if (vis >= 0.999f) {
            return packed;
        }
        float sun = SunModel.strength * sunStrength;
        float loss = 0.6f * shadeDepth * (1f - vis) * sun;
        int blockUv = packed & 0xFFFF;
        // Entity shaders fetch whole light levels (texelFetch(UV2 / 16)), so round to one.
        int sky = Math.round(LightmapGrader.shadowedSky(blockUv / 16f, skyUv / 16f, loss));
        return blockUv | (sky * 16) << 16;
    }

    /** CPU version of {@code atmos_sunVisibility}, marching the heightfield (an entity's centre, not a surface). */
    static float visibility(double x, double y, double z) {
        int half = ColumnField.size() / 2;
        double rx = x - HorizonMap.centreX;
        double rz = z - HorizonMap.centreZ;
        double edge = half - 16 - Math.max(Math.abs(rx), Math.abs(rz));
        if (edge <= 0) {
            return 1f;
        }
        int ix = Mth.floor(x);
        int iz = Mth.floor(z);
        int own = ColumnField.casterRaw(ix, iz);
        float vis;
        if (own != 0 && y + 0.25 < ColumnField.top(own)) {
            vis = 0f;
        } else {
            // The march reads the heightfield directly, so it can use the sun as it is now.
            float tan = HorizonMap.sameDirection ? HorizonMap.tanNow : HorizonMap.tan;
            float dx = HorizonMap.dirX;
            float dz = HorizonMap.dirZ;
            float maxTop = ColumnField.maxTop();
            double room = maxTop - y + 2.0;
            if (room <= 0) {
                return 1f;
            }
            int steps = (int) Math.min(128, Math.ceil(room / tan + 1));
            float best = -1e4f;
            int bestT = 0;
            for (int t = 1; t <= steps; t++) {
                int raw = ColumnField.casterRaw(Mth.floor(ix + 0.5 + t * dx), Mth.floor(iz + 0.5 + t * dz));
                if (raw != 0) {
                    float s = ColumnField.top(raw) - (t - 0.5f) * tan;
                    if (s > best) {
                        best = s;
                        bestT = t;
                    }
                }
                // 0.13.8: no later column can beat the best (each is at most maxTop - (t' - 0.5) tan with t' > t,
                // and best only moves on a strictly higher value), so the result is the same as the full march.
                if (tan > 0f && best >= maxTop - (t + 0.5f) * tan) {
                    break;
                }
            }
            double along = (x - ix - 0.5) * dx + (z - iz - 0.5) * dz;
            double s = best + along * tan;
            float penumbra = 0.04f + bestT * 0.04f * softness;
            vis = (float) Mth.clamp((y - s) / penumbra + 0.5, 0.0, 1.0);
        }
        float fade = (float) Math.min(1.0, edge / 32.0) * strength;
        return 1f - (1f - vis) * fade;
    }
}
