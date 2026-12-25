package com.solarbiscuit.atmosphera.lumis.color;

import static com.solarbiscuit.atmosphera.lib.util.AtmosMath.smoothstep;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.TerrainSamplers;
import com.solarbiscuit.atmosphera.lumis.util.LodTextureUnits;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraft.client.renderer.MultiBufferSource;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;

/**
 * Lumis 0.4 coloured block light ({@code lumis:colored_light}). Light propagation stays vanilla's (or Solix's): only
 * the colour of block light changes, per block, from the emitters that light it. Pieces:
 * <ul>
 *   <li>{@link EmitterColors}: the colour of each light-emitting state (table, id rules, sprite);</li>
 *   <li>{@link EmitterIndex}: the emitters of the loaded sections;</li>
 *   <li>{@link HueVolume}: the colour of the light per block around the camera, a 3D texture computed on a worker;</li>
 *   <li>{@link HueGlsl}: one filtered fetch per terrain pixel, tinting its block-lit share.</li>
 * </ul>
 * Nothing is written into chunk meshes, so it adds no meshing work and needs no chunk rebuilds (CheapLighting's
 * re-meshing is unaffected), and colours update as soon as a section's light changes. Render thread.
 */
public final class ColoredLight {
    public static AtmosFeature feature;

    public enum Quality {
        /** 64 blocks wide and high around the camera (1 MB). */
        LOW(64, 64),
        /** 128 wide and high (8 MB). */
        MEDIUM(128, 128),
        /** 256 wide, 128 high (32 MB). */
        HIGH(256, 128);

        final int xz;
        final int y;

        Quality(int xz, int y) {
            this.xz = xz;
            this.y = y;
        }
    }

    private static final EmitterIndex.Listener CHANGED = HueVolume::markAround;
    /** Volatile (0.13.2): read by light-update callbacks that may come from another thread. */
    private static volatile boolean running;
    private static ClientLevel runningLevel;
    /**
     * 0.13.2: block-light changes reported off the render thread (a light-engine replacement running its own workers),
     * handed to the render thread instead of writing the colour volume's dirty set from another thread.
     */
    private static final Object OFF_THREAD_LOCK = new Object();
    /**
     * 0.14.0 (TA-14.3): pairs of (section key, 1 = with neighbours), under {@link #OFF_THREAD_LOCK}; swapped with the
     * spare list when drained, so a light change allocates nothing (it was one long[] each).
     */
    private static it.unimi.dsi.fastutil.longs.LongArrayList offThreadLight = new it.unimi.dsi.fastutil.longs.LongArrayList();
    private static it.unimi.dsi.fastutil.longs.LongArrayList offThreadSpare = new it.unimi.dsi.fastutil.longs.LongArrayList();
    /** 0.13.2: distant emitters that got their colour late (see {@link EmitterColors#drainDeferred}). */
    private static boolean farRecolourDue;
    private static long farRecolourQuietAt;
    /** 0.13.5: the "collect distant light emitters" rebuild waits until every emitter is coloured (IT-6). */
    private static boolean farCollectPending;
    /** 0.13.5: late-recolour rebuilds in this level (at most {@link #MAX_RECOLOURS}, 60 s apart). */
    private static int farRecolours;
    private static final int MAX_RECOLOURS = 3;
    private static final long RECOLOUR_GAP_NS = 60_000_000_000L;
    private static final long PREWARM_BUDGET_NS = 2_000_000L;
    /** 0.9.0: light colours changed (a resource reload with other pack colours): recolour on the next frame. */
    private static volatile boolean recolourPending;

    private ColoredLight() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Lumis.MOD_ID, "colored_light")
                .provides(Capability.COLORED_LIGHT)
                .uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.FACE_NORMAL)
                .switchedBy(LumisConfig.coloredLight)
                .register();
        TerrainSamplers.register(feature, "lumis_Hue", GL12C.GL_TEXTURE_3D, HueVolume::texture);
        // 0.8.1: the darkness of dark light (0 until a black lantern is seen; an unset sampler reads 0).
        // A requested unit (16 and up): register() holds only two samplers, lumis_Horizon and lumis_Hue.
        TerrainSamplers.request(feature, "lumis_HueDim", GL12C.GL_TEXTURE_3D, TerrainSamplers.Stage.FRAGMENT, 50,
                HueVolume::dimTexture);
        // 0.9.0: the far volume (NeoVoxy's emitter reports, 16-block cells) on Xenon terrain too, beyond the near one.
        TerrainSamplers.request(feature, "lumis_HueFarTex", GL12C.GL_TEXTURE_3D, TerrainSamplers.Stage.FRAGMENT, 40,
                () -> running && FarHue.allocated() ? FarHue.texture() : 0);
        // All passes: solid, cutout and translucent (water, glass, ice).
        int all = ShaderSnippets.PASS_ALL;
        ShaderSnippets.register(feature, ShaderHook.VERT_DECL, all, 25, HueGlsl.VERT_DECL);
        ShaderSnippets.register(feature, ShaderHook.VERT_POST_LIGHT, all, 25, HueGlsl.VERT_POST_LIGHT);
        ShaderSnippets.register(feature, ShaderHook.FRAG_DECL, all, 25, HueGlsl.FRAG_DECL);
        ShaderSnippets.register(feature, ShaderHook.FRAG_PRE_FOG, all, 25, HueGlsl.FRAG_PRE_FOG);
        ShaderSnippets.register(feature, ShaderHook.LOD_DECL, all, 25, HueGlsl.LOD_DECL);
        ShaderSnippets.register(feature, ShaderHook.LOD_FRAGMENT, all, 25, HueGlsl.LOD_FRAGMENT);
        FrameUniforms.vec4("lumis_HueMix", "x: 1 / volume width, y: 1 / volume height, z: strength (0 = off), w: saturation", out -> {
            boolean on = running && HueVolume.allocated();
            out[0] = 1f / Math.max(16, HueVolume.sizeXZ());
            out[1] = 1f / Math.max(16, HueVolume.sizeY());
            out[2] = on ? LumisConfig.colorStrength.get().floatValue() : 0f;
            out[3] = LumisConfig.colorSaturation.get().floatValue();
        });
        for (int i = 0; i < DynamicHue.MAX; i++) {
            int n = i;
            FrameUniforms.vec4("lumis_Dyn" + i, "dynamic light " + i + ": xyz camera-relative position, w: luminance * 65536 + Co byte * 256 + Cg byte (0 = none)", out -> {
                boolean on = running && n < DynamicHue.count;
                Vec3 cam = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
                out[0] = on ? (float) (DynamicHue.X[n] - cam.x) : 0f;
                out[1] = on ? (float) (DynamicHue.Y[n] - cam.y) : 0f;
                out[2] = on ? (float) (DynamicHue.Z[n] - cam.z) : 0f;
                out[3] = on ? DynamicHue.packW(n) : 0f;
            });
        }

        FrameUniforms.vec4("lumis_HueFar", "x: 1 / far volume width (blocks), y: 1 / its height, z: 1 while it runs, w: dark light strength (0.8.1)", out -> {
            out[0] = 1f / (FarHue.CELL * FarHue.NXZ);
            out[1] = 1f / (FarHue.CELL * FarHue.NY);
            out[2] = running && FarHue.allocated() ? 1f : 0f;
            // 0.18.0 (A-011): 0 until the darkness texture exists, so the shaders skip its fetch.
            out[3] = LumisConfig.colorDarkOn.get() && HueVolume.dimTexture() != 0
                    ? LumisConfig.colorDark.get().floatValue() : 0f;
        });
        // 0.14.0 (R-4): the colour fades where a light runs out (x: strength, y: level from which the colour is full).
        FrameUniforms.vec4("lumis_HueEdge", "x: edge fade strength (0 = off), y: light level with full color, z: firelight flicker (0 = off; 0.20.0)", out -> {
            out[0] = cfgEdge;
            out[1] = EDGE_FULL_LEVEL;
            out[2] = cfgFlicker;
            out[3] = 0f;
        });
        FarHue.register();
        com.solarbiscuit.atmosphera.lib.compat.voxy.VoxyBridge.addBeforeLodDraw(ColoredLight::bindForLods);

        MinecraftForge.EVENT_BUS.addListener(ColoredLight::onChunkLoad);
        MinecraftForge.EVENT_BUS.addListener(ColoredLight::onChunkUnload);
        MinecraftForge.EVENT_BUS.addListener(ColoredLight::onLogin);
        // 0.13.2: leaving a level drops it at once (the volumes and the last entity held it until the next world).
        com.solarbiscuit.atmosphera.lib.client.AtmosClient.onLeaveLevel(ColoredLight::leaveLevel);
        // 0.9.0: light colours from resource packs (assets/lumis/light_colors/*.json).
        net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get().getModEventBus().addListener(
                (net.minecraftforge.client.event.RegisterClientReloadListenersEvent e) -> e.registerReloadListener(new PackColors()));
    }

    /** True while the light colour volume runs and holds colour somewhere (the shaft march's block glow). */
    public static boolean glowAvailable() {
        return running && HueVolume.allocated() && HueVolume.nonZeroCount() > 0;
    }

    /** The light colour volume (3D texture), for the shaft march. */
    public static int glowTexture() {
        return HueVolume.texture();
    }

    /** The darkness volume of dark light (3D, R8; 0 while none has been seen), for the shaft march (0.8.1). */
    public static int glowDimTexture() {
        return HueVolume.dimTexture();
    }

    /** How far from the camera the volume reaches with full colour, in blocks. */
    public static float glowReach() {
        return Math.max(0f, HueVolume.sizeXZ() * 0.5f - 12f);
    }

    /** Once per frame (render tick start). */
    public static void update(Minecraft mc) {
        ClientLevel level = mc.level;
        // 0.13.5 (IT-7): not while the client is leaving this level (it still renders it for a frame or two).
        boolean want = level != null && feature.isActive()
                && !com.solarbiscuit.atmosphera.lumis.util.LodRebuilds.leaving(level);
        cfgStrength = LumisConfig.colorStrength.get().floatValue();
        cfgSaturation = LumisConfig.colorSaturation.get().floatValue();
        cfgDark = LumisConfig.colorDarkOn.get() ? LumisConfig.colorDark.get().floatValue() : 0f;
        cfgParticles = LumisConfig.colorParticles.get();
        cfgEdge = LumisConfig.colorEdgeFade.get().floatValue();
        // 0.14.0 (TA-14.1): the emitter scale option is checked here, once a frame, not on every emitter lookup.
        EmitterScale.refresh();
        // 0.13.8: the sky's darkening (time, rain, thunder) once per frame; it was computed per tinted vertex group.
        skyDarken = level != null ? level.getSkyDarken(1f) : 1f;
        ParticleTint.newFrame(++frames);
        cfgFlicker = LumisConfig.colorFlicker.get().floatValue();
        if (LumisConfig.colorStyle.get() != EmitterColors.style()) {
            EmitterColors.style(LumisConfig.colorStyle.get());
            recolourPending = true;
        }
        boolean recolour = recolourPending;
        if (recolour) {
            recolourPending = false;
            // Block-state colours are cached; drop them, then restart so every section and LOD reports again.
            EmitterColors.reset();
        }
        if (!want || level != runningLevel || recolour) {
            if (running) {
                running = false;
                runningLevel = null;
                HueVolume.release();
                EmitterIndex.clear();
                FarHue.setWanted(false);
                FarHue.release();
                FarHue.clear();
            }
            if (!want) {
                // 0.14.0 (TA-11.4): take back jobs still on the workers; frees the pools after leaving a level.
                HueVolume.idle();
                return;
            }
        }
        Quality quality = LumisConfig.colorQuality.get();
        HueVolume.ensure(quality.xz, quality.y);
        TintedBuffers.newFrame();
        if (!running) {
            running = true;
            runningLevel = level;
            // Chunks loaded before the feature started never sent a load event to us: queue them now. Centred on the
            // player, not the camera: on the first frame in a world the camera has not been placed yet (it is still at
            // the origin, or where the last world left it), and a loading screen can hold that first frame back for
            // seconds while every nearby chunk arrives. Centred on the camera, a rejoined world's lights stayed
            // uncoloured until a block change rescanned their section (fixed in 0.5.10). The radius covers the largest
            // server view distance (32) plus the client cache's margin; absent chunks are a cheap lookup.
            double px;
            double pz;
            if (mc.player != null) {
                px = mc.player.getX();
                pz = mc.player.getZ();
            } else {
                Vec3 camPos = mc.gameRenderer.getMainCamera().getPosition();
                px = camPos.x;
                pz = camPos.z;
            }
            int cx = SectionPos.blockToSectionCoord(Mth.floor(px));
            int cz = SectionPos.blockToSectionCoord(Mth.floor(pz));
            int r = Math.max(mc.options.getEffectiveRenderDistance(), 32) + 3;
            int queued = 0;
            for (int z = cz - r; z <= cz + r; z++) {
                for (int x = cx - r; x <= cx + r; x++) {
                    LevelChunk chunk = level.getChunkSource().getChunk(x, z, false);
                    if (chunk != null) {
                        EmitterIndex.onChunkLoad(chunk);
                        queued++;
                    }
                }
            }
            HueVolume.logOnce("on, " + HueVolume.describe() + ", " + queued + " loaded chunks queued for emitter scans");
            farRecolours = 0;
            farRecolourDue = false;
            if (FarHue.available()) {
                // NeoVoxy reports emitters while it builds LOD meshes: rebuild them once so every section reports.
                // 0.13.5: once every light-emitting state is coloured (below), so no section reports one neutral.
                // 0.18.1 (AP-7): NeoVoxy joins its mesh workers after leaveLevel's clear, so a last report of the old
                // level could wait in the queue and tint this one. Forget it before the new sections report.
                FarHue.clear();
                FarHue.setWanted(true);
                FarHue.ensure();
                farCollectPending = true;
            } else {
                HueVolume.logOnce("distant LODs uncoloured (needs NeoVoxy 1.43.7+ with its LOD extension API)");
            }
        }
        if (FarHue.allocated()) {
            FarHue.update(Mth.floor(mc.gameRenderer.getMainCamera().getPosition().x),
                    Mth.floor(mc.gameRenderer.getMainCamera().getPosition().y),
                    Mth.floor(mc.gameRenderer.getMainCamera().getPosition().z));
        }
        EmitterIndex.drain(level, CHANGED);
        it.unimi.dsi.fastutil.longs.LongArrayList light;
        synchronized (OFF_THREAD_LOCK) {
            light = offThreadLight;
            offThreadLight = offThreadSpare;
            offThreadSpare = light;
        }
        for (int i = 0; i + 1 < light.size(); i += 2) {
            long key = light.getLong(i);
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            if (light.getLong(i + 1) != 0) {
                HueVolume.markAround(sx, sy, sz);
            } else {
                HueVolume.markDirty(sx, sy, sz);
            }
        }
        light.clear();
        // 0.13.2: states NeoVoxy's threads met before their colour was known were drawn neutral in the LODs; once
        // they are classified here and the stream has been quiet for 2 s, the LODs are rebuilt once to report again.
        long nowNs = System.nanoTime();
        // 0.13.5 (IT-6): colour every light-emitting state first (2 ms a frame), then collect the distant emitters
        // with one rebuild. Before, late colours asked for a full LOD rebuild every 5-20 s in a modded world.
        boolean prewarmed = EmitterColors.prewarm(PREWARM_BUDGET_NS);
        if (farCollectPending && prewarmed && FarHue.allocated()) {
            farCollectPending = false;
            EmitterColors.clearDeferred();
            farRecolourDue = false;
            com.solarbiscuit.atmosphera.lumis.util.LodRebuilds.request("Lumis coloured light: collect distant light emitters");
        }
        if (EmitterColors.drainDeferred(64) > 0) {
            farRecolourDue = true;
            farRecolourQuietAt = nowNs + 2_000_000_000L;
        }
        if (farRecolourDue && prewarmed && !farCollectPending && nowNs - farRecolourQuietAt > 0 && FarHue.allocated()
                && com.solarbiscuit.atmosphera.lumis.util.LodRebuilds.sinceLastNs() >= RECOLOUR_GAP_NS) {
            farRecolourDue = false;
            if (farRecolours < MAX_RECOLOURS) {
                farRecolours++;
                com.solarbiscuit.atmosphera.lumis.util.LodRebuilds.request(
                        "Lumis coloured light: distant emitters got their colour");
            } else if (farRecolours++ == MAX_RECOLOURS) {
                Lumis.LOGGER.info("Light colour: more distant emitters got their colour late; they stay neutral in the "
                        + "LODs until the next LOD rebuild (at most {} rebuilds a world for this).", MAX_RECOLOURS);
            }
        }
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        HueVolume.update(level, Mth.floor(cam.x), Mth.floor(cam.y), Mth.floor(cam.z));
        DynamicHue.update(mc, level, cam);
        if (LumisConfig.colorDump.get() && !dumped) {
            dumped = true;
            EmitterColors.dump();
        }
        bindForLods();
    }

    /**
     * NeoVoxy's LOD shaders read the near and the far volume from Lumis's claimed LOD units (0.13.11; 15 and 14 when
     * free; 3D targets, while Xenon's programs use unit 14's 2D target for the horizon map). Every frame and right before
     * each LOD draw.
     */
    private static void bindForLods() {
        if (!running || Lumis.stopping) {
            return;
        }
        // Direct state access where available: the active unit is not read (0.6.8).
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.bindTextureUnit(LodTextureUnits.HUE, GL12C.GL_TEXTURE_3D,
                HueVolume.texture());
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.bindTextureUnit(LodTextureUnits.HUE_FAR, GL12C.GL_TEXTURE_3D,
                FarHue.texture());
    }

    /**
     * What the LOD binding leaves on {@code unit}'s 3D target (a volume, or 0), for passes that borrow that target and
     * put it back (0.13.11: by unit, since the units are claimed).
     */
    public static int lodTexture3D(int unit) {
        if (!running || Lumis.stopping) {
            return 0;
        }
        if (unit == LodTextureUnits.HUE) {
            return HueVolume.texture();
        }
        return unit == LodTextureUnits.HUE_FAR ? FarHue.texture() : 0;
    }

    private static boolean dumped;
    private static final BlockPos.MutableBlockPos TINT_POS = new BlockPos.MutableBlockPos();
    private static final float[] SAMPLE = new float[4];
    private static final float[] TINT = new float[3];

    /**
     * Entities, block entities and held items: the buffers to render with, tinted by the light colour at a world
     * position (the block-lit share of its light, as on terrain), or the given buffers when the tint is neutral.
     */
    public static MultiBufferSource tint(MultiBufferSource buffers, double x, double y, double z) {
        if (!running || runningLevel == null || buffers instanceof TintedBuffers) {
            return buffers;
        }
        return tintAt(x, y, z, RGB) ? TintedBuffers.current().reset(buffers, RGB[0], RGB[1], RGB[2]) : buffers;
    }

    private static final float[] RGB = new float[3];

    /**
     * The colour multiplier for something at a world position (the block-lit share of its light takes the light
     * colour, as on terrain): false when it is about neutral. Shared by entities and particles (0.9.0). Render thread.
     */
    static boolean tintAt(double x, double y, double z, float[] out) {
        if (!running || runningLevel == null) {
            return false;
        }
        float strength = cfgStrength;
        if (strength <= 0f) {
            return false;
        }
        float acc0 = 0f;
        float acc1 = 0f;
        float accW = 0f;
        float cover = 0f;
        float staticLevel = 0f;
        float darkW = 0f;
        if (HueVolume.sample(x, y, z, SAMPLE)) {
            float c = smoothstep(0.02f, 0.4f, SAMPLE[2]);
            float w = c * SAMPLE[3];
            acc0 += SAMPLE[0] * w;
            acc1 += SAMPLE[1] * w;
            accW += w;
            cover = c;
            staticLevel = SAMPLE[3];
            darkW += HueVolume.sampledDim * w;
        }
        float dynamicLevel = 0f;
        for (int i = 0; i < DynamicHue.count; i++) {
            double dx = x - DynamicHue.X[i];
            double dy = y - DynamicHue.Y[i];
            double dz = z - DynamicHue.Z[i];
            double d2 = dx * dx + dy * dy + dz * dz;
            // 0.13.8: out of reach before the square root (pred <= 0 there anyway).
            if (d2 >= (double) DynamicHue.RADIUS * DynamicHue.RADIUS) {
                continue;
            }
            float pred = DynamicHue.LUMINANCE[i] * (1f - (float) Math.sqrt(d2) / DynamicHue.RADIUS);
            if (pred <= 0f) {
                continue;
            }
            float w = pred;
            acc0 += EmitterColors.co(DynamicHue.CHROMA[i]) * w;
            acc1 += EmitterColors.cg(DynamicHue.CHROMA[i]) * w;
            accW += w;
            if (EmitterColors.isDark(DynamicHue.CHROMA[i])) {
                darkW += w;
            }
            cover = Math.max(cover, Math.min(1f, pred));
            dynamicLevel = Math.max(dynamicLevel, pred);
        }
        if (accW <= 0f) {
            return false;
        }
        // Block-lit share of the light here: vanilla's brightness curve for the block and sky levels.
        BlockPos pos = TINT_POS.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        float block = Math.max(Math.max(staticLevel, dynamicLevel), runningLevel.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos));
        int sky = runningLevel.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos);
        float bb = brightness(block);
        float sb = SKY_BRIGHTNESS[Math.max(0, Math.min(15, sky))] * skyDarken;
        float share = bb / Math.max(bb + sb, 1e-4f);
        float k = share * strength * cover;
        if (k < 0.02f) {
            return false;
        }
        float saturation = cfgSaturation * edge(Math.max(staticLevel, dynamicLevel));
        float co = acc0 / accW * saturation;
        float cg = acc1 / accW * saturation;
        float tmp = 1f - cg;
        TINT[0] = Math.max(0f, tmp + co);
        TINT[1] = Math.max(0f, 1f + cg);
        TINT[2] = Math.max(0f, tmp - co);
        float l = Math.max(0.05f, 0.2126f * TINT[0] + 0.7152f * TINT[1] + 0.0722f * TINT[2]);
        // Dark light (0.8.1) dims what it falls on, by its share of the light here.
        float darkStrength = cfgDark;
        // 0.14.0 (TA-17b): clamped here too (k reaches 1.5 at full strength; the colour clamps hid it before).
        float dim = Math.max(0f, 1f - Math.min(1f, darkW / accW) * darkStrength * k);
        // 0.17.2 (A-001): never below 0 (k reaches 1.5, so a channel under a third of the light went negative)
        float r = Math.max(0f, 1f + (TINT[0] / l - 1f) * k) * dim;
        float g = Math.max(0f, 1f + (TINT[1] / l - 1f) * k) * dim;
        float b = Math.max(0f, 1f + (TINT[2] / l - 1f) * k) * dim;
        if (cfgFlicker > 0f) {
            Vec3 eye = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            float fire = ColoredLightFlicker.at(x, y, z, eye.distanceToSqr(x, y, z), AtmosClock.worldSeconds(runningLevel, Minecraft.getInstance().getFrameTime()),
                    cfgFlicker, TINT[0] / l, TINT[2] / l);
            fire = 1f + (fire - 1f) * share * cover;
            r *= fire;
            g *= fire;
            b *= fire;
        }
        if (Math.abs(r - 1f) + Math.abs(g - 1f) + Math.abs(b - 1f) < 0.03f) {
            return false;
        }
        out[0] = r;
        out[1] = g;
        out[2] = b;
        return true;
    }

    private static net.minecraft.world.entity.Entity pendingEntity;

    /** The world's entity loop is about to draw this entity (render thread). */
    public static void putEntity(net.minecraft.world.entity.Entity entity) {
        pendingEntity = running ? entity : null;
    }

    /** The entity announced by {@link #putEntity}, once. */
    public static net.minecraft.world.entity.Entity takeEntity() {
        net.minecraft.world.entity.Entity e = pendingEntity;
        pendingEntity = null;
        return e;
    }

    /** Entities: at the middle of the bounding box. */
    public static MultiBufferSource tintEntity(MultiBufferSource buffers, net.minecraft.world.entity.Entity entity) {
        if (!running) {
            return buffers;
        }
        return tint(buffers, entity.getX(), entity.getY() + entity.getBbHeight() * 0.5, entity.getZ());
    }

    /** First-person hands and held items: at the camera. */
    public static MultiBufferSource tintCamera(MultiBufferSource buffers) {
        if (!running) {
            return buffers;
        }
        Vec3 cam = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        return tint(buffers, cam.x, cam.y - 0.3, cam.z);
    }

    private static float brightness(float level) {
        float f = Math.max(0f, Math.min(1f, level / 15f));
        return f / (4f - 3f * f);
    }

    /** 0.13.8: {@link #brightness} of the whole sky levels 0-15. */
    private static final float[] SKY_BRIGHTNESS = new float[16];
    private static float skyDarken = 1f;

    static {
        for (int i = 0; i < 16; i++) {
            SKY_BRIGHTNESS[i] = brightness(i);
        }
    }

    /** From the block-update mixin (render thread). */
    public static void onBlockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (running && runningLevel != null) {
            EmitterIndex.onBlockChanged(pos, oldState, newState);
        }
    }

    /** Block light of a section changed (client light engine), or a light packet arrived for it. */
    public static void onLightChanged(int sx, int sy, int sz, boolean withNeighbours) {
        if (!running) {
            return;
        }
        if (!com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
            synchronized (OFF_THREAD_LOCK) {
                offThreadLight.add(SectionPos.asLong(sx, sy, sz));
                offThreadLight.add(withNeighbours ? 1L : 0L);
            }
            return;
        }
        if (withNeighbours) {
            HueVolume.markAround(sx, sy, sz);
        } else {
            HueVolume.markDirty(sx, sy, sz);
        }
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (running && event.getLevel() == runningLevel && event.getChunk() instanceof LevelChunk chunk) {
            EmitterIndex.onChunkLoad(chunk);
        }
    }

    private static void onChunkUnload(ChunkEvent.Unload event) {
        if (running && event.getLevel() == runningLevel && event.getChunk() instanceof LevelChunk chunk) {
            EmitterIndex.onChunkUnload(chunk, CHANGED);
        }
    }

    /** Light colours changed (resource packs, 0.9.0): rebuild the colour volumes on the render thread's next frame. */
    public static void recolour() {
        recolourPending = true;
    }

    /** True while the colour volume runs (particles, 0.9.0). */
    static boolean running() {
        return running;
    }

    private static int frames;
    /** Colour options read once per frame (0.9.1: Forge's option reads were a large share of the particle tint). */
    private static float cfgStrength;
    private static float cfgSaturation;
    private static float cfgDark;
    static boolean cfgParticles;
    /** 0.14.0 (R-4): edge fade strength, and the light level from which a light has its full colour. */
    private static float cfgEdge;
    static final float EDGE_FULL_LEVEL = 10f;
    private static float cfgFlicker;

    /**
     * 0.14.0 (R-4): how much of a light's colour is left at this light level (1 = all): the colour fades towards the
     * edge of the light's reach, as in {@code lumis_edge} (HueGlsl, ShaftGlsl). A neutral light (a torch) is unchanged.
     */
    static float edge(float level) {
        float t = Math.max(0f, Math.min(1f, level / EDGE_FULL_LEVEL));
        return 1f - cfgEdge * (1f - t * t * (3f - 2f * t));
    }

    /** The client left a level (lib 0.10.3 hook): stop and drop everything that belongs to it. Main thread. */
    private static void leaveLevel() {
        pendingEntity = null;
        // 0.18.0 (A-005): off first, so a light worker cannot add to the list after it was cleared.
        boolean wasRunning = running;
        running = false;
        synchronized (OFF_THREAD_LOCK) {
            offThreadLight.clear();
        }
        farRecolourDue = false;
        farCollectPending = false;
        DynamicHue.clear();
        if (wasRunning) {
            runningLevel = null;
            EmitterIndex.clear();
            FarHue.setWanted(false);
            FarHue.clear();
            if (!Lumis.stopping) {
                // At shutdown the library has already freed every GL object.
                HueVolume.release();
                FarHue.release();
            }
        }
        if (!Lumis.stopping) {
            HueVolume.dropPools();
        }
        runningLevel = null;
    }

    /** 0.18.0: each frame without a world: the volume's pools are freed once its last jobs are back from the workers. */
    public static void idle() {
        HueVolume.idle();
    }

    private static void onLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        // Block-state ids may differ per server.
        EmitterColors.reset();
        EmitterIndex.clear();
        running = false;
        runningLevel = null;
        HueVolume.release();
        FarHue.setWanted(false);
        FarHue.release();
        FarHue.clear();
    }
}
