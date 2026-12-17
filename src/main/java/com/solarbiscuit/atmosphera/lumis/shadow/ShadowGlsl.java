package com.solarbiscuit.atmosphera.lumis.shadow;

/**
 * GLSL side of the sun shadows.
 * <ul>
 *   <li>{@link #VIS_POINT}: {@code lumis_visPoint(q)}, the sun visibility of any camera-relative point (a surface
 *       sample already moved off its surface, or a point in the air). Needs the AtmosFrame block (the Lumis shadow
 *       slots, {@code atmos_CameraPos}) and {@code uniform sampler2D lumis_Horizon}. Shared by the terrain programs
 *       and the light-shaft march.</li>
 *   <li>{@link #FRAG_DECL}: the terrain contract, declared in every pass (order 5, before other mods' snippets), so any
 *       feature can test {@code #ifdef ATMOS_SUN_SHADOW} and call {@code atmos_sunVisibility}: Lumis's sun shading,
 *       Torrente's water glints and caustics.</li>
 * </ul>
 */
public final class ShadowGlsl {
    public static final String VIS_POINT = com.solarbiscuit.atmosphera.lumis.Radiance.GLSL + """
            // Visibility against one column's shadow line at world xz (the point's own column, or a neighbor's for
            // VU-11), for a receiver at world height wy. One texel fetch. dist: the columns to the blocker whose
            // shadow line decides there; own: a caster above in that column (its top in 1/16 blocks over the window
            // floor), 0 without.
            float lumis_columnVis(vec2 xz, float wy, out float dist, out float own) {
                ivec2 texel = ivec2(floor(xz)) & ivec2(int(lumis_ShadowWin.z) - 1);
                vec2 h = texelFetch(lumis_Horizon, texel, 0).rg;
                own = floor(h.y / 256.0);
                dist = h.y - own * 256.0;
                // Shadow height at this point: the column-center value moved along the sun direction, then corrected
                // from the build's sun angle to the current one for the dominant blocker (dist columns away), so
                // shadow ends glide between builds instead of stepping.
                float along = dot(fract(xz) - 0.5, lumis_ShadowSun.xy);
                float s = h.x + along * lumis_ShadowSun.z
                        - max(dist - 0.5 - along, 0.0) * (lumis_ShadowMix.z - lumis_ShadowSun.z);
                if (lumis_rad(2)) {
                    // 0.16.0 VU-10 (bit 2): world-locked micro-relief: the receiver height wobbles by up to 0.065
                    // blocks, more with a distant blocker, so long straight edges do not read as ruled lines.
                    float relief = sin(xz.x * 7.3 + sin(xz.y * 5.1) * 1.4) * sin(xz.y * 6.9 - sin(xz.x * 4.7) * 1.3);
                    wy += relief * clamp(dist * 0.014, 0.0, 0.065);
                }
                if (lumis_rad(1)) {
                    // 0.16.0 VU-10 (bit 1): contact-hardened penumbra (tight at the blocker's foot, widening with its
                    // distance a little faster than linearly) and a Hermite edge instead of the linear ramp.
                    float pen = 0.025 + pow(max(dist - 0.35, 0.0), 1.12) * lumis_ShadowSun.w;
                    return smoothstep(-0.5, 0.5, (wy - s) / pen);
                }
                return clamp((wy - s) / (0.04 + dist * lumis_ShadowSun.w) + 0.5, 0.0, 1.0);
            }

            // VU-11's tap: a neighbor column's visibility, 0 under a caster in that column.
            float lumis_tapVis(vec2 xz, float wy) {
                float d, o;
                float v = lumis_columnVis(xz, wy, d, o);
                return o > 0.5 && wy + 0.25 < lumis_ShadowWin.w + o / 16.0 ? 0.0 : v;
            }

            // Sun visibility of a camera-relative point: 0 in the sun's shadow, 1 lit. One texel fetch (five with
            // VU-11 near a corner).
            // 0.14.4 also gives: blockerDist, the columns to the blocker whose shadow line decides here; underOwn, a
            // caster above in the point's own column; nearW, the near window's weight (0 outside it).
            float lumis_visPointInfo(vec3 q, out float blockerDist, out bool underOwn, out float nearW) {
                blockerDist = 0.0;
                underOwn = false;
                nearW = 0.0;
                vec2 win = q.xz + lumis_ShadowWin.xy;
                float edge = 0.5 * lumis_ShadowWin.z - 16.0 - max(abs(win.x), abs(win.y));
                if (edge <= 0.0) return 1.0;
                vec3 w = q + atmos_CameraPos.xyz;
                float own, dist;
                float vis = lumis_columnVis(w.xz, w.y, dist, own);
                blockerDist = dist;
                if (lumis_rad(128) && !(own > 0.5 && w.y + 0.25 < lumis_ShadowWin.w + own / 16.0)
                        && dist > 1.2 && dot(q, q) < 2304.0) {
                    // 0.16.0 VU-11 (bit 128, HIGH shadows only; the CPU clears it otherwise): four lateral taps whose
                    // spread grows with the blocker's distance round a wall's corners like a sun of finite size.
                    float spread = clamp((dist - 1.0) * 0.028 * (0.5 + lumis_ShadowSun.w * 12.0), 0.0, 0.75);
                    if (spread > 0.04) {
                        vec2 sd = lumis_ShadowSun.xy;
                        vec2 side = vec2(-sd.y, sd.x) * spread;
                        vec2 ahead = sd * (spread * 0.5);
                        vis = vis * 0.36 + (lumis_tapVis(w.xz + side, w.y) + lumis_tapVis(w.xz - side, w.y)) * 0.22
                                + (lumis_tapVis(w.xz + ahead, w.y) + lumis_tapVis(w.xz - ahead, w.y)) * 0.10;
                    }
                }
                // A caster above in the same column: an overhang, a roof or a canopy.
                if (own > 0.5 && w.y + 0.25 < lumis_ShadowWin.w + own / 16.0) {
                    underOwn = true;
                    vis = 0.0;
            #ifdef ATMOS_COLUMN_FIELD
                    // 0.11.0: under leaves (the column's top caster), sunflecks drift through the shade: two warped
                    // sine fields, their product thresholded. Rates are whole cycles per hour (no jump at the wrap).
                    if (lumis_ShadowMix.w > 0.0 && mod(atmos_columnRaw(q).a, 2.0) >= 1.0) {
                        float t = atmos_Time.y * ATMOS_HOUR_CYCLE;
                        float da = sin(w.x * 1.31 + sin(w.z * 0.73 + t * 1500.0) * 1.7 + t * 900.0);
                        float db = sin(w.z * 1.17 + sin(w.x * 0.89 - t * 1300.0) * 1.5 - t * 700.0);
                        vis = smoothstep(0.45, 0.95, da * db * 0.5 + 0.5) * lumis_ShadowMix.w;
                    }
            #endif
                }
                nearW = clamp(edge / lumis_ShadowMix.y, 0.0, 1.0) * lumis_ShadowMix.x;
                return mix(1.0, vis, nearW);
            }

            float lumis_visPoint(vec3 q) {
                float blockerDist, nearW;
                bool underOwn;
                return lumis_visPointInfo(q, blockerDist, underOwn, nearW);
            }
            """;

    /**
     * 0.12.0: the near-field occupancy walk, {@code lumis_occHit}. Needs {@code uniform usampler3D lumis_OccTex} and the
     * lumis_Occ* frame slots ({@link OccupancyVolume}). With {@code LUMIS_GLASS} defined (0.15.0) also
     * {@code uniform sampler3D lumis_OccTint} and the lumis_Glass* slots; the walk then leaves the transmittance of the
     * first stained glass it crosses in {@code lumis_occGlass}.
     */
    public static final String OCC = """
            // Walks the occupancy volume (1 bit per block round the camera) from camera-relative q along dir, up to reach
            // blocks or the window's edge, cell by cell (Amanatides-Woo). True when it meets a block that stops sunlight;
            // gone: how far it went (-1 when q lies outside the window). The start block itself is not tested.
            // 0.13.10 (LT-5A): the window test looks only at the axis that stepped. The walk starts inside and a step
            // moves one axis by one block, so it leaves the window exactly when that axis reaches its exit cell (same
            // cells, same result; the light-shaft march timer dropped 0.002-0.004 ms in the 0.13.9 measurement).
            #ifdef LUMIS_GLASS
            vec4 lumis_occGlass = vec4(1.0); // rgb: the walk's first stained glass, a: 1 once one was met
            // Whether the ray from q can reach the box round the window's stained glass within reach (slab test).
            bool lumis_glassAhead(vec3 q, vec3 dir, float reach) {
                if (lumis_GlassMin.w < 0.5) return false;
                vec3 p = q + lumis_OccCam.xyz;
                vec3 inv = 1.0 / mix(dir, vec3(1e-6), lessThan(abs(dir), vec3(1e-6)));
                vec3 a = (lumis_GlassMin.xyz - p) * inv;
                vec3 b = (lumis_GlassMax.xyz - p) * inv;
                vec3 lo = min(a, b);
                vec3 hi = max(a, b);
                float near = max(max(lo.x, lo.y), max(lo.z, 0.0));
                return near <= min(min(hi.x, hi.y), hi.z) && near <= reach;
            }
            #endif
            bool lumis_occHit(vec3 q, vec3 dir, float reach, out float gone) {
                vec3 p = q + lumis_OccCam.xyz;
                ivec3 cell = ivec3(floor(p));
                ivec3 lo = ivec3(lumis_OccMin.xyz);
                ivec3 hi = lo + ivec3(128, 64, 128);
                gone = -1.0;
                if (any(lessThan(cell, lo)) || any(greaterThanEqual(cell, hi))) return false;
                ivec3 stp = ivec3(sign(dir));
                vec3 inv = 1.0 / max(abs(dir), vec3(1e-6));
                vec3 tMax = (vec3(cell) + max(vec3(stp), vec3(0.0)) - p) * sign(dir) * inv;
                tMax = mix(tMax, vec3(1e9), lessThan(abs(dir), vec3(1e-6)));
                vec3 tDelta = inv;
                ivec3 base = ivec3(lumis_OccMod.xyz);
                ivec3 stop = ivec3(stp.x > 0 ? hi.x : lo.x - 1, stp.y > 0 ? hi.y : lo.y - 1, stp.z > 0 ? hi.z : lo.z - 1);
                ivec3 lastWord = ivec3(-1);
                uvec2 word = uvec2(0u); // r: solid, g: stained glass (0 while the volume records none)
            #ifdef LUMIS_GLASS
                lumis_occGlass = vec4(1.0, 1.0, 1.0, 0.0);
            #endif
                gone = 0.0;
                for (int i = 0; i < 64; i++) {
                    float t;
                    bool edge;
                    if (tMax.x < tMax.y && tMax.x < tMax.z) {
                        t = tMax.x; cell.x += stp.x; tMax.x += tDelta.x; edge = cell.x == stop.x;
                    } else if (tMax.y < tMax.z) {
                        t = tMax.y; cell.y += stp.y; tMax.y += tDelta.y; edge = cell.y == stop.y;
                    } else {
                        t = tMax.z; cell.z += stp.z; tMax.z += tDelta.z; edge = cell.z == stop.z;
                    }
                    gone = t;
                    if (t > reach || edge) return false;
                    ivec3 m = (base + cell) & ivec3(127, 63, 127);
                    ivec3 w = ivec3(m.x >> 2, m.y >> 1, m.z >> 2);
                    if (w != lastWord) {
                        lastWord = w;
                        word = texelFetch(lumis_OccTex, w, 0).rg;
                    }
                    uint bit = 1u << uint((m.x & 3) + ((m.z & 3) << 2) + ((m.y & 1) << 4));
                    if ((word.r & bit) != 0u) return true;
            #ifdef LUMIS_GLASS
                    if ((word.g & bit) != 0u && lumis_occGlass.a == 0.0) {
                        lumis_occGlass = vec4(texelFetch(lumis_OccTint, m, 0).rgb, 1.0);
                    }
            #endif
                }
                return false;
            }
            """;

    /**
     * 0.12.0: {@code lumis_occRefine(q, v0, reach)}, after {@link #VIS_POINT} and {@link #OCC}: where the horizon map
     * shades a point (v0 under 1), the walk towards the sun decides. A block within reach keeps v0; a clear path takes
     * the horizon map's answer where the walk ended (beyond the near blockers), never darker than v0. So it only
     * brightens: sun through a window, a roof hole, under an overhang.
     */
    public static final String OCC_REFINE = """
            // Debug (lumis_OccCam.w 2): 1 where the volume says the block behind the surface is solid.
            // Debug (lumis_OccCam.w 2): the walk towards the sun from this surface: 1 clear, 0 blocked, 0.5 outside the
            // volume; faces turned from the sun 0.25.
            float lumis_occDebug(vec3 q, vec3 n) {
                if (dot(n, lumis_Sun.xyz) <= 0.0) return 0.25;
                float gone;
                bool hit = lumis_occHit(q, lumis_Sun.xyz, lumis_OccMin.w, gone);
                if (gone < 0.0) return 0.5;
                if (hit) return 0.0;
                // Clear walk: the horizon map's answer where it ended.
                return lumis_visPoint(q + lumis_Sun.xyz * (gone + 0.5));
            }

            float lumis_occRefine(vec3 q, float v0, float reach) {
            #ifdef LUMIS_GLASS
                // A lit point walks too, for the glass in front of it; its visibility stays.
                lumis_occGlass = vec4(1.0, 1.0, 1.0, 0.0);
                if (lumis_OccCam.w <= 0.0) return v0;
            #else
                if (v0 >= 0.999 || lumis_OccCam.w <= 0.0) return v0;
            #endif
                float gone;
                bool hit = lumis_occHit(q, lumis_Sun.xyz, reach, gone);
            #ifdef LUMIS_GLASS
                if (v0 >= 0.999) return v0;
                // Blocked behind the glass: what is left of the light is the height map's, not the pane's.
                if (hit) lumis_occGlass = vec4(1.0, 1.0, 1.0, 0.0);
            #endif
                if (hit || gone < 0.0) return v0;
                return max(v0, lumis_visPoint(q + lumis_Sun.xyz * (gone + 0.5)));
            }
            """;

    /** {@code lumis_visFar(sampler, q)}: distant shadows (0.10.0); needs the lumis_FarShadow* slots. */
    public static final String VIS_FAR = """
            // Distant sun shadows (0.10.0): the far horizon map over NeoVoxy's LOD column tops, 8-block cells, 2048
            // blocks across (R: shadow height, world y; G: blocker distance in cells). 1 where it has nothing.
            // 0.10.3: the shadow height is interpolated between the four nearest cells (one cell is 8 blocks: a single
            // fetch drew 8-block steps and streaks), and faces turned nearly edge-on to the sun (n . sun under about
            // 0.3) take the far shadow only partly: they are half lit by the sun shading anyway, and over them the coarse
            // cells drew noise rather than shadows. n: the surface normal (vec3(0) for points in the air).
            float lumis_visFar(sampler2D far, vec3 q, vec3 n) {
                // w: strength; negative while the debug view is on (0.10.4).
                if (lumis_FarShadowSun.w == 0.0) return 1.0;
                vec2 farRel = q.xz + lumis_FarShadowWin.xy;
                float farEdge = 0.5 * lumis_FarShadowWin.z - 32.0 - max(abs(farRel.x), abs(farRel.y));
                if (farEdge <= 0.0) return 1.0;
                vec3 w = q + atmos_CameraPos.xyz;
                vec2 c = w.xz * lumis_FarShadowWin.w - 0.5;
                ivec2 b0 = ivec2(floor(c));
                vec2 f = c - vec2(b0);
                ivec2 m = ivec2(textureSize(far, 0) - 1);
                vec2 h00 = texelFetch(far, b0 & m, 0).rg;
                vec4 s = vec4(h00.r, texelFetch(far, (b0 + ivec2(1, 0)) & m, 0).r,
                        texelFetch(far, (b0 + ivec2(0, 1)) & m, 0).r, texelFetch(far, (b0 + ivec2(1, 1)) & m, 0).r);
                if (all(lessThan(s, vec4(-1e3)))) return 1.0;
                // An empty cell (no blocker towards the sun) counts as a shadow line well below the point.
                s = max(s, vec4(w.y - 32.0));
                float sh = mix(mix(s.x, s.y, f.x), mix(s.z, s.w, f.x), f.y);
                float vis = clamp((w.y - sh) / (1.0 + h00.g / lumis_FarShadowWin.w * 0.02) + 0.5, 0.0, 1.0);
                float facing = dot(n, n) > 0.0 ? smoothstep(0.05, 0.3, dot(n, lumis_Sun.xyz)) : 1.0;
                return mix(1.0, vis, clamp(farEdge / 128.0, 0.0, 1.0) * abs(lumis_FarShadowSun.w) * facing);
            }
            """;

    static final String FRAG_DECL = """
            #define ATMOS_SUN_SHADOW
            uniform sampler2D lumis_Horizon;
            uniform sampler2D lumis_FarShadow;
            """ + VIS_POINT + VIS_FAR + "#ifdef LUMIS_OCC\n" + OCC_REFINE + "#endif\n" + """
            // How much of the sun reaches a surface: 0 in the sun's shadow, 1 lit. rel: camera-relative position,
            // n: surface normal (camera-relative == world orientation). Beyond the near window (where lumis_visPoint
            // fades to 1) the distant shadows take over (0.10.0).
            float atmos_sunVisibility(vec3 rel, vec3 n) {
                if (lumis_ShadowMix.x <= 0.0) return 1.0;
                vec3 p = rel + n * 0.05;
                float blockerDist, nearW;
                bool underOwn;
                float v = lumis_visPointInfo(p, blockerDist, underOwn, nearW);
            #ifdef LUMIS_OCC
                if (lumis_OccCam.w > 1.5) return lumis_occDebug(rel + n * 0.05, n);
                // 0.12.0: sun through windows and roof holes, within the occupancy walk's reach (faces towards the sun).
                // 0.14.4: not where the deciding blocker is beyond that reach (and no roof in the point's own column):
                // a clear walk would end on the same shadow line.
                bool walk = v < 0.999 && (underOwn || blockerDist <= lumis_OccMin.w + 1.5);
            #ifdef LUMIS_GLASS
                // 0.15.0: and where stained glass can lie between the point and the sun.
                lumis_sunGlass = vec3(1.0);
                walk = walk || lumis_glassAhead(p, lumis_Sun.xyz, lumis_OccMin.w);
            #endif
                if (walk && dot(n, lumis_Sun.xyz) > 0.0 && dot(rel, rel) < 2304.0) {
                    v = lumis_occRefine(p, v, lumis_OccMin.w);
            #ifdef LUMIS_GLASS
                    // 0.15.10: scaled by the setting (lumis_GlassMax.w: 0.5 at 100%).
                    lumis_sunGlass = mix(vec3(1.0), lumis_occGlass.rgb, lumis_GlassMax.w);
            #endif
                }
            #endif
                if (lumis_FarShadowSun.w > 0.0 && nearW < 1.0) {
                    v += (lumis_visFar(lumis_FarShadow, p + vec3(0.0, 0.5, 0.0), n) - 1.0) * (1.0 - nearW);
                }
                return v;
            }
            """;

    private ShadowGlsl() {
    }
}
