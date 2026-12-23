package com.solarbiscuit.atmosphera.lumis.shadow;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.compat.voxy.VoxyBridge;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.GpuTimers;
import com.solarbiscuit.atmosphera.lib.world.LodTerrain;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.util.LodTextureUnits;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * Sun shadows on distant terrain (Lumis 0.10.0, NeoVoxy API 4): a horizon map built like the near one
 * ({@link HorizonMap}: max-plus doubling, 7 passes, shadows up to 128 cells = 1024 blocks long) over a coarse height
 * field of 8-block cells, 2048 blocks across around the camera.
 * <p>
 * 0.13.11: the heights are the lib's shared LOD terrain field ({@link LodTerrain}, lib 0.12.1), which NeoVoxy's column
 * reports fill and the lib keeps round the camera (it also asks NeoVoxy for the start-up rebuild). Lumis kept its own
 * copy of the same reports until 0.13.10 (PF-X-2). The map is rebuilt when the field's texture is uploaded again, against
 * the window centre that upload holds.
 * <p>
 * LOD fragments read the map on a claimed LOD texture unit ({@link LodTextureUnits#FAR_SHADOW}, 13 when free), bound
 * before each LOD draw; Xenon terrain reads it through a requested terrain unit beyond the near shadow window. Render
 * thread.
 */
public final class FarShadows {
    static final int CELL = LodTerrain.CELL;
    static final int N = LodTerrain.N;
    private static final int PASSES = 7;
    private static final long BUILD_INTERVAL_NS = 250_000_000L;
    private static final String USER = "lumis:far_shadows";

    private static boolean registered;
    private static boolean running;
    // Status (logged three times after start, then on request)
    private static long builds;
    private static int statusLogs;
    private static long statusAt;

    // GPU
    private static int texA;
    private static int texB;
    private static int fboA;
    private static int fboB;
    private static int program = -1;

    /** 0.10.9: the lib's shader reload: free the program; the next use rebuilds it. */
    public static void reloadShaders() {
        if (program > 0) {
            GpuResources.deleteProgram(program);
        }
        program = -1;
        fboFailed = false;
        // 0.17.2 (B-004): rebuilt with the new program at the next build
        valid = false;
        builtUploads = -1;
    }
    private static int uSrc;
    private static int uWin;
    private static int uSun;
    private static int uStep;
    static boolean valid;
    private static long builtUploads = -1;
    private static int builtCentreX;
    private static int builtCentreZ;
    private static long builtAt;
    static float dirX;
    static float dirZ;
    static float tan;
    private static float builtElevation = Float.NaN;
    /** 0.13.8: a framebuffer of the far map was incomplete; off until the next shader reload. */
    private static boolean fboFailed;
    /** The centre (blocks) of the window the current map was built over. */
    static double windowCentreX;
    static double windowCentreZ;

    private static final String SOURCE = """
            uniform sampler2D u_Src;
            uniform ivec4 u_Win;   // xy: window centre (texel), z: N, w: N / 2 - 2 (the usable half width)
            uniform vec4 u_Sun;    // xy: step direction towards the sun (cells), z: tan(elevation) per cell
            uniform int u_Step;    // 0: build S_0 from the heights, else 2^(k-1)
            out vec2 o_Out;

            ivec2 relOf(ivec2 texel) {
                return ((texel - u_Win.xy + u_Win.z / 2) & ivec2(u_Win.z - 1)) - u_Win.z / 2;
            }

            bool inside(ivec2 rel) {
                return all(greaterThanEqual(rel, ivec2(-u_Win.w))) && all(lessThan(rel, ivec2(u_Win.w)));
            }

            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                ivec2 rel = relOf(p);
                int step = max(u_Step, 1);
                ivec2 off = ivec2(round(u_Sun.xy * float(step)));
                bool valid = inside(rel + off);
                ivec2 q = (p + off) & ivec2(u_Win.z - 1);
                if (u_Step == 0) {
                    float h = valid ? texelFetch(u_Src, q, 0).r : -1e4;
                    o_Out = vec2(h > -1e3 ? h - 0.5 * u_Sun.z : -1e4, h > -1e3 ? 1.0 : 0.0);
                    return;
                }
                vec2 a = texelFetch(u_Src, p, 0).rg;
                if (!valid) {
                    o_Out = a;
                    return;
                }
                vec2 b = texelFetch(u_Src, q, 0).rg;
                float sb = b.r - float(step) * u_Sun.z;
                o_Out = sb > a.r ? vec2(sb, min(b.g + float(step), 255.0)) : a;
            }
            """;

    private FarShadows() {
    }

    /** The far horizon map (RG32F: shadow height in world y, blocker distance in cells), or 0. */
    public static int texture() {
        return valid && running ? texB : 0;
    }

    /** Registers with the lib's Voxy bridge (mod construction). */
    static void register() {
        if (registered) {
            return;
        }
        registered = true;
        VoxyBridge.addBeforeLodDraw(FarShadows::bindForLods);
    }

    /** NeoVoxy reports column tops (API 4). */
    static boolean available() {
        return LodTerrain.available();
    }

    private static void bindForLods() {
        if (Lumis.stopping) {
            return;
        }
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.bindTextureUnit(LodTextureUnits.FAR_SHADOW, GL11C.GL_TEXTURE_2D,
                texture());
    }

    /** Once per frame from {@link SunShadows#update} (render thread). {@code on}: sun shadows run and LOD shadows wanted. */
    static void update(boolean on, float sunX, float sunY, float sunZ) {
        // 0.13.5 (IT-7): not while the client is leaving the level (it restarted there).
        if (!on || !available() || fboFailed || program == 0 || AtmosClient.leaving(net.minecraft.client.Minecraft.getInstance().level)) {
            if (running) {
                stop();
            }
            return;
        }
        if (!running) {
            running = true;
            if (!allocate()) {
                stop();
                return;
            }
            // The lib asks NeoVoxy for the rebuild that makes every section report (lib 0.12.1).
            LodTerrain.acquire(USER);
        }
        long now = System.nanoTime();
        build(sunX, sunY, sunZ, now);
        if (statusLogs < 3 && now - statusAt > 15_000_000_000L) {
            statusAt = now;
            statusLogs++;
            Lumis.LOGGER.info("Distant sun shadows: {}", describe());
        }
    }

    /** One line for the log and the status command. */
    static String describe() {
        if (!running) {
            return "off";
        }
        return String.format(java.util.Locale.ROOT, "%d builds, map %s, texture %d; %s", builds,
                valid ? "valid" : "not built", texture(), LodTerrain.describe());
    }

    private static void stop() {
        running = false;
        valid = false;
        statusLogs = 0;
        builtUploads = -1;
        builtElevation = Float.NaN;
        builtAt = System.nanoTime() - BUILD_INTERVAL_NS; // 0.18.0: the next world's first build does not wait
        if (fboA != 0) GpuResources.deleteFramebuffer(fboA);
        if (fboB != 0) GpuResources.deleteFramebuffer(fboB);
        if (texA != 0) GpuResources.deleteTexture(texA);
        if (texB != 0) GpuResources.deleteTexture(texB);
        texA = texB = fboA = fboB = 0;
        LodTerrain.release(USER);
    }

    /** World login or dimension change: the map belongs to the old level (the lib clears the heights). */
    static void clear() {
        if (running) {
            stop();
        }
    }

    // ---- GPU ------------------------------------------------------------------------------------------------------

    /** False when a framebuffer is incomplete (0.13.8: logged once; the far map stays off until a shader reload). */
    private static boolean allocate() {
        // 0.18.0 (B-010): the program first: without it nothing is allocated and NeoVoxy is not asked for heights.
        ensureProgram();
        if (program == 0) {
            return false;
        }
        texA = com.solarbiscuit.atmosphera.lib.gpu.Textures.create2D("Lumis far horizon A", N, N, GL30C.GL_RG32F, GL30C.GL_RG, GL11C.GL_FLOAT,
                GL11C.GL_NEAREST, GL11C.GL_REPEAT);
        texB = com.solarbiscuit.atmosphera.lib.gpu.Textures.create2D("Lumis far horizon B", N, N, GL30C.GL_RG32F, GL30C.GL_RG, GL11C.GL_FLOAT,
                GL11C.GL_NEAREST, GL11C.GL_REPEAT);
        fboA = com.solarbiscuit.atmosphera.lib.gpu.Textures.framebuffer("Lumis far horizon", texA);
        fboB = com.solarbiscuit.atmosphera.lib.gpu.Textures.framebuffer("Lumis far horizon", texB);
        if (fboA == 0 || fboB == 0) {
            // Textures.framebuffer returns 0 when incomplete; drawing into 0 would draw into the window.
            Lumis.LOGGER.error("Distant sun shadows are off: their framebuffer is incomplete.");
            fboFailed = true;
            return false;
        }
        builtUploads = -1;
        valid = false;
        return true;
    }

    /** Compiles the program when there is none (-1); a failed compile (0) is not tried again until a shader reload. */
    private static void ensureProgram() {
        if (program >= 0) {
            return;
        }
        program = GlslPrograms.compile("Lumis far horizon map", GlslPrograms.FULLSCREEN_VERTEX_460,
                "#version 460 core" + (char) 10 + SOURCE);
        if (program == 0) {
            Lumis.LOGGER.error("Distant sun shadows are off: their shader did not compile (see above).");
            return;
        }
        uSrc = GL20C.glGetUniformLocation(program, "u_Src");
        uWin = GL20C.glGetUniformLocation(program, "u_Win");
        uSun = GL20C.glGetUniformLocation(program, "u_Sun");
        uStep = GL20C.glGetUniformLocation(program, "u_Step");
        valid = false;
        builtUploads = -1;
    }

    /**
     * Rebuilds the far horizon map when the field's texture was uploaded again, its window moved or the sun moved enough
     * (rate-limited).
     */
    private static void build(float sunX, float sunY, float sunZ, long now) {
        // 0.17.2 (B-004): compiled here too. A shader reload frees the program, and allocate() does not run again
        // while the feature keeps running, so distant shadows stayed off until a restart.
        ensureProgram();
        int heights = LodTerrain.texture();
        long uploads = LodTerrain.uploads();
        int centreX = LodTerrain.uploadedCenterCellX();
        int centreZ = LodTerrain.uploadedCenterCellZ();
        if (program <= 0 || texA == 0 || heights == 0 || uploads == 0 || centreX == Integer.MIN_VALUE) {
            return;
        }
        float horizontal = (float) Math.sqrt(sunX * sunX + sunZ * sunZ);
        if (horizontal < 1e-4f || sunY <= 0.02f) {
            valid = false;   // the sun straight up casts no far shadows; below the horizon none at all
            return;
        }
        float elevation = (float) Math.atan2(sunY, horizontal);
        // 0.13.8: the sun is always above the horizon here (the test above), so the old "sun side" term never fired.
        // 0.18.0 (B-010): or turned (a sun path that changes with the season), as HorizonMap tests it.
        boolean moved = Float.isNaN(builtElevation) || Math.abs(elevation - builtElevation) > 0.004f
                || (sunX * dirX + sunZ * dirZ) / horizontal < 0.9999f;
        boolean changed = builtUploads != uploads || builtCentreX != centreX || builtCentreZ != centreZ;
        if (valid && !(changed || moved) || now - builtAt < BUILD_INTERVAL_NS) {
            return;
        }
        builtAt = now;
        builds++;
        builtUploads = uploads;
        builtCentreX = centreX;
        builtCentreZ = centreZ;
        windowCentreX = centreX * (double) CELL;
        windowCentreZ = centreZ * (double) CELL;
        builtElevation = elevation;
        dirX = sunX / horizontal;
        dirZ = sunZ / horizontal;
        tan = (float) Math.tan(elevation);

        com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot saved = com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot.save();
        try {
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
            GL11C.glViewport(0, 0, N, N);
            GlCalls.useProgram(program);
            GL20C.glUniform1i(uSrc, 15);
            GL20C.glUniform4i(uWin, centreX & (N - 1), centreZ & (N - 1), N, N / 2 - 2);
            GL20C.glUniform4f(uSun, dirX, dirZ, tan * CELL, 0f);
            GpuTimers.begin("lumis_far_shadow_build");
            GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
            // Pass 0 reads the field's r channel (terrain tops; g holds water tops).
            int src = heights;
            int target = fboA;
            int written = texA;
            for (int k = 0; k <= PASSES; k++) {
                GlCalls.bindFramebuffer(GL30C.GL_FRAMEBUFFER, target);
                GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, src);
                GL20C.glUniform1i(uStep, k == 0 ? 0 : 1 << (k - 1));
                GlslPrograms.drawFullscreen();
                src = written;
                // Ping-pong; an even number of passes after S_0 ends in B.
                if (target == fboA) {
                    target = fboB;
                    written = texB;
                } else {
                    target = fboA;
                    written = texA;
                }
            }
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GpuTimers.end("lumis_far_shadow_build");
            valid = src == texB;
        } finally {
            saved.restore();
        }
    }
}
