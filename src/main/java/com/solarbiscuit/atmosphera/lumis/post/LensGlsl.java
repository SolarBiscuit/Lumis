package com.solarbiscuit.atmosphera.lumis.post;

/**
 * Fragment sources of the lens passes (GLSL 4.60 after {@code GlslPrograms.header460()}, with the 4.60 fullscreen
 * vertex stage).
 */
final class LensGlsl {
    private LensGlsl() {
    }

    /**
     * Sun visibility (AFTER_WEATHER, into a 1x1 target): the share of open sky in a disc around the sun's screen
     * position, from the world depth (which is gone by the FINAL stage). 48 taps on a sunflower spiral; taps off the
     * screen count as covered, so the flare fades as the sun leaves the view.
     */
    static final String SUN_VIS = """
            uniform sampler2D u_Depth;
            uniform vec4 u_Sun;     // xy: sun position (0..1 screen), z: width / height, w: disc radius (fraction of the height)
            out vec4 o_Out;

            void main() {
                float open = 0.0;
                for (int i = 0; i < 48; i++) {
                    float r = sqrt((float(i) + 0.5) / 48.0) * u_Sun.w;
                    float a = float(i) * 2.3999632;
                    vec2 uv = u_Sun.xy + vec2(cos(a) / u_Sun.z, sin(a)) * r;
                    if (all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0)))) {
                        open += step(1.0, textureLod(u_Depth, uv, 0.0).r);
                    }
                }
                o_Out = vec4(open / 48.0, 0.0, 0.0, 1.0);
            }
            """;

    /**
     * Bright pass (AFTER_WEATHER, half resolution): a soft-knee luminance threshold of the scene (four bilinear taps,
     * a 4x4 box of full-resolution pixels) on terrain, entities and particles only (sky pixels by the world depth: a
     * bright daytime sky would otherwise bloom all over), plus a bright core around the sun scaled by its visibility.
     */
    static final String BRIGHT = """
            uniform sampler2D u_Scene;
            uniform sampler2D u_Depth;
            uniform sampler2D u_SunVis;
            uniform sampler3D u_Hue;      // 0.16.1 VU-9: the light color volume (unit 15)
            uniform vec4 u_Knee;    // x: threshold, y: knee, z: gain, w: 1 = the light color volume is bound (u_Hue)
            uniform vec4 u_Sun;     // xy: sun position (0..1 screen), z: width / height, w: core radius (fraction of the height)
            uniform vec4 u_SunCol;  // rgb: sun core colour with its strength, w: its radius over terrain (0 = no core)
            uniform mat4 u_InvViewProj; // 0.16.1 VU-9: screen to camera-relative position
            out vec4 o_Out;

            void main() {
                vec2 size = vec2(textureSize(u_Scene, 0));
                vec2 uv = gl_FragCoord.xy * 2.0 / size;
                vec2 o = 1.0 / size;
                vec3 c0 = texture(u_Scene, uv + vec2(-o.x, -o.y)).rgb;
                vec3 c1 = texture(u_Scene, uv + vec2(o.x, -o.y)).rgb;
                vec3 c2 = texture(u_Scene, uv + vec2(-o.x, o.y)).rgb;
                vec3 c3 = texture(u_Scene, uv + vec2(o.x, o.y)).rgb;
                const vec3 lumW = vec3(0.2126, 0.7152, 0.0722);
                // 0.16.1 VU-8: Karis average: each tap weighed by 1 / (1 + luminance), so one bright pixel (a far torch,
                // an ore speck) does not flicker in and out of the bloom as the camera moves (0.15.12: the plain mean).
                // 0.18.0 (B-023): never a negative luminance (a float target can hold one), which divided by zero at -1.
                vec4 kw = 1.0 / (1.0 + max(vec4(dot(c0, lumW), dot(c1, lumW), dot(c2, lumW), dot(c3, lumW)), 0.0));
                vec3 c = (c0 * kw.x + c1 * kw.y + c2 * kw.z + c3 * kw.w) / dot(kw, vec4(1.0));
                vec4 depths = textureGather(u_Depth, uv, 0);
                float world = 0.25 * dot(step(depths, vec4(0.99999)), vec4(1.0));
                float l = dot(c, lumW);
                float threshold = u_Knee.x;
                // 0.16.2: the threshold can drop by at most 0.40 (floor 0.25); a pixel below that minus the knee blooms
                // at none, so it skips the volume (most of a frame: no matrix, no 3D fetch; the picture is the same).
                if (world > 0.0 && u_Knee.w > 0.5 && lumis_HueMix.z > 0.0
                        && l + u_Knee.y > min(threshold, max(0.25, threshold - 0.40))) {
                    // 0.16.1 VU-9: where the color volume holds strong block light (level 11 to 14 and up),
                    // the threshold drops, more for saturated colors: lamps and lanterns in a daytime shadow bloom,
                    // sunlit snow does not. The cell sampled is half a block in front of the nearest surface.
                    float d = min(min(depths.x, depths.y), min(depths.z, depths.w));
                    vec4 p = u_InvViewProj * vec4(uv * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
                    vec3 rel = p.xyz / p.w;
                    rel -= rel * (0.5 / max(length(rel), 1e-3));
                    // 0.18.0 (B-007): the volume repeats past its edge, so distant bright pixels took the hint of lamps
                    // near the camera. Faded out as the terrain tint and the glow are.
                    vec2 half_ = 0.5 / lumis_HueMix.xy;
                    float inside = (1.0 - smoothstep(half_.x - 26.0, half_.x - 12.0, max(abs(rel.x), abs(rel.z))))
                            * (1.0 - smoothstep(half_.y - 26.0, half_.y - 12.0, abs(rel.y)));
                    vec4 h = textureLod(u_Hue, (rel + atmos_CameraPos.xyz) * lumis_HueMix.xyx, 0.0);
                    float hint = h.b > 0.02 ? smoothstep(0.72, 0.96, h.a / h.b) * inside : 0.0;
                    float sat = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                    // 0.16.2: never raised (a night threshold under 0.25 was raised to 0.25 near lamps).
                    threshold = min(threshold, max(0.25, threshold - (0.28 + 0.12 * sat) * hint));
                }
                float s = clamp(l - threshold + u_Knee.y, 0.0, 2.0 * u_Knee.y);
                s = s * s / (4.0 * u_Knee.y + 1e-5);
                vec3 bright = c * (max(s, l - threshold) / max(l, 1e-4) * u_Knee.z * world);
                if (u_SunCol.a > 0.0) {
                    vec2 d = (uv - u_Sun.xy) * vec2(u_Sun.z, 1.0);
                    float vis = texelFetch(u_SunVis, ivec2(0), 0).r;
                    // 0.18.5 (CN-X-3): a sun larger than 100% grows on open sky only; over terrain the core keeps the radius of
                    // 100%, or the sun would stand in front of the hill it sets behind.
                    float radius = u_Sun.w + (u_SunCol.a - u_Sun.w) * world;
                    bright += u_SunCol.rgb * (vis * exp(-dot(d, d) / (radius * radius)));
                }
                o_Out = vec4(bright, 1.0);
            }
            """;

    /** Dual-filter downsample (Marius Bjorge, SIGGRAPH 2015): centre x4 and four diagonal taps, into half the size. */
    static final String DOWN = """
            uniform sampler2D u_Src;
            out vec4 o_Out;

            void main() {
                vec2 texel = 1.0 / vec2(textureSize(u_Src, 0));
                vec2 uv = gl_FragCoord.xy * 2.0 * texel;
                vec3 c = texture(u_Src, uv).rgb * 4.0;
                c += texture(u_Src, uv + vec2(-texel.x, -texel.y)).rgb;
                c += texture(u_Src, uv + vec2(texel.x, -texel.y)).rgb;
                c += texture(u_Src, uv + vec2(-texel.x, texel.y)).rgb;
                c += texture(u_Src, uv + vec2(texel.x, texel.y)).rgb;
                o_Out = vec4(c * 0.125, 1.0);
            }
            """;

    /**
     * Dual-filter upsample: eight taps of the smaller level, added (blend ONE, ONE) onto the next larger level, which
     * still holds its own downsample. The half-size level ends up with every level summed.
     */
    static final String UP = """
            uniform sampler2D u_Src;
            uniform vec4 u_Dst;     // xy: 1 / destination size, z: weight of this level (0.16.0 VU-8 bit 16; 1 = 0.15.12)
            out vec4 o_Out;

            void main() {
                vec2 uv = gl_FragCoord.xy * u_Dst.xy;
                vec2 h = 1.0 / vec2(textureSize(u_Src, 0));
                vec3 c = texture(u_Src, uv + vec2(-2.0 * h.x, 0.0)).rgb;
                c += texture(u_Src, uv + vec2(2.0 * h.x, 0.0)).rgb;
                c += texture(u_Src, uv + vec2(0.0, -2.0 * h.y)).rgb;
                c += texture(u_Src, uv + vec2(0.0, 2.0 * h.y)).rgb;
                c += texture(u_Src, uv + vec2(-h.x, -h.y)).rgb * 2.0;
                c += texture(u_Src, uv + vec2(h.x, -h.y)).rgb * 2.0;
                c += texture(u_Src, uv + vec2(-h.x, h.y)).rgb * 2.0;
                c += texture(u_Src, uv + vec2(h.x, h.y)).rgb * 2.0;
                o_Out = vec4(c * (u_Dst.z / 12.0), 1.0);
            }
            """;

    /**
     * Final composite (FINAL stage, after the hand). With vibrance and vignette off it writes only the light, which
     * the blend adds to the scene (0.14.4); with either on it reads a copy of its own pixel of the scene. Then
     * <ol>
     *   <li>bloom, added over the scene dimmed by the light's largest channel (0.16.1), so it never clips;</li>
     *   <li>the lens flare: ghosts along the line from the sun through the screen center and a small glow at the sun
     *       (0.14.1: no six-spoke starburst; 0.17.0: no halo ring), all scaled by the sun's visibility;</li>
     *   <li>vibrance (as NVIDIA's digital vibrance): dull colours gain saturation more than vivid ones, luminance
     *       kept; negative values desaturate evenly;</li>
     *   <li>vignette, last.</li>
     * </ol>
     */
    static final String COMPOSITE = """
            // 0.11.2: reads a copy of the scene (LensEffects.source), not the attachment it draws into.
            uniform sampler2D u_Scene;
            uniform sampler2D u_Bloom;
            uniform sampler2D u_SunVis;
            uniform vec4 u_Mix;     // x: bloom strength (0 off), y: flare strength (0 off)
            uniform vec4 u_Sun;     // xy: sun position (0..1 screen), z: width / height, w: flare fade (edge, horizon, cover)
            uniform vec4 u_SunCol;  // rgb: sun colour (luminance 1), w: 1 = no glow at the sun, it has its own light (0.19.0)
            uniform vec4 u_Grade;   // x: vibrance (-1..1, 0 neutral), y: vignette strength (0 off), z: vignette size
            uniform vec4 u_Vignette; // rgb: vignette colour (0.8.4; black = the 0.8.0 darkening)
            uniform vec4 u_Size;    // xy: scene size in pixels, z: 1 = write the light only (hardware blend), w: vertical field of view (radians)
            out vec4 o_Out;

            float lumis_disc(float d, float r) {
                // A soft disc with a slightly brighter rim, like an aperture ghost.
                float body = 1.0 - smoothstep(r * 0.8, r, d);
                return body * (0.55 + 0.45 * smoothstep(r * 0.4, r * 0.95, d));
            }

            vec3 lumis_flare(vec2 uv) {
                vec2 asp = vec2(u_Sun.z, 1.0);
                vec2 toCenter = vec2(0.5) - u_Sun.xy;
                vec3 acc = vec3(0.0);
                // 0.19.0: looked straight at, all ghosts would lie on the sun, as a flat disc in front of it.
                float apart = mix(1.0, smoothstep(0.10, 0.30, length(toCenter * asp)), u_SunCol.w);
                // Ghosts: position along sun -> mirror point (t), radius (height fraction), strength, colour.
                acc += vec3(1.00, 0.62, 0.30) * 0.050 * lumis_disc(length((uv - (u_Sun.xy + toCenter * 0.45)) * asp), 0.035);
                acc += vec3(0.35, 0.85, 0.75) * 0.035 * lumis_disc(length((uv - (u_Sun.xy + toCenter * 0.80)) * asp), 0.060);
                acc += vec3(0.65, 0.45, 1.00) * 0.030 * lumis_disc(length((uv - (u_Sun.xy + toCenter * 1.20)) * asp), 0.020);
                acc += vec3(0.85, 1.00, 0.40) * 0.025 * lumis_disc(length((uv - (u_Sun.xy + toCenter * 1.55)) * asp), 0.090);
                acc += vec3(1.00, 0.45, 0.55) * 0.040 * lumis_disc(length((uv - (u_Sun.xy + toCenter * 2.10)) * asp), 0.045);
                acc *= apart;
                float ds = length((uv - u_Sun.xy) * asp);
                // 0.17.0 (requested 2026-12-18): no halo ring (a thin red-to-blue ring at 0.31 of the screen height,
                // since 0.8.0; LegacyCode/Lumis/0.16.2-halo/). It stayed round the sun whenever the sun was on screen.
                // 0.14.1 (LR-1): only a small glow at the sun. The six spokes (a six-blade aperture) read as a
                // sunburst artifact over the sky's sun.
                // 0.19.0: for the classic sun only: the others bring their light with them (lib ShaderLibrary.SUN).
                acc += vec3(exp(-ds * 28.0) * 0.25 * (1.0 - u_SunCol.w));
                // 0.8.3: three times the 0.8.0 strength (at 50% the flare changed the picture by 2/255).
                return acc * u_SunCol.rgb * 3.0;
            }

            void main() {
                ivec2 px = ivec2(gl_FragCoord.xy);
                // 0.14.4: the scene's size comes from the CPU; without grading no copy of it is bound.
                vec2 uv = (vec2(px) + 0.5) / u_Size.xy;
                vec3 light = vec3(0.0);
                if (u_Mix.x > 0.0) {
                    light += texture(u_Bloom, uv).rgb * u_Mix.x;
                }
                if (u_Mix.y > 0.0 && u_Sun.w > 0.0) {
                    float vis = texelFetch(u_SunVis, ivec2(0), 0).r;
                    if (vis > 0.001) {
                        light += lumis_flare(uv) * (u_Mix.y * u_Sun.w * vis);
                    }
                }
                light = clamp(light, 0.0, 1.0);
                float clearSun = 0.0;
                if (u_SunCol.w > 0.5 && u_Sun.w > 0.0) {
                    // 0.19.0: a sun with its own light needs none of the lens's on top: spilled light is for the edges of what
                    // covers it. Added to a clear sun it turned its colored rim white, laid over it, it turned the sun beige.
                    vec2 ds = (uv - u_Sun.xy) * vec2(u_Sun.z, 1.0);
                    float near = exp(-dot(ds, ds) * 60.0);
                    float vis = texelFetch(u_SunVis, ivec2(0), 0).r;
                    light *= 1.0 - near * smoothstep(0.55, 0.95, vis);
                    clearSun = near * smoothstep(0.0, 0.15, vis);
                }
                // 0.16.1 VU-8: light + scene (1 - max(light)): the scene under a strong light is dimmed evenly instead of
                // each channel on its own (0.15.12's screen blend), so an orange glow stays orange instead of washing to
                // white. Never above 1 (each channel of the light is at most its largest).
                float lightMax = max(light.r, max(light.g, light.b)) * (1.0 - clearSun);
                if (u_Size.z > 0.5) {
                    // Blended with (ONE, ONE_MINUS_SRC_ALPHA) and this alpha (LensEffects sets the blend).
                    o_Out = vec4(light, lightMax);
                    return;
                }
                vec3 c = texelFetch(u_Scene, px, 0).rgb;
                c = min(light + c * (1.0 - lightMax), vec3(1.0));
                if (u_Grade.x != 0.0) {
                    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
                    float sat = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                    float amount = u_Grade.x > 0.0 ? u_Grade.x * (1.0 - sat) : u_Grade.x;
                    c = clamp(mix(vec3(y), c, 1.0 + amount), 0.0, 1.0);
                }
                if (u_Grade.y > 0.0) {
                    vec2 d = (uv - 0.5) * vec2(u_Sun.z, 1.0);
                    float r = length(d) / length(vec2(u_Sun.z, 1.0) * 0.5);
                    // Size 0.6 gives the 0.8.0 shape (shading from 40% of the way to the corner).
                    float v = smoothstep(1.0 - u_Grade.z, 1.05, r);
                    c = mix(c, u_Vignette.rgb, u_Grade.y * 0.85 * v * v);
                }
                o_Out = vec4(c, 1.0);
            }
            """;
}
