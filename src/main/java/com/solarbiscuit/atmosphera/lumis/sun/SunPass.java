package com.solarbiscuit.atmosphera.lumis.sun;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.client.CameraFluid;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlScratch;
import com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.PostProgram;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.shader.ShaderLibrary;
import com.solarbiscuit.atmosphera.lib.world.SkySource;
import com.solarbiscuit.atmosphera.lib.world.SunLook;
import com.solarbiscuit.atmosphera.lib.world.SunSource;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import com.solarbiscuit.atmosphera.lumis.atmosphere.SkyCover;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;

/**
 * 0.19.0: the family's sun over a sky it does not draw: vanilla's, or a skybox's (Nuit). At the lib's SKY stage, so hills
 * and leaves drawn later cover it for free, and only in the box of the screen it reaches. While Atmosphera draws the sky
 * its own pass draws the same light (lib {@code ShaderLibrary.SUN}) and this one stays out.
 * <p>
 * The sun that is already in the picture stays: with the style "Resource pack" only the light round it is added, with the
 * others a white-hot disc a little smaller than vanilla's lies in its middle.
 */
public final class SunPass {
    private static final PostProgram PROGRAM = new PostProgram(Lumis.LOGGER, "Lumis sun", "Lumis sun",
            () -> GlslPrograms.FULLSCREEN_VERTEX, () -> GlslPrograms.header() + ShaderLibrary.SUN + SunPass.GLSL,
            "u_InvViewProj", "u_Sun", "u_Shape", "u_Tint");
    /** The disc against the core of the sun already drawn, and how much further its light reaches than round the family's own. */
    private static final float DISC = 0.55f;
    private static final float SPREAD = 1.2f;

    private static final float[] SHAPE = new float[4];
    private static final float[] TINT = new float[4];
    private static final int[] BOX = new int[4];
    private static final Matrix4f VIEW_PROJ = new Matrix4f();
    private static final Vector4f POINT = new Vector4f();
    public static AtmosFeature feature;

    private SunPass() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Lumis.MOD_ID, "sun")
                .provides(Capability.SKY)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .enabledWhen(() -> LumisConfig.sunStyle.get() != SunLook.Style.CLASSIC)
                .register();
        PostPasses.register(feature, PostPasses.Stage.SKY, 20, "lumis_sun", SunPass::render);
    }

    private static void render(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || PROGRAM.failed() || SkySource.active() || Lumis.stopping
                || level.effects().skyType() != DimensionSpecialEffects.SkyType.NORMAL
                || CameraFluid.get() != FogType.NONE || SunSource.dirY() < -0.12f) {
            return;
        }
        if (mc.player != null && (mc.player.hasEffect(MobEffects.BLINDNESS) || mc.player.hasEffect(MobEffects.DARKNESS))) {
            return;
        }
        // As vanilla hides its sun in rain; a skybox's clouds before it take its light as they do the light shafts'.
        float open = (1f - Math.min(1f, level.getRainLevel(ctx.partialTick()))) * (1f - SkyCover.get());
        if (open <= 0.01f) {
            return;
        }
        FrameUniforms.update(AtmosClient.frame()); // this frame's sun, not the last one's
        float radius = SkySource.sunRadius() * DISC;
        SunLook.uniforms(radius, SPREAD, SHAPE, TINT);
        if (SunLook.style() == SunLook.Style.TEXTURED) {
            SHAPE[1] = 0f;
        }
        SHAPE[1] *= open;
        SHAPE[2] *= open;
        if (SHAPE[1] + SHAPE[2] < 0.01f) {
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable()) {
            return;
        }
        VIEW_PROJ.set(ctx.projection()).mul(ctx.poseStack().last().pose());
        if (!box(SunSource.dirX(), SunSource.dirY(), SunSource.dirZ(), SunLook.reach(radius, SPREAD), scene.width(), scene.height())
                || !PROGRAM.ready()) {
            return;
        }
        GlStateSnapshot saved = GlStateSnapshot.save();
        try {
            if (!RenderTargets.bindColorOnly(scene)) {
                return;
            }
            GlCalls.useProgram(PROGRAM.id());
            GL20C.glUniformMatrix4fv(PROGRAM.u(0), false, GlScratch.mat4(ctx.invViewProjection()));
            float pixel = 2f / (Math.max(ctx.projection().m11(), 1e-3f) * Math.max(scene.height(), 1));
            GL20C.glUniform4f(PROGRAM.u(1), SunSource.dirX(), SunSource.dirY(), SunSource.dirZ(), pixel);
            GL20C.glUniform4fv(PROGRAM.u(2), SHAPE);
            GL20C.glUniform4fv(PROGRAM.u(3), TINT);
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthMask(false);
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
            GL11C.glScissor(BOX[0], BOX[1], BOX[2], BOX[3]);
            GL11C.glEnable(GL11C.GL_BLEND);
            // Light + picture * (1 - what the light takes the place of); the picture's alpha stays.
            GL14C.glBlendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
            GlslPrograms.drawFullscreen();
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            SunLook.drawnBy(Lumis.MOD_ID, AtmosClient.frame());
        } finally {
            saved.restore();
        }
    }

    /** The part of the screen within {@code reach} radians of the direction, into BOX; false when it is off the screen. */
    private static boolean box(float x, float y, float z, float reach, int width, int height) {
        // Two directions across the sun's; the corners of a square round the cone, one step further than its rim.
        float ax = Math.abs(y) < 0.9f ? 0f : 1f;
        float ay = 1f - ax;
        float ux = ay * z;
        float uy = -ax * z;
        float uz = ax * y - ay * x;
        float ul = 1f / (float) Math.sqrt(ux * ux + uy * uy + uz * uz);
        ux *= ul;
        uy *= ul;
        uz *= ul;
        float vx = y * uz - z * uy;
        float vy = z * ux - x * uz;
        float vz = x * uy - y * ux;
        float t = (float) Math.tan(Math.min(reach, 1.2f));
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        int behind = 0;
        for (int i = 0; i < 4; i++) {
            float a = (i & 1) == 0 ? t : -t;
            float b = (i & 2) == 0 ? t : -t;
            POINT.set(x + ux * a + vx * b, y + uy * a + vy * b, z + uz * a + vz * b, 0f).mul(VIEW_PROJ);
            if (POINT.w <= 1e-3f) {
                behind++;
                continue;
            }
            minX = Math.min(minX, POINT.x / POINT.w);
            maxX = Math.max(maxX, POINT.x / POINT.w);
            minY = Math.min(minY, POINT.y / POINT.w);
            maxY = Math.max(maxY, POINT.y / POINT.w);
        }
        if (behind == 4) {
            return false;
        }
        if (behind > 0) { // partly beside the camera: the projection has no box, the shader leaves early
            minX = -1f;
            minY = -1f;
            maxX = 1f;
            maxY = 1f;
        }
        int x0 = Math.max(0, (int) Math.floor((minX * 0.5f + 0.5f) * width));
        int y0 = Math.max(0, (int) Math.floor((minY * 0.5f + 0.5f) * height));
        int x1 = Math.min(width, (int) Math.ceil((maxX * 0.5f + 0.5f) * width));
        int y1 = Math.min(height, (int) Math.ceil((maxY * 0.5f + 0.5f) * height));
        BOX[0] = x0;
        BOX[1] = y0;
        BOX[2] = x1 - x0;
        BOX[3] = y1 - y0;
        return x1 > x0 && y1 > y0;
    }

    /** Frees the program (the lib's shader reload). */
    public static void release() {
        PROGRAM.release();
    }

    static final String GLSL = """
            uniform mat4 u_InvViewProj;
            uniform vec4 u_Sun;    // xyz towards the sun, w a pixel's angle
            uniform vec4 u_Shape;  // atmos_sunLight
            uniform vec4 u_Tint;
            in vec2 v_Uv;
            out vec4 fragColor;

            void main() {
                vec4 far = u_InvViewProj * vec4(v_Uv * 2.0 - 1.0, 1.0, 1.0);
                vec4 light = atmos_sunLight(length(normalize(far.xyz / far.w) - u_Sun.xyz), u_Sun.w, u_Shape, u_Tint);
                if (light.r <= 0.0) {
                    discard;
                }
                // Half a step of the 8-bit picture, or the faint outer light would show as rings.
                fragColor = vec4(max(light.rgb + (atmos_ign(gl_FragCoord.xy) - 0.5) / 255.0, 0.0), light.a);
            }
            """;
}
