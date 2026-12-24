package com.solarbiscuit.atmosphera.lumis.atmosphere;

import com.solarbiscuit.atmosphera.lumis.shadow.ShadowGlsl;

/**
 * Fragment sources of the light-shaft passes: GLSL 4.60 (after {@code GlslPrograms.header460()}, with the 4.60 fullscreen
 * vertex stage). The features that run them require OpenGL 4.6.
 */
final class ShaftGlsl {
    private static final String COMMON = """
            const float LUMIS_PI4 = 12.566371;
            // Camera-relative position of a main-buffer pixel, and its window depth.
            vec3 lumis_relDepth(mat4 invViewProj, ivec2 px, ivec2 size, float depth) {
                vec2 uv = (vec2(px) + 0.5) / vec2(size);
                vec4 p = invViewProj * vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                return p.xyz / p.w;
            }
            vec3 lumis_rel(sampler2D depthTex, mat4 invViewProj, ivec2 px, ivec2 size, out float depth) {
                depth = texelFetch(depthTex, px, 0).r;
                return lumis_relDepth(invViewProj, px, size, depth);
            }
            """;

    /** Underwater caustics shared by the march and the Snell-window ray mask (0.8.6). */
    private static final String CAUSTIC = """
            uniform vec4 u_Base[5];   // the 5 base waves: xy wave vector (radians per block), w phase at the camera now
                                      // (camera position and drift added on the CPU)
            // Caustics (0.8.6): the light the swell focuses, C = (sum of 5 drifting cosines)^2 / 2.5, mean 1, sparse
            // bright spots that become beams below. Expanded it is 25 cosines, so its mean along a straight stretch of
            // the surface has a closed form: each term times sinc(k . half-stretch). x is the stretch's middle and h its
            // half-length (camera-relative, on the surface); returns C's mean minus 1.
            // The march samples a step's caustics with this mean instead of at one point: sampling them at 6 points
            // per 40-block ray aliased, and the temporal history averaged that into a plain glow (0.8.2-0.8.5).
            // 0.13.1 (L1): the 25 terms (5 doubled waves, 10 sums, 10 differences) are built from the 5 base waves by the
            // angle-sum rules: 20 trig calls instead of 50, the same result up to rounding (the underwater march 6%
            // faster in the measurement build, shots identical).
            float lumis_causticMean(vec2 x, vec2 h) {
                float c[5];
                float s[5];
                float ca[5];
                float sa[5];
                float al[5];
                for (int i = 0; i < 5; i++) {
                    vec4 w = u_Base[i];
                    float th = dot(w.xy, x) + w.w;
                    c[i] = cos(th);
                    s[i] = sin(th);
                    al[i] = dot(w.xy, h);
                    ca[i] = cos(al[i]);
                    sa[i] = sin(al[i]);
                }
                float ac = 0.0;
                for (int i = 0; i < 5; i++) {
                    float a2 = 2.0 * al[i];
                    float sinc2 = abs(a2) < 1e-3 ? 1.0 : 2.0 * sa[i] * ca[i] / a2;
                    ac += 0.2 * (2.0 * c[i] * c[i] - 1.0) * sinc2;
                    for (int j = i + 1; j < 5; j++) {
                        float ap = al[i] + al[j];
                        float am = al[i] - al[j];
                        float sp = abs(ap) < 1e-3 ? 1.0 : (sa[i] * ca[j] + ca[i] * sa[j]) / ap;
                        float sm = abs(am) < 1e-3 ? 1.0 : (sa[i] * ca[j] - ca[i] * sa[j]) / am;
                        ac += 0.4 * ((c[i] * c[j] - s[i] * s[j]) * sp + (c[i] * c[j] + s[i] * s[j]) * sm);
                    }
                }
                return ac;
            }
            """;

    /**
     * Volumetric march into the low-resolution target: rgb in-scattered light, a transmittance.
     * <p>
     * 0.6.0 "Air": energy-conserving steps ({@code T (1 - e^(-rho ds))}, so LOW and HIGH step counts give the same
     * brightness), a two-lobe phase that follows the weather, air coloured by height, and block light glowing in the
     * mist from the light colour volume (it follows the game's own light, so it stops at walls). The sky cookie
     * (0.6.0-0.8.12) was removed in 0.8.13: it never showed (p99 under 3/255).
     */
    static final String MARCH = """
            uniform sampler2D u_Depth;
            uniform sampler2D lumis_Horizon;
            uniform sampler3D u_Hue;
            uniform sampler3D u_HueDim; // 0.8.1: darkness share of dark light (reads 0 while unset)
            uniform mat4 u_InvViewProj;
            uniform ivec4 u_Info;   // x: divisor, y: steps, z: debug view (0 off), w: 1 = sunlight on
            uniform vec4 u_Light;   // rgb: light colour with every strength applied
            uniform vec4 u_Medium;  // x: density at the base height, y: height scale, z: base height (world y), w: march limit
            uniform vec4 u_Shape;   // x: beam contrast (how much fully lit air is dimmed), y: beam gain
            uniform vec4 u_Phase;   // x: forward lobe g, y: back lobe g, z: back lobe share
            uniform vec4 u_TintLow; // rgb: air colour at the base height, w: 1 / blocks to the high colour
            uniform vec4 u_TintHigh;// rgb: air colour high up
            uniform vec4 u_Glow;    // x: block glow gain (0 off), y: glow reach (blocks from the camera)
            uniform vec4 u_Warm;    // 0.15.6: rgb: colour of neutral block light (flames) in the air, luminance 1
            uniform vec4 u_Temporal; // x: this frame's jitter offset (0 without temporal accumulation)
            uniform vec4 u_Water;   // x: 1 = camera under water, y: water surface above the camera (camera-relative y),
                                    // z: caustic strength
            uniform vec4 u_Absorb;  // rgb: water absorption per block without Torrente
            uniform vec4 u_Beam;    // x: haze (share of the mean light kept under water), y: beam gain, z: water gain
            out vec4 o_Out;
            uniform usampler3D lumis_OccTex; // 0.12.0: the near-field occupancy volume (unit 8)
            #ifdef LUMIS_GLASS
            uniform sampler3D lumis_OccTint; // 0.15.0: the stained glass transmittances (unit 6)
            #endif
            uniform vec4 u_Tail;     // 0.13.1 (L2): x highest caster (camera-relative y), y 1 when known
            uniform sampler2D u_LowDepthM; // 0.13.1 (L4): the low-resolution depth (g: window depth), made first
            """ + COMMON + CAUSTIC + ShadowGlsl.VIS_POINT + ShadowGlsl.OCC + ShadowGlsl.OCC_REFINE
            + com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader.GLSL + """

            // Under water (0.7.2) ------------------------------------------------------------------------------
            // Absorption per block: Torrente's water style when it is installed and running, else the default.
            vec3 lumis_waterAbsorb() {
                vec3 a = u_Absorb.rgb;
            #ifdef LUMIS_TORRENTE
                if (dot(torrente_Absorb.rgb, vec3(1.0)) > 0.0) a = torrente_Absorb.rgb;
            #endif
                return a;
            }
            // Water surface above q (camera-relative y): the column field's water top, or the surface found above the
            // camera where the field has no data.
            float lumis_waterSurface(vec3 q) {
                float top = atmos_waterTop(q);
                return top > -1e8 ? top - atmos_CameraPos.y : u_Water.y;
            }
            // The march under water: uniform scattering, sunlight that crossed the water above the point (along the
            // refracted sun, n = 1.33) and the way back to the eye loses colour per channel, and the surface's
            // caustics break it into moving beams. The scene is not dimmed (vanilla's water fog already is).
            vec4 lumis_underwater(vec3 dir, float len, float jitter, int steps, float phase) {
                // 0.8.5: 40% of the style's absorption. The styles' coefficients colour the water over the view
                // thickness, and vanilla's water fog already darkens what lies behind the beams; at full strength
                // only 1-10% of the light reached the eye 15 blocks down (Aurora), so no beam showed.
                vec3 absorb = lumis_waterAbsorb() * 0.4;
                vec3 L = lumis_Sun.xyz;
                float ly = sqrt(max(1.0 - (1.0 - L.y * L.y) / 1.7689, 0.0));
                float invLy = 1.0 / max(ly, 0.05);
                vec2 lxz = L.xz / 1.33;
                // The surface point a sample's sun ray crosses moves this much per block along the view (flat surface).
                vec2 drift = dir.xz - lxz * (dir.y * invLy);
                float sunUp = smoothstep(0.0, 0.08, L.y);
                vec3 acc = vec3(0.0);
                float transmit = 1.0;
                float invSteps = 1.0 / float(steps);
                for (int i = 0; i < steps; i++) {
                    float a = float(i) * invSteps;
                    float b = a + invSteps;
                    float s0 = len * a * a;
                    float ds = len * b * b - s0;
                    float s = s0 + ds * jitter;
                    vec3 p = dir * s;
                    float stepT = exp2(-1.442695 * u_Medium.x * ds);
                    float weight = transmit * (1.0 - stepT);
                    transmit *= stepT;
                    float vis = lumis_visPoint(p);
                    if (vis <= 0.0) continue;
                    float below = max(lumis_waterSurface(p) - p.y, 0.0);
                    vec3 path = exp(-absorb * (below * invLy + s));
                    // Caustics over the whole step (0.8.6), from its middle: haze (the mean, dimmed) plus the beams.
                    vec3 pm = dir * (s0 + 0.5 * ds);
                    float belowM = max(lumis_waterSurface(pm) - pm.y, 0.0);
                    vec2 surface = pm.xz + lxz * (belowM * invLy);
                    // Deep down the pattern blurs out (the waves' focus spreads), so it fades with depth (0.8.4: slower).
                    float k = u_Water.z * exp(-belowM * 0.025);
                    // Capped (0.8.8; 1.5x since 0.8.12, 6x the haze): seen end-on, one caustic spot lines up along the whole ray towards
                    // the sun and made a white disc there.
                    float c = clamp(u_Beam.x + u_Beam.y * k * lumis_causticMean(surface, drift * (0.5 * ds)), 0.0, 1.5);
                    acc += (weight * vis * c) * path;
                }
                // 0.8.8: the haze/beam split replaces air's beam contrast (in open water it only dimmed everything),
                // and the water gets its own gain: with a nearly even phase and absorption along the way the light
                // scattered under water was about 0.2% of the sunlight, so beams swung by under 1/255.
                acc *= u_Beam.z;
                return vec4(u_Light.rgb * acc * (phase * sunUp), 1.0);
            }

            // Block light in the air at q (camera-relative): the light colour volume's colour (luminance 1) times
            // its static level squared, faded towards the volume's edge like the terrain tint.
            vec3 lumis_glow(vec3 q) {
                vec2 half_ = 0.5 / lumis_HueMix.xy;
                float fade = (1.0 - smoothstep(half_.x - 26.0, half_.x - 12.0, max(abs(q.x), abs(q.z))))
                        * (1.0 - smoothstep(half_.y - 26.0, half_.y - 12.0, abs(q.y)));
                if (fade <= 0.0) return vec3(0.0);
                vec4 h = textureLod(u_Hue, (q + atmos_CameraPos.xyz) * lumis_HueMix.xyx, 0.0);
                if (h.b <= 0.02) return vec3(0.0);
                float level = h.a / h.b;
                // 0.14.0 (R-4): the colour fades towards the edge of a light's reach, as on terrain (HueGlsl lumis_edge).
                float edge = 1.0 - lumis_HueEdge.x * (1.0 - smoothstep(0.0, lumis_HueEdge.y, level * 15.0));
                vec2 hue = (h.rg / h.b - 0.5) * 4.0;
                vec2 ch = hue * (lumis_HueMix.w * edge);
                float tmp = 1.0 - ch.y;
                vec3 tint = max(vec3(tmp + ch.x, 1.0 + ch.y, tmp - ch.x), 0.0);
                // 0.15.6 (LR-8): tints are relative to a torch, which terrain gets warm from the lightmap. The air does
                // not go through it, so flames glowed pure white: neutral light takes the warm colour here. By the
                // light's own colour, not the one faded towards the edge, so a blue light does not turn orange there.
                tint *= mix(u_Warm.rgb, vec3(1.0), smoothstep(0.05, 0.4, length(hue)));
                tint /= max(dot(tint, vec3(0.2126, 0.7152, 0.0722)), 0.05);
                // Dark light (0.8.1) does not glow: its share of the light dims the glow.
                // 0.18.1 (AP-11): read only while there is any (lumis_HueFar.w: its strength, 0 without).
                if (lumis_HueFar.w > 0.0) {
                    tint *= 1.0 - clamp(textureLod(u_HueDim, (q + atmos_CameraPos.xyz) * lumis_HueMix.xyx, 0.0).r / h.b, 0.0, 1.0)
                            * lumis_HueFar.w;
                }
                return tint * (level * level * fade * smoothstep(0.02, 0.4, h.b));
            }

            void main() {
                ivec2 size = textureSize(u_Depth, 0);
                ivec2 px = min(ivec2(gl_FragCoord.xy) * u_Info.x + u_Info.x / 2, size - 1);
                // 0.13.1 (L4): the window depth from the low-resolution depth (made first, the same texels), not a
                // scattered read of the full-resolution depth.
                float depth = texelFetch(u_LowDepthM, ivec2(gl_FragCoord.xy), 0).g;
                vec3 rel = lumis_relDepth(u_InvViewProj, px, size, depth);
                float dist = length(rel);
                vec3 dir = rel / max(dist, 1e-4);
                // Sky pixels march to the limit, so beams show against the sky.
                float len = depth >= 1.0 ? u_Medium.w : min(dist, u_Medium.w);
                if (depth >= 1.0) {
                    // 0.13.11: but not through Distant Horizons terrain (not in the scene depth): b is its view depth,
                    // turned into a distance along this ray (rel is on the far plane here).
                    float lumisLodView = texelFetch(u_LowDepthM, ivec2(gl_FragCoord.xy), 0).b;
                    if (lumisLodView > 0.0) {
                        len = min(len, lumisLodView * dist / (atmos_Proj.y / (1.0 + atmos_Proj.x)));
                    }
                }
                if (u_Info.z == 1) {
                    // Debug: march length (red), window depth (green), sky (blue).
                    o_Out = vec4(len / u_Medium.w, depth, depth >= 1.0 ? 1.0 : 0.0, 1.0);
                    return;
                }
                if (u_Info.z == 2) {
                    // Debug: sun visibility 8 blocks along the ray (or at the surface when nearer).
                    o_Out = vec4(vec3(lumis_visPoint(dir * min(len, 8.0))), 1.0);
                    return;
                }
                // Two lobes: the forward glow around the sun plus a weak back lobe, so beams still show looking away
                // from it. Their g and mix follow the weather (set on the CPU). Once per pixel.
                float c = dot(dir, lumis_Sun.xyz);
                float lobes = mix(atmos_henyeyGreenstein(c, u_Phase.x), atmos_henyeyGreenstein(c, -u_Phase.y), u_Phase.z);
                float phase = mix(1.0 / LUMIS_PI4, lobes, 0.7);
                bool sunOn = u_Info.w != 0;
                bool glow = u_Glow.x > 0.0;
                // 0.7.1: with temporal accumulation the offset moves every frame (golden-ratio sequence), so the
                // history averages different sample positions: more effective steps than are marched per frame.
                float jitter = fract(atmos_ign(gl_FragCoord.xy) + u_Temporal.x);
                if (u_Water.x > 0.5) {
                    // 0.8.17: two thirds of air's steps (MEDIUM 4 per frame with temporal): the box-filtered caustics
                    // cover each whole step, so fewer, longer steps keep the beams (measured in one session at 1440p).
                    int wMax = max(2, (u_Info.y * 2 + 1) / 3);
                    int wSteps = clamp(int(ceil(float(wMax) * sqrt(len / u_Medium.w))), min(2, wMax), wMax);
                    // Under water (0.8.11) a broad lobe of its own (g 0.3), about 1.5x the even level towards the sun: air's forward
                    // lobe (g about 0.85), even at 5% of the phase, made a white disc at the refracted sun.
                    float waterPhase = mix(1.0 / LUMIS_PI4, atmos_henyeyGreenstein(c, 0.3), 0.3);
                    o_Out = lumis_underwater(dir, len, jitter, wSteps, waterPhase);
                    return;
                }
                // Steps follow the ray length (0.6.7): the steps are energy-conserving, so the count no longer changes
                // brightness, and a ray that ends at a wall a few blocks away does not need the full count. sqrt keeps
                // mid-length rays near it; sky pixels (len = limit) keep all of them.
                int steps = clamp(int(ceil(float(u_Info.y) * sqrt(len / u_Medium.w))), min(2, u_Info.y), u_Info.y);
                float inscatter = 0.0;
                vec3 inscatterTint = vec3(0.0);
                vec3 glowLight = vec3(0.0);
                float unshadowed = 0.0;
                float transmit = 1.0;
                // Quadratic step spacing: short steps near the eye, where shafts are seen best.
                float invSteps = 1.0 / float(steps);
                float heightToLog2 = -1.442695 / u_Medium.y;
                float eyeHeight = atmos_CameraPos.y - u_Medium.z;
                for (int i = 0; i < steps; i++) {
                    float a = float(i) * invSteps;
                    float b = a + invSteps;
                    float s0 = len * a * a;
                    float ds = len * b * b - s0;
                    float sMid = s0 + 0.5 * ds;
                    vec3 p = dir * (s0 + ds * jitter);
                    // Density at the middle of the step, not at the jittered point: the transmittance (which dims the
                    // scene) then has no per-pixel noise. Only the sun visibility below is jittered.
                    float above = dir.y * sMid + eyeHeight;
                    float rho = u_Medium.x * exp2(max(above, 0.0) * heightToLog2);
                    // Energy-conserving step: the light a step scatters is the share of the remaining light it takes
                    // out, T (1 - e^(-rho ds)), exact for a constant density over the step. The Riemann sum used
                    // before (T rho ds) grows with the step length, so fewer steps or thicker mist over-brightened.
                    float stepT = exp2(-1.442695 * rho * ds);
                    float weight = transmit * (1.0 - stepT);
                    // High in thin air a step adds nothing visible: skip its fetches.
                    if (weight > 1e-5) {
                        if (sunOn) {
                            // 0.13.1 (L2): nothing casts a shadow above the highest caster: no horizon-map fetch there
                            // (the open-sky march 0.002-0.003 ms faster).
                            float vis = 1.0;
                            float blockerDist = 0.0;
                            bool underOwn = false;
                            if (!(u_Tail.y > 0.5 && p.y > u_Tail.x)) {
                                float nearW;
                                vis = lumis_visPointInfo(p, blockerDist, underOwn, nearW);
                            }
                            // 0.12.0: near the camera, the occupancy walk lets beams through windows and roof holes
                            // (0.13.1: within 24 blocks, was 32; 0.14.4: not where the blocker is beyond the walk).
                            bool walk = underOwn || blockerDist <= lumis_OccMod.w + 1.5;
            #ifdef LUMIS_GLASS
                            // 0.15.0: beams take the colour of stained glass they came through.
                            vec3 glass = vec3(1.0);
                            walk = walk || lumis_glassAhead(p, lumis_Sun.xyz, lumis_OccMod.w);
            #endif
                            if (sMid < 24.0 && walk) {
                                vis = lumis_occRefine(p, vis, lumis_OccMod.w);
            #ifdef LUMIS_GLASS
                                glass = mix(vec3(1.0), lumis_occGlass.rgb, lumis_GlassMax.w); // 0.15.10: the setting
            #endif
                            }
                            vec3 tint = mix(u_TintLow.rgb, u_TintHigh.rgb, clamp(above * u_TintLow.w, 0.0, 1.0));
            #ifdef LUMIS_GLASS
                            tint *= glass;
            #endif
                            inscatter += weight * vis;
                            inscatterTint += (weight * vis) * tint;
                        }
                        // 0.15.6 (LR-8): jittered like the sun's sample. At the fixed middle of each step a light swelled
                        // and faded as it passed the steps' middles while walking (0.4 to 1.8 times its true glow). A long
                        // step takes two, half a step apart: a light reaches 14 blocks, and far steps are longer.
                        if (glow && s0 < u_Glow.y) {
                            vec3 g = lumis_glow(p);
                            if (ds > 4.0) {
                                g = 0.5 * (g + lumis_glow(dir * (s0 + ds * fract(jitter + 0.5))));
                            }
                            glowLight += weight * g;
                        }
                    }
                    unshadowed += weight;
                    transmit *= stepT;
                    if (transmit < 0.01) {
                        break;
                    }
                }
                // Beam contrast: dim the light by the lit share of the ray. Air lit all the way (open sky, the uniform
                // glow towards the sun) loses the most; a beam crossing shade is mostly unlit air and keeps nearly all
                // of its light, so beams stand out from the haze instead of drowning in it.
                float litShare = inscatter / max(unshadowed, 1e-6);
                vec3 rays = inscatterTint * ((1.0 - u_Shape.x * litShare) * u_Shape.y);
                // Block light scatters evenly (no strong forward lobe from a lamp a few blocks away).
                o_Out = vec4(u_Light.rgb * rays * phase + glowLight * (u_Glow.x / LUMIS_PI4), transmit);
                if (u_Info.z == 3) {
                    // Debug: in-scattered light x10, ignoring colour and phase; plus the raw block glow.
                    o_Out = vec4(vec3(inscatter * 10.0) + glowLight, 1.0);
                }
            }
            """;

    /**
     * Temporal resolve (0.7.1, lib 0.6.0 reprojection): this frame's low-resolution light blended with last frame's,
     * reprojected for camera motion (Minecraft has no motion vectors; moving entities are clamped). History is
     * clamped to the 3x3 neighbourhood of the current frame, light and transmittance alike (audit R12), so it never
     * holds a beam where there is none now; alpha 0.25. History is ignored after a cut (lib: not continuous).
     * <p>
     * 0.14.1 (LR-2): the box only takes neighbours at about the same view depth (the same side of a silhouette, as
     * Atmosphera's former cloud resolve), as their mean +- 1.25 sigma inside their min/max, widened by a quarter. With all nine
     * neighbours in it, a block's edge texels took the sky's history (its haze, and the dimming the transmittance gives)
     * while the camera moved, so blocks looked outlined: more contrast moving than still. Texels on a silhouette keep
     * less history (alpha 0.5), and so does fast motion (0.25 up to 0.4 at 4 low-resolution texels a frame).
     */
    static final String RESOLVE = """
            uniform sampler2D u_Cur;
            uniform sampler2D u_Hist;
            uniform sampler2D u_Depth;
            uniform mat4 u_InvViewProj;
            uniform ivec4 u_Info;   // x: divisor, y: 1 = history valid
            uniform sampler2D u_LowDepthR; // 0.13.1 (L4): the low-resolution depth (r: view depth, g: window depth)
            out vec4 o_Out;
            """ + COMMON + com.solarbiscuit.atmosphera.lib.gpu.PostPasses.REPROJECT_GLSL + """
            void main() {
                ivec2 px = ivec2(gl_FragCoord.xy);
                ivec2 lowSize = textureSize(u_Cur, 0);
                vec4 cur = texelFetch(u_Cur, px, 0);
                if (u_Info.y == 0 || atmos_CameraDelta.w < 0.5) {
                    o_Out = cur;
                    return;
                }
                // 0.14.1 (LR-2): same-side neighbours only (view depth within about 20%; sky is 1e5), variance box.
                // 0.14.4: the same test on a ratio (|ln dQ - ln dC| > 0.2 is dQ > dC e^0.2 or dQ < dC e^-0.2), without
                // the ten logarithms a texel.
                vec2 centre = texelFetch(u_LowDepthR, px, 0).rg;
                float dHi = max(centre.r, 0.05) * 1.2214028;
                float dLo = max(centre.r, 0.05) * 0.81873075;
                bool edge = false;
                vec4 lo = cur;
                vec4 hi = cur;
                vec4 m1 = vec4(0.0);
                vec4 m2 = vec4(0.0);
                float n = 0.0;
                for (int j = -1; j <= 1; j++) {
                    for (int i = -1; i <= 1; i++) {
                        ivec2 q = clamp(px + ivec2(i, j), ivec2(0), lowSize - 1);
                        float dQ = max(texelFetch(u_LowDepthR, q, 0).r, 0.05);
                        if (dQ > dHi || dQ < dLo) {
                            edge = true;
                            continue;
                        }
                        vec4 s = texelFetch(u_Cur, q, 0);
                        lo = min(lo, s);
                        hi = max(hi, s);
                        m1 += s;
                        m2 += s * s;
                        n += 1.0;
                    }
                }
                vec4 mean = m1 / n;
                vec4 sigma = sqrt(max(m2 / n - mean * mean, vec4(0.0)));
                vec4 boxLo = max(lo, mean - 1.25 * sigma);
                vec4 boxHi = min(hi, mean + 1.25 * sigma);
                vec4 spread = (boxHi - boxLo) * 0.125;
                boxLo -= spread;
                boxHi += spread;
                ivec2 size = textureSize(u_Depth, 0);
                ivec2 fpx = min(px * u_Info.x + u_Info.x / 2, size - 1);
                // 0.13.1 (L4): from the low-resolution depth (the resolve 0.002 ms faster).
                float depth = centre.g;
                vec3 rel = lumis_relDepth(u_InvViewProj, fpx, size, depth);
                float sky = depth >= 1.0 ? 1.0 : 0.0;
                vec3 at = sky > 0.5 ? normalize(rel) : rel;
                vec2 uv = atmos_reproject(at, sky);
                // 0.18.0 (A-019): behind last frame's camera (clip w at or under 0) the division mirrors the point back
                // into the screen. Written so that a NaN fails too.
                float wasW = dot(vec4(atmos_PrevViewProj[0].w, atmos_PrevViewProj[1].w, atmos_PrevViewProj[2].w,
                        atmos_PrevViewProj[3].w), vec4(at + atmos_CameraDelta.xyz * (1.0 - sky), 1.0 - sky));
                if (!(wasW > 0.0 && all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0))))) {
                    o_Out = cur;
                    return;
                }
                // 0.14.3: uv is a full-screen position; the history texture is ceil(size / div) wide, so a texel's
                // centre sits at uv * size / div in texels. Sampling it at uv * lowSize read history up to 0.75 texel off
                // whenever the window size was not a multiple of the divisor (a constant smear, larger while moving).
                // 0.18.0 (A-021): and minus how far the pixel this texel stands for (fpx) lies from the middle of the texel
                // (0.125 texel at a divisor of 4): a still picture's history moved by that much every frame, a slow blur.
                vec2 histTexel = uv * vec2(size) / float(u_Info.x)
                        - ((vec2(fpx) + 0.5) / float(u_Info.x) - (vec2(px) + 0.5));
                vec4 hist = clamp(textureLod(u_Hist, histTexel / vec2(lowSize), 0.0), boxLo, boxHi);
                // Motion this frame in low-resolution texels (moving and turning alike).
                float moved = length(histTexel - (vec2(px) + 0.5));
                float alpha = edge ? 0.5 : mix(0.25, 0.4, clamp(moved * 0.25, 0.0, 1.0));
                o_Out = mix(hist, cur, alpha);
            }
            """;

    /**
     * Sun-ray mask (screen rays, pass 1 of 3), at the shafts' low resolution inside the box around the sun: the share
     * of open sky in this pixel's block of the full-resolution depth (every texel, 4 at a time with
     * {@code textureGather}, so thin gaps in leaves count), weighted by a bright core around the sun's disc plus a
     * faint floor. Leaves or a ridge covering part of the core leave dark texels here, which the blur passes turn
     * into streaks.
     */
    static final String RAY_MASK = """
            layout(binding = 12) uniform sampler2D u_Depth;
            uniform ivec4 u_Info;   // x: divisor
            uniform vec4 u_SunPos;  // xy: sun position (0..1 screen), z: width / height
            uniform vec4 u_Ray;     // x: core radius (fraction of the height), y: sky floor
            out vec4 o_Out;

            void main() {
                vec2 size = vec2(textureSize(u_Depth, 0));
                int div = u_Info.x;
                int gathers = (div + 1) / 2; // 0.18.0 (A-006): rounded up, an odd divisor missed a row and a column
                vec2 base = floor(gl_FragCoord.xy) * float(div);
                float sky = 0.0;
                for (int j = 0; j < gathers; j++) {
                    for (int i = 0; i < gathers; i++) {
                        // The shared corner of a 2x2 texel group: one gather returns all four depths.
                        vec4 d = textureGather(u_Depth, (base + vec2(2 * i, 2 * j) + 1.0) / size, 0);
                        sky += dot(step(vec4(1.0), d), vec4(1.0));
                    }
                }
                sky /= float(gathers * gathers * 4);
                // 0.16.1 VU-4: gap contrast: the open share squared, so a block half covered by leaves gives a
                // quarter, and the streaks between gaps stay dark instead of a gray veil.
                sky *= sky;
                vec2 uv = gl_FragCoord.xy * float(div) / size;
                vec2 toSun = (u_SunPos.xy - uv) * vec2(u_SunPos.z, 1.0);
                float core = exp(-dot(toSun, toSun) / (u_Ray.x * u_Ray.x));
                o_Out = vec4(sky * (core + u_Ray.y), 0.0, 0.0, 1.0);
            }
            """;

    /**
     * Snell-window ray mask (0.8.7, under water; pass 1 of 3 like {@link #RAY_MASK}): looking up from under water the
     * sky shows through a window in the surface, within about 48.6 degrees of straight up (beyond it the surface
     * reflects). Each low-resolution texel counts the share of its full-resolution depth texels that reach the water
     * surface (the flat plane above the camera); kelp, rock or a mob in front of it stay dark and cut streaks. That
     * share is weighted by the surface caustics and a core around the refracted sun, where the beams converge.
     */
    static final String RAY_MASK_WATER = """
            layout(binding = 12) uniform sampler2D u_Depth;
            uniform ivec4 u_Info;   // x: divisor
            uniform vec4 u_SunPos;  // xy: refracted sun (0..1 screen), z: width / height
            uniform vec4 u_Ray;     // x: core radius (fraction of the height), y: floor, z: caustic weight
            uniform mat4 u_InvViewProj;
            uniform mat4 u_ViewProj;
            uniform vec4 u_Surface; // x: water surface above the camera (camera-relative y)
            out vec4 o_Out;
            """ + CAUSTIC + """
            float lumis_linear(float d) {
                return d >= 1.0 ? 1e5 : atmos_Proj.y / ((d * 2.0 - 1.0) + atmos_Proj.x);
            }

            void main() {
                vec2 size = vec2(textureSize(u_Depth, 0));
                int div = u_Info.x;
                vec2 uv = gl_FragCoord.xy * float(div) / size;
                vec4 far = u_InvViewProj * vec4(uv * 2.0 - 1.0, 1.0, 1.0);
                vec3 dir = normalize(far.xyz / far.w);
                float window = smoothstep(0.62, 0.70, dir.y);
                if (window <= 0.0 || u_Surface.x <= 0.0) {
                    o_Out = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                // Where this texel's ray meets the surface, and how far that is in view depth (clip w).
                vec3 q = dir * (u_Surface.x / dir.y);
                float plane = (u_ViewProj * vec4(q, 1.0)).w;
                float tolerance = 0.06 * plane + 0.4;
                int gathers = (div + 1) / 2; // 0.18.0: rounded up (see RAY_MASK)
                vec2 base = floor(gl_FragCoord.xy) * float(div);
                float open = 0.0;
                for (int j = 0; j < gathers; j++) {
                    for (int i = 0; i < gathers; i++) {
                        vec4 d = textureGather(u_Depth, (base + vec2(2 * i, 2 * j) + 1.0) / size, 0);
                        vec4 lin = vec4(lumis_linear(d.x), lumis_linear(d.y), lumis_linear(d.z), lumis_linear(d.w));
                        open += dot(step(vec4(plane - tolerance), lin), vec4(1.0));
                    }
                }
                open /= float(gathers * gathers * 4);
                // Only the bright caustic spots (0.8.8): the blur turns them into streaks; the whole pattern gave a wash.
                float caustic = max(lumis_causticMean(q.xz, vec2(0.0)) - 0.5, 0.0);
                vec2 toSun = (u_SunPos.xy - uv) * vec2(u_SunPos.z, 1.0);
                float core = exp(-dot(toSun, toSun) / (u_Ray.x * u_Ray.x));
                o_Out = vec4(open * window * (caustic * u_Ray.z) * (core + u_Ray.y), 0.0, 0.0, 1.0);
            }
            """;

    /**
     * Sun-ray blur (passes 2-3): 12 bilinear taps of the previous pass on the way to the sun, covering 1/12, then all
     * of the way. Nested, the two passes average 12 x 12 = 144 points between the pixel and the sun from 24 taps of a
     * small R16F texture: smooth rays without the grain of jittered samples. The last pass turns the average into
     * light (soft cap, falloff around the sun). 0.14.1 (LR-1): in the air the first pass's taps start at a per-pixel
     * offset (interleaved gradient noise), so neighbouring pixels do not share one evenly spaced comb of points (it drew
     * the rays as hard spokes), and the last pass weighs its taps by a decay from the pixel out to the sun.
     */
    static final String RAY_BLUR = """
            layout(binding = 13) uniform sampler2D u_Src;
            uniform ivec4 u_Info;   // x: 1 = last pass (write light), y: taps, z: debug view (0 off)
            uniform vec4 u_SunPos;  // xy: sun position (0..1 screen), z: width / height, w: reach (fraction of the height)
            uniform vec4 u_Step;    // x: share of the way to the sun this pass covers, y: exposure, z: 1 = jitter the
                                    // taps (0.14.1), w: weight of each tap relative to the one before (1 = even)
            uniform vec4 u_Light;   // rgb: light colour with every strength applied
            uniform vec4 u_Tint;    // rgb: water absorption per block without Torrente, w: blocks of water the rays
                                    // cross (0 above water)
            uniform vec4 u_Map;     // xy: this texture's uv per screen uv (0.18.0, A-021): it is ceil(size / divisor) wide, so
                                    // the two differ when the window is no multiple of the divisor
            out vec4 o_Out;

            void main() {
                vec2 uv = gl_FragCoord.xy / (vec2(textureSize(u_Src, 0)) * u_Map.xy);
                vec2 toSun = u_SunPos.xy - uv;
                int taps = u_Info.y;
                vec2 stepUv = toSun * (u_Step.x / float(taps));
                float jit = u_Step.z > 0.0 ? atmos_ign(gl_FragCoord.xy) : 0.0;
                float acc = 0.0;
                float wSum = 0.0;
                float w = 1.0;
                for (int i = 0; i < taps; i++) {
                    acc += w * texture(u_Src, (uv + stepUv * (float(i) + jit)) * u_Map.xy).r;
                    wSum += w;
                    w *= u_Step.w;
                }
                acc /= wSum;
                if (u_Info.x == 0) {
                    o_Out = vec4(acc, 0.0, 0.0, 1.0);
                    return;
                }
                float fall = 1.0 - smoothstep(0.0, u_SunPos.w, length(toSun * vec2(u_SunPos.z, 1.0)));
                // Soft cap: linear for faint rays, no white blob where the whole core is open.
                float rays = (1.0 - exp(-acc * u_Step.y)) * fall;
                // Under water (0.8.13): coloured by the water they cross, in Torrente's style when it is installed
                // (the march's 40%, as the march colours its light).
                vec3 absorb = u_Tint.rgb;
            #ifdef LUMIS_TORRENTE
                if (dot(torrente_Absorb.rgb, vec3(1.0)) > 0.0) absorb = torrente_Absorb.rgb;
            #endif
                o_Out = vec4(u_Light.rgb * exp(-0.4 * absorb * u_Tint.w) * rays, 1.0);
                if (u_Info.z != 0) {
                    // Debug: ray strength (red), averaged mask (green), falloff around the sun (blue).
                    o_Out = vec4(rays, acc, fall, 1.0);
                }
            }
            """;

    /**
     * Low-resolution view depth (0.8.15): the depth texel the march and the composite's weights use for each
     * low-resolution texel ({@code px * div + div / 2}), as linear view depth (sky 1e5), so the composite gathers four
     * of them in one fetch instead of four scattered full-resolution reads.
     */
    static final String DEPTH_DOWN = """
            uniform sampler2D u_Depth;
            uniform ivec4 u_Info;   // x: divisor
            out vec4 o_Out;

            void main() {
                ivec2 size = textureSize(u_Depth, 0);
                ivec2 px = min(ivec2(gl_FragCoord.xy) * u_Info.x + u_Info.x / 2, size - 1);
                float d = texelFetch(u_Depth, px, 0).r;
                // 0.13.11: b is the view depth of LOD terrain that is not in the scene depth (Distant Horizons; lib
                // LodHost), 0 where there is none. Only the march reads it, so r and g stay as they were.
                float lumisLod = d >= 1.0 ? atmos_lodDistance((vec2(px) + 0.5) / vec2(size)) : 1e9;
                // 0.13.1: g keeps the window depth (L4: the march and the resolve read it here).
                o_Out = vec4(d >= 1.0 ? 1e5 : atmos_Proj.y / ((d * 2.0 - 1.0) + atmos_Proj.x), d,
                        lumisLod < 1e8 ? lumisLod : 0.0, 1.0);
            }
            """;

    /**
     * Full-resolution composite with a depth-aware upsample. 0.6.4: the pass reads its own pixel of the scene (after a
     * texture barrier) and writes {@code base + min(light * sqrt(1 - base), cap * (1 - base))}, base = scene x
     * transmittance: dark and mid tones get nearly all of the light, bright pixels at most a share of their headroom,
     * so skybox clouds, snow and the sun's disc never clip. Pixels the shafts leave unchanged are discarded before any
     * depth read.
     * Depth weights use linear view depth from {@code atmos_Proj} (a divide per tap instead of a matrix).
     */
    static final String COMPOSITE = """
            uniform sampler2D u_Low;
            uniform sampler2D u_Depth;
            uniform sampler2D u_Scene;  // the colour this pass writes: each pixel reads only itself (texture barrier)
            uniform sampler2D u_LowDepth; // 0.8.15: view depth of the texels the march used (q * div + div / 2)
            uniform vec4 u_Tone;        // x: share of a pixel's headroom the light may fill at most, y: march limit
                                        // (blocks; 0 for screen rays)
            uniform ivec4 u_Info;   // x: divisor
            uniform vec4 u_Mix;     // x: how much the transmittance darkens the scene (mist), y: 1 = debug (replace the scene),
                                    // z: ambient strength (mist lit by the sky: fog colour x eye sky light)
            out vec4 o_Out;

            float lumis_viewDepth(ivec2 px) {
                float d = texelFetch(u_Depth, px, 0).r;
                return d >= 1.0 ? 1e5 : atmos_Proj.y / ((d * 2.0 - 1.0) + atmos_Proj.x);
            }

            void main() {
                ivec2 size = textureSize(u_Depth, 0);
                ivec2 lowSize = textureSize(u_Low, 0);
                ivec2 px = ivec2(gl_FragCoord.xy);
                int div = u_Info.x;
                vec2 lowPos = (vec2(px) + 0.5) / float(div) - 0.5;
                ivec2 base = ivec2(floor(lowPos));
                vec2 f = lowPos - vec2(base);
                ivec2 q00 = clamp(base, ivec2(0), lowSize - 1);
                ivec2 q11 = clamp(base + ivec2(1), ivec2(0), lowSize - 1);
                ivec2 q10 = ivec2(q11.x, q00.y);
                ivec2 q01 = ivec2(q00.x, q11.y);
                vec4 s00 = texelFetch(u_Low, q00, 0);
                vec4 s10 = texelFetch(u_Low, q10, 0);
                vec4 s01 = texelFetch(u_Low, q01, 0);
                vec4 s11 = texelFetch(u_Low, q11, 0);
                // Nothing to add and nothing to dim here: leave the pixel alone (no depth reads, no blend).
                vec3 hi = max(max(s00.rgb, s10.rgb), max(s01.rgb, s11.rgb));
                float lowT = min(min(s00.a, s10.a), min(s01.a, s11.a));
                if (u_Mix.y < 0.5 && max(hi.r, max(hi.g, hi.b)) < 0.002 && (u_Mix.x <= 0.0 || lowT > 0.998)) {
                    discard;
                }
                // 0.8.15: the four texels' view depths in one gather of the low-resolution depth (stored once per
                // frame) instead of four scattered full-resolution reads. Where they agree the light is smooth here:
                // plain bilinear, without reading this pixel's depth. Near edges the depth-aware weights as before.
                // Gather order: x (i0, j1), y (i1, j1), z (i1, j0), w (i0, j0); the edge clamp matches the clamp above.
                vec4 wts = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y);
                vec4 ld = textureGather(u_LowDepth, (vec2(base) + 1.0) / vec2(lowSize), 0).wzxy;
                float nearD = min(min(ld.x, ld.y), min(ld.z, ld.w));
                float farD = max(max(ld.x, ld.y), max(ld.z, ld.w));
                // 0.14.3: also wherever a tap is sky. Four sky taps around a thin block edge (a leaf, a fence, the rim of
                // a log) agree with each other, so the fast path gave that edge the sky's mist, lit to the march limit:
                // single bright pixels along outlines near the sun, crawling as the edge crossed texels in motion.
                float scale = 1.0;
                if (farD - nearD >= 0.05 * nearD + 0.5 || farD >= 5e4) {
                    float d = lumis_viewDepth(px);
                    float tolerance = 0.05 * d + 0.5;
                    vec4 match = exp(-abs(ld - d) / tolerance);
                    if (max(max(match.x, match.y), max(match.z, match.w)) > 0.05) {
                        wts *= match;
                    } else {
                        // 0.14.3: no tap at this pixel's depth (the old 1e-3 floor blended all four, sky included). The
                        // tap nearest in depth, its light shortened to this pixel's ray when that tap marched further
                        // (thin mist: light grows with the length, transmittance falls exponentially).
                        vec4 err = abs(ld - d);
                        float best = min(min(err.x, err.y), min(err.z, err.w));
                        wts = vec4(equal(err, vec4(best)));
                        float tapLen = min(dot(wts, ld) / dot(wts, vec4(1.0)), u_Tone.y > 0.0 ? u_Tone.y : 1e9);
                        scale = u_Tone.y > 0.0 && d < tapLen ? max(d, 0.0) / tapLen : 1.0;
                    }
                }
                vec4 v = (s00 * wts.x + s10 * wts.y + s01 * wts.z + s11 * wts.w) / max(dot(wts, vec4(1.0)), 1e-6);
                v = vec4(v.rgb * scale, pow(max(v.a, 1e-6), scale)); // never pow(0, 0) (0.18.0, A-019)
                float t = mix(1.0, v.a, u_Mix.x);
                // The mist scatters sky light too, not only sunlight: what it takes from the scene comes back as the
                // fog colour (Atmospherics' colour, dark at night), so thick low mist turns hazy, not grey.
                vec3 ambient = (1.0 - t) * atmos_FogColor.rgb * u_Mix.z;
                if (u_Mix.y > 0.5) {
                    o_Out = vec4(v.rgb, 1.0);
                    return;
                }
                // Soft add: light x sqrt(headroom), never more than a share of the headroom. A mid tone at 0.35 keeps
                // about 80% of the light; a cloud at 0.92 gets at most +0.05; white stays white (the sun's disc).
                vec3 scene = texelFetch(u_Scene, px, 0).rgb;
                // 0.19.3: a white sky pixel is the sun, eight times brighter than the picture can say: thin mist dims nothing one
                // could see there (it turned the sun's core light gray), thick mist does.
                float hot = farD >= 5e4 ? smoothstep(0.97, 1.0, min(scene.r, min(scene.g, scene.b))) : 0.0;
                vec3 dimmed = min(scene * (t * (1.0 + 7.0 * hot)), max(scene, vec3(t)));
                vec3 head = max(1.0 - dimmed, 0.0);
                vec3 add = min((v.rgb + ambient) * sqrt(head), head * u_Tone.x);
                o_Out = vec4(dimmed + add, 1.0);
            }
            """;

    private ShaftGlsl() {
    }
}
