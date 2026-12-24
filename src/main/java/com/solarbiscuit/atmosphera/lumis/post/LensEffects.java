package com.solarbiscuit.atmosphera.lumis.post;

import static com.solarbiscuit.atmosphera.lib.util.AtmosMath.lerp;
import static com.solarbiscuit.atmosphera.lib.util.AtmosMath.smoothstep;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuTimers;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.world.SkySource;
import com.solarbiscuit.atmosphera.lib.world.SunLook;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import com.solarbiscuit.atmosphera.lumis.atmosphere.SkyCover;
import com.solarbiscuit.atmosphera.lumis.sun.SunModel;
import net.minecraft.client.Minecraft;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * Lumis 0.8.0 lens effects ({@code lumis:lens}): bloom, a lens flare from the sun, vibrance and a vignette.
 * <ol>
 *   <li>AFTER_WEATHER ({@code lumis_lens_prepare}, while the world's depth is still there): the sun's visibility
 *       (1x1), a bright pass at half resolution and a dual-filter blur chain down to 1/32 and back;</li>
 *   <li>FINAL (lib 0.6.4, after the hand): one composite of bloom, flare, vibrance and vignette into the picture.</li>
 * </ol>
 * Each part is off at 0 (vibrance at 50%); with all four off neither pass draws. A shaderpack with its own bloom and
 * grading turns the feature off (capability {@code POST_PROCESS}). Render thread.
 */
public final class LensEffects {
    public static AtmosFeature feature;

    /** Bloom chain: 1/2, 1/4, 1/8, 1/16, 1/32 of the screen. */
    private static final int LEVELS = 5;
    /* Soft-knee thresholds by day and by night: options bloom_threshold and bloom_night_threshold (0.8.4; the night
       one was 0.62, which only about 2,300 pixels of the night colour scene passed). */
    private static final float KNEE = 0.12f;
    /** Composite gain on the summed chain (tuned in tools/Lumis/scenes/lumis_color_scene.txt at night, 0.8.3). */
    private static final float BLOOM_GAIN = 1.5f;
    /** Sun core in the bright pass: radius (fraction of the screen height, for a sun of 100%) and gain. */
    private static final float SUN_CORE = 0.035f;
    private static final float SUN_CORE_GAIN = 0.6f;
    /** 0.19.0: the sun's own light is in the sky now; this is only what spills over hills and leaves before it. */
    private static final float SPILL_GAIN = 0.35f;
    /** Disc around the sun whose open-sky share gives its visibility (fraction of the screen height, for a sun of 100%). */
    private static final float SUN_DISC = 0.02f;
    /** The angular radius (radians) of a sky mod's sun at 100%: Atmosphera's 0.75 degrees, the lib's value for an unknown one. */
    private static final float SKY_SUN = (float) Math.toRadians(0.75);

    private static final RenderTargets.Target[] CHAIN = new RenderTargets.Target[LEVELS];
    private static RenderTargets.Target sunVis;
    /**
     * 0.11.2: a copy of the scene colour the composite reads. It read the scene's own colour attachment while drawing
     * into it (a feedback loop made legal by a texture barrier), which crashed the AMD driver (atio6axx.dll access
     * violation) a few seconds into some worlds.
     */
    private static RenderTargets.Target source;
    private static int sunVisProgram;
    private static int brightProgram;
    private static int downProgram;
    private static int upProgram;
    private static int compositeProgram;
    private static int[] uSunVis;
    private static int[] uBright;
    private static int[] uDown;
    private static int[] uUp;
    private static int[] uComposite;
    private static boolean failed;
    /** Whether this frame's prepare pass filled the bloom chain and the sun visibility. */
    private static boolean prepared;
    private static long preparedFrame = -1;
    /** Sun on screen this frame (from the prepare pass): uv, and the flare fade. */
    private static float sunU;
    private static float sunV;
    private static float flareFade;
    private static final Vector4f SUN = new Vector4f();
    private static final Matrix4f VIEW_PROJ = new Matrix4f();

    private LensEffects() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Lumis.MOD_ID, "lens")
                .provides(Capability.POST_PROCESS)
                .uses(AtmosFeature.Uses.OTHER)
                .switchedBy(LumisConfig.lens)
                .requiresGl(4, 6)
                .register();
        PostPasses.register(feature, PostPasses.Stage.AFTER_WEATHER, 70, "lumis_lens_prepare", LensEffects::prepare);
        PostPasses.register(feature, PostPasses.Stage.FINAL, 50, "lumis_lens", LensEffects::composite);
        com.solarbiscuit.atmosphera.lib.client.AtmosClient.onLeaveLevel(LensEffects::leaveLevel);
    }

    /**
     * 0.13.4: once per frame: frees the targets while the feature is off. The scene copy (full resolution) and the
     * bloom chain stayed allocated for the rest of the session once the lens had run.
     */
    public static void update() {
        if (feature == null || sunVis == null && source == null) {
            return;
        }
        if (feature.isActive()) {
            // 0.18.0 (B-024): the bloom levels only while bloom is on, the sun's visibility while bloom or flare is.
            if (bloom() <= 0f) {
                releaseChain();
                if (flare() <= 0f) {
                    releaseSun();
                }
            }
            // 0.14.4: the scene copy is only for grading.
            if (source != null && !grading(vibrance(), vignette())) {
                source.release();
                source = null;
            }
            return;
        }
        releaseAll();
    }

    private static void releaseChain() {
        for (int i = 0; i < LEVELS; i++) {
            if (CHAIN[i] != null) {
                CHAIN[i].release();
                CHAIN[i] = null;
            }
        }
    }

    private static void releaseSun() {
        if (sunVis != null) {
            sunVis.release();
            sunVis = null;
        }
        prepared = false;
    }

    private static void releaseAll() {
        releaseChain();
        releaseSun();
        if (source != null) {
            source.release();
            source = null;
        }
    }

    /** 0.18.0: the targets are freed on the way out of a level (they stayed allocated at the title screen). */
    private static void leaveLevel() {
        if (!Lumis.stopping) {
            releaseAll();
        }
    }

    private static float bloom() {
        return LumisConfig.lensBloomOn.get() ? LumisConfig.lensBloom.get().floatValue() : 0f;
    }

    private static float flare() {
        return LumisConfig.lensFlareOn.get() ? LumisConfig.lensFlare.get().floatValue() : 0f;
    }

    /** -1..1, 0 neutral (the option's 50%). */
    private static float vibrance() {
        return LumisConfig.lensVibranceOn.get() ? (LumisConfig.lensVibrance.get().floatValue() - 0.5f) * 2f : 0f;
    }

    private static float vignette() {
        return LumisConfig.lensVignetteOn.get() ? LumisConfig.lensVignette.get().floatValue() : 0f;
    }

    /** Vibrance or vignette change the scene's own colours, so the composite must read them. */
    private static boolean grading(float vibrance, float vignette) {
        return Math.abs(vibrance) >= 0.005f || vignette > 0f;
    }

    /** No lens flare (or sun bloom core) under water, in lava, while blind, or with the sun below the horizon. */
    private static boolean sunUsable(Minecraft mc) {
        if (com.solarbiscuit.atmosphera.lib.client.CameraFluid.get() != FogType.NONE) {
            return false;
        }
        if (mc.player != null && (mc.player.hasEffect(MobEffects.BLINDNESS) || mc.player.hasEffect(MobEffects.DARKNESS))) {
            return false;
        }
        return SunModel.sunHeight > 0f && SunModel.strength > 0.01f;
    }

    /**
     * 0.18.5 (CN-X-3): how large the sky mod draws its sun against 100%, for the bloom's sun core and the disc its
     * visibility is measured in. The core covers the sun, so with a fixed size "Sun size" changed only the reflection.
     * 1 for vanilla's sun, whose core keeps the size it always had, and for a sky mod that reports no size.
     */
    static float sunScale(boolean skyMod, float radius) {
        return skyMod ? radius / SKY_SUN : 1f;
    }

    private static void prepare(PostPasses.Context ctx) {
        prepared = false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || failed || Lumis.stopping || Minecraft.useShaderTransparency()
                || com.solarbiscuit.atmosphera.lib.client.AtmosClient.leaving(mc.level)) {
            return;
        }
        float bloom = bloom();
        float flare = flare();
        if (bloom <= 0f && flare <= 0f) {
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || brightProgram == 0 && !compile()) {
            return;
        }
        // The sun on screen: SunModel's direction is the sun by day (sunHeight > 0).
        boolean sun = sunUsable(mc);
        flareFade = 0f;
        if (sun) {
            SUN.set(SunModel.dirX, SunModel.dirY, SunModel.dirZ, 0f)
                    .mul(VIEW_PROJ.set(ctx.projection()).mul(ctx.poseStack().last().pose()));
            if (SUN.w > 1e-4f) {
                sunU = SUN.x / SUN.w * 0.5f + 0.5f;
                sunV = SUN.y / SUN.w * 0.5f + 0.5f;
                float edge = Math.max(Math.abs(sunU - 0.5f), Math.abs(sunV - 0.5f));
                float onScreen = 1f - smoothstep(0.45f, 0.7f, edge);
                float horizon = smoothstep(0f, 0.12f, SunModel.sunHeight);
                // 0.15.7: no flare in rain: the sky hides its sun then (the cloud deck's cover said so before).
                float clear = 1f - Math.min(1f, mc.level.getRainLevel(ctx.partialTick()));
                flareFade = onScreen * horizon * SunModel.strength * clear * (1f - 0.9f * SkyCover.get());
            }
        }
        float aspect = scene.width() / (float) Math.max(1, scene.height());
        float sunScale = sunScale(SkySource.active(), SkySource.sunRadius());

        if (sunVis == null) {
            sunVis = RenderTargets.create("Lumis lens sun", 1 << 16, GL30C.GL_R16F, false);
        }
        if (!sunVis.ensure(scene)) {
            return;
        }
        for (int i = 0; i < LEVELS && bloom > 0f; i++) {
            if (CHAIN[i] == null) {
                CHAIN[i] = RenderTargets.create("Lumis bloom 1/" + (2 << i), 2 << i, GL30C.GL_R11F_G11F_B10F, true);
            }
            if (!CHAIN[i].ensure(scene)) {
                return;
            }
        }

        GlStateSnapshot saved = GlStateSnapshot.save();
        try {
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, scene.depthTexture());
            // 1. Sun visibility, while the world depth is still there. 0.13.8: only with the sun on screen; the
            // bright pass (sun core) and the composite (flare) read it only when flareFade > 0.
            if (flareFade > 0f) {
                sunVis.bindWrite();
                GlCalls.useProgram(sunVisProgram);
                GL20C.glUniform4f(uSunVis[1], sunU, sunV, aspect, SUN_DISC * sunScale);
                GlslPrograms.drawFullscreen();
            }
            if (bloom <= 0f) {
                // 0.13.8: flare only: the composite reads no bloom (u_Mix.x = 0), so the chain is not filled.
                prepared = true;
                preparedFrame = com.solarbiscuit.atmosphera.lib.client.AtmosClient.frame();
                return;
            }

            // 2. Bright pass into the half-size level.
            GpuTimers.begin("lumis_lens_bloom");
            CHAIN[0].bindWrite();
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, scene.colorTexture());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, sunVis.texture());
            GlCalls.useProgram(brightProgram);
            float day = smoothstep(-0.05f, 0.25f, SunModel.sunHeight);
            GL20C.glUniform4f(uBright[3], lerp(LumisConfig.lensBloomNightThreshold.get().floatValue(),
                    LumisConfig.lensBloomThreshold.get().floatValue(), day), KNEE, 1f,
                    com.solarbiscuit.atmosphera.lumis.color.ColoredLight.glowAvailable() ? 1f : 0f);
            // 0.19.0: the light spilled does not depend on how large the disc is drawn, only the classic sun's did.
            boolean classic = SunLook.style() == SunLook.Style.CLASSIC;
            float coreScale = classic ? sunScale : 1f;
            GL20C.glUniform4f(uBright[4], sunU, sunV, aspect, SUN_CORE * coreScale);
            float core = classic ? flareFade * SUN_CORE_GAIN : flareFade * SPILL_GAIN * Math.min(SunLook.glare(), 2f);
            // 0.19.0: the drawn sun's color (it was the sunlight's, times a fixed gold).
            GL20C.glUniform4f(uBright[5], (classic ? SunModel.SUN[0] : SunLook.tint(0)) * core,
                    (classic ? SunModel.SUN[1] : SunLook.tint(1)) * core, (classic ? SunModel.SUN[2] : SunLook.tint(2)) * core,
                    core > 0f ? SUN_CORE * Math.min(1f, coreScale) : 0f);
            // 0.16.1 VU-9: the light color volume on unit 15 and the screen-to-world matrix; u_Knee.w says it is bound,
            // so the shader never samples an empty unit (0.11.2).
            if (com.solarbiscuit.atmosphera.lumis.color.ColoredLight.glowAvailable()) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
                GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, com.solarbiscuit.atmosphera.lumis.color.ColoredLight.glowTexture());
                hueBound = true;
                GL20C.glUniformMatrix4fv(uBright[7], false,
                        com.solarbiscuit.atmosphera.lib.gpu.GlScratch.mat4(ctx.invViewProjection()));
            }
            GlslPrograms.drawFullscreen();
            if (hueBound) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
                GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, 0);
                hueBound = false;
            }

            // 3. Down the chain, then back up, adding each smaller level onto the next larger one.
            GlCalls.useProgram(downProgram);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            for (int i = 1; i < LEVELS; i++) {
                GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, CHAIN[i - 1].texture());
                CHAIN[i].bindWrite();
                GlslPrograms.drawFullscreen();
            }
            GlCalls.useProgram(upProgram);
            GL11C.glEnable(GL11C.GL_BLEND);
            GL11C.glBlendFunc(GL11C.GL_ONE, GL11C.GL_ONE);
            // 0.16.1 VU-8: each smaller (wider) level is added with less weight, so the bloom keeps a tight core instead
            // of a flat haze; the weights compound down the chain (level 4 reaches the screen at ~0.29).
            for (int i = LEVELS - 1; i > 0; i--) {
                GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, CHAIN[i].texture());
                CHAIN[i - 1].bindWrite();
                GL20C.glUniform4f(uUp[1], 1f / CHAIN[i - 1].width(), 1f / CHAIN[i - 1].height(),
                        1f - 0.12f * i, 0f);
                GlslPrograms.drawFullscreen();
            }
            GL11C.glDisable(GL11C.GL_BLEND);
            GpuTimers.end("lumis_lens_bloom");
            prepared = true;
            preparedFrame = com.solarbiscuit.atmosphera.lib.client.AtmosClient.frame();
        } finally {
            if (hueBound) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
                GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, 0);
                hueBound = false;
            }
            GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            saved.restore();
        }
    }

    /** 0.16.0: the color volume is bound on unit 15 for the bright pass (VU-9) and must be unbound after. */
    private static boolean hueBound;

    private static void composite(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || failed || Lumis.stopping || Minecraft.useShaderTransparency()
                || com.solarbiscuit.atmosphera.lib.client.AtmosClient.leaving(mc.level)) {
            return;
        }
        boolean lensReady = prepared && preparedFrame == com.solarbiscuit.atmosphera.lib.client.AtmosClient.frame();
        float bloom = lensReady && CHAIN[0] != null ? bloom() : 0f; // no levels: bloom was off in prepare()
        float flare = lensReady && flareFade > 0f ? flare() : 0f;
        float vibrance = vibrance();
        float vignette = vignette();
        boolean grading = grading(vibrance, vignette);
        if (bloom <= 0f && flare <= 0f && !grading) {
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (scene.colorTexture() == 0 || compositeProgram == 0 && !compile()) {
            return;
        }
        if (grading && source == null) {
            source = RenderTargets.create("Lumis lens source", 1, GL11C.GL_RGBA8, false);
        }
        GlStateSnapshot saved = GlStateSnapshot.save();
        try {
            if (grading) {
                if (!source.ensure(scene)) {
                    return;
                }
                // 0.11.2: copy the scene colour first (a blit converts the format), then draw into the scene from the
                // copy.
                source.bindWrite();
                GlCalls.bindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, scene.framebuffer());
                GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
                GL30C.glBlitFramebuffer(0, 0, scene.width(), scene.height(), 0, 0, source.width(), source.height(),
                        GL11C.GL_COLOR_BUFFER_BIT, GL11C.GL_NEAREST);
            }
            if (!RenderTargets.bindColorOnly(scene)) {
                return;
            }
            // 0.14.4: without grading the blend is the hardware's: no copy, no read of the scene.
            if (grading) {
                GL11C.glDisable(GL11C.GL_BLEND);
            } else {
                GL11C.glEnable(GL11C.GL_BLEND);
                // 0.16.1 VU-8: light + scene (1 - max(light)); the shader writes max(light) as alpha. The scene's own
                // alpha is kept (0.15.12: ONE, ONE_MINUS_SRC_COLOR, the screen blend).
                GL14C.glBlendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
            }
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            // 0.11.2: samplers the shader does not read this frame get a 1x1 black texture, never texture 0 (no
            // texture). The AMD driver crash of 2026-11 was the frame block's explicit binding (lib 0.9.3), not this.
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, lensReady && sunVis != null ? sunVis.texture() : blank());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, bloom > 0f ? CHAIN[0].texture() : blank());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, grading ? source.texture() : blank());
            GlCalls.useProgram(compositeProgram);
            // The chain sums LEVELS blurred copies; a small source spread over that blur is faint, so no division
            // (0.8.3: with it, 50% bloom changed the picture by 1/255).
            GL20C.glUniform4f(uComposite[3], bloom * BLOOM_GAIN, flare, 0f, 0f);
            float aspect = scene.width() / (float) Math.max(1, scene.height());
            GL20C.glUniform4f(uComposite[4], sunU, sunV, aspect, flareFade);
            // w: 1 = no glow at the sun, which has its own light (0.19.0; it was the golden sun's shape of that glow).
            GL20C.glUniform4f(uComposite[5], SunModel.SUN[0], SunModel.SUN[1], SunModel.SUN[2],
                    SunLook.style() == SunLook.Style.CLASSIC ? 0f : 1f);
            GL20C.glUniform4f(uComposite[6], vibrance, vignette, LumisConfig.lensVignetteSize.get().floatValue(), 0f);
            int tint = vignetteRgb();
            GL20C.glUniform4f(uComposite[7], (tint >> 16 & 255) / 255f, (tint >> 8 & 255) / 255f, (tint & 255) / 255f, 0f);
            // w: the vertical field of view, for the 0.16.0 LR-4 glow measured in angle (projection m11 = 1 / tan(fov / 2)).
            GL20C.glUniform4f(uComposite[8], scene.width(), scene.height(), grading ? 0f : 1f,
                    2f * (float) Math.atan(1.0 / Math.max(1e-3, ctx.projection().m11())));
            GlslPrograms.drawFullscreen();
        } finally {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            saved.restore();
        }
    }

    private static String vignetteText;
    private static int vignetteTint;

    /** 0.13.8: the vignette colour, parsed again only when the option's text changes (it parsed every frame). */
    private static int vignetteRgb() {
        String text = LumisConfig.lensVignetteColor.get();
        if (vignetteText == null || !vignetteText.equals(text)) {
            vignetteText = text;
            vignetteTint = LumisConfig.lensVignetteColor.rgb();
        }
        return vignetteTint;
    }

    private static int blank;

    /** A 1x1 black texture for samplers with nothing to read (created once, on unit 15). */
    private static int blank() {
        if (blank == 0) {
            blank = com.solarbiscuit.atmosphera.lib.gpu.GpuResources.texture("Lumis lens blank");
            int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
            int previous = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, blank);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            // 0.15.5: in an upload batch: with vanilla's row length and skips still set, the driver read past the 4 bytes.
            com.solarbiscuit.atmosphera.lib.gpu.Uploads.begin(4);
            try {
                GlCalls.texImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 1, 1, 0, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE,
                        new int[] {0xFF000000});
            } finally {
                com.solarbiscuit.atmosphera.lib.gpu.Uploads.end();
            }
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, previous);
            GL13C.glActiveTexture(previousUnit);
        }
        return blank;
    }

    private static boolean compile() {
        String header = GlslPrograms.header460();
        sunVisProgram = program("Lumis lens sun", header + LensGlsl.SUN_VIS);
        brightProgram = program("Lumis bloom bright pass", header + LensGlsl.BRIGHT);
        downProgram = program("Lumis bloom down", header + LensGlsl.DOWN);
        upProgram = program("Lumis bloom up", header + LensGlsl.UP);
        compositeProgram = program("Lumis lens composite", header + LensGlsl.COMPOSITE);
        if (sunVisProgram == 0 || brightProgram == 0 || downProgram == 0 || upProgram == 0 || compositeProgram == 0) {
            reloadShaders(); // 0.18.0 (B-024): the ones that did compile
            failed = true;
            Lumis.LOGGER.error("Lens effects are off: a shader did not compile (see above).");
            return false;
        }
        uSunVis = com.solarbiscuit.atmosphera.lib.gpu.PostProgram.locate(sunVisProgram, "u_Depth", "u_Sun");
        uBright = com.solarbiscuit.atmosphera.lib.gpu.PostProgram.locate(brightProgram, "u_Scene", "u_Depth", "u_SunVis", "u_Knee", "u_Sun", "u_SunCol",
                "u_Hue", "u_InvViewProj");
        uDown = com.solarbiscuit.atmosphera.lib.gpu.PostProgram.locate(downProgram, "u_Src");
        uUp = com.solarbiscuit.atmosphera.lib.gpu.PostProgram.locate(upProgram, "u_Src", "u_Dst");
        uComposite = com.solarbiscuit.atmosphera.lib.gpu.PostProgram.locate(compositeProgram, "u_Scene", "u_Bloom", "u_SunVis", "u_Mix", "u_Sun", "u_SunCol", "u_Grade",
                "u_Vignette", "u_Size");
        // 0.14.4: the texture units never change, so they are set once here (GL 4.1 program uniforms; the feature
        // needs 4.6).
        unit(sunVisProgram, uSunVis[0], 12);
        unit(brightProgram, uBright[0], 13);
        unit(brightProgram, uBright[1], 12);
        unit(brightProgram, uBright[2], 14);
        unit(brightProgram, uBright[6], 15);
        unit(downProgram, uDown[0], 13);
        unit(upProgram, uUp[0], 13);
        unit(compositeProgram, uComposite[0], 14);
        unit(compositeProgram, uComposite[1], 13);
        unit(compositeProgram, uComposite[2], 12);
        return true;
    }

    private static void unit(int program, int location, int unit) {
        org.lwjgl.opengl.GL41C.glProgramUniform1i(program, location, unit);
    }

    /** 0.10.9: the lib's shader reload: free the programs; the next frame rebuilds them. */
    public static void reloadShaders() {
        for (int p : new int[] {sunVisProgram, brightProgram, downProgram, upProgram, compositeProgram}) {
            if (p > 0) {
                com.solarbiscuit.atmosphera.lib.gpu.GpuResources.deleteProgram(p);
            }
        }
        sunVisProgram = brightProgram = downProgram = upProgram = compositeProgram = 0;
        failed = false;
    }

    private static int program(String name, String fragment) {
        return GlslPrograms.compile(name, GlslPrograms.FULLSCREEN_VERTEX_460, fragment);
    }
}
