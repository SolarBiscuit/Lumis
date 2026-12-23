package com.solarbiscuit.atmosphera.lumis.weather;

/**
 * GLSL of the wet sheen (Xenon terrain, solid and cutout passes, after sun shading and light colour).
 * <p>
 * The rain rings are the same stateless rings as Torrente 0.2.0's (one ring per half-block cell in two offset layers,
 * 2400-3599 rings per hour per cell: whole cycles, so the hourly wrap of {@code atmos_Time.y} never jumps), copied so
 * Lumis does not depend on Torrente.
 */
final class WetGlsl {
    private WetGlsl() {
    }

    static final String FRAG_DECL = """
            #ifndef LUMIS_WET_DECL
            #define LUMIS_WET_DECL
            // 0.13.3: the rain rings are AtmospheraLib's atmos_rainRings (0.11.0).
            #endif
            """;

    /**
     * Wet where rain reaches: up faces at or above their column's rain top, side faces above the rain top of the
     * column in front of them. Darker albedo, then a Fresnel sky reflection (Schlick, F0 0.02) and a weak sun glint on
     * the rippled normal; both are added light, scaled by the pixel's sky-lit brightness so caves and night stay dark.
     */
    static final String FRAG_PRE_FOG = """
                {
            #ifdef ATMOS_COLUMN_FIELD
                    vec3 lumisN = atmos_FaceNormal;
                    if (lumis_Wet.x > 0.003 && lumisN.y > -0.5) {
                        vec3 lumisRel = v_AtmosRelPos;
                        float lumisDist = length(lumisRel);
                        // Up faces: a point just above them in their own column; walls: the column they face.
                        // 0.17.1: under a tree's leaves or a mushroom cap the rain goes on down (lib 0.17.8 canopy depth).
            #ifdef ATMOS_RAIN_CANOPY
                        float lumisTop = atmos_rainTopUnderCanopy(lumisRel + lumisN * 0.5);
            #else
                        float lumisTop = atmos_rainTop(lumisRel + lumisN * 0.5);
            #endif
                        float lumisY = lumisRel.y + atmos_CameraPos.y;
                        float lumisWet = lumisTop > -1e8 ? smoothstep(lumisTop - 0.25, lumisTop + 0.05, lumisY) : 0.0;
                        lumisWet *= (lumisN.y > 0.5 ? 1.0 : 0.6) * lumis_Wet.x * (1.0 - smoothstep(96.0, 128.0, lumisDist));
            #ifdef TORRENTE_PUDDLES
                        // 0.15.12: Torrente 0.9.0's puddles (drawn before this) shade their own film: no second darkening,
                        // sky reflection or rings on it.
                        lumisWet *= 1.0 - torrente_puddleCover;
            #endif
                        if (lumisWet > 0.003) {
                            vec3 lumisV = lumisRel / max(lumisDist, 1e-4);
                            vec3 lumisNr = lumisN;
                            if (lumisN.y > 0.5 && lumis_Wet.y > 0.01 && lumisDist < 24.0) {
                                float lumisRf = lumis_Wet.y * (1.0 - smoothstep(12.0, 24.0, lumisDist));
                                vec2 lumisS = atmos_rainRings(lumisRel.xz + atmos_CameraPos.xz) * lumisRf;
                                lumisNr = normalize(vec3(-lumisS.x, 1.0, -lumisS.y));
                            }
                            float lumisCos = clamp(dot(-lumisV, lumisNr), 0.0, 1.0);
                            float lumisF = 0.02 + 0.98 * pow(1.0 - lumisCos, 5.0);
                            // Brightness of the pixel's light before the darkening: the reflection is lit like it.
                            float lumisLit = clamp(atmos_lum(diffuseColor.rgb) * 2.5, 0.0, 1.0);
                            diffuseColor.rgb *= 1.0 - 0.18 * lumisWet;
                            vec3 lumisR = reflect(lumisV, lumisNr);
                            vec3 lumisAdd = atmos_SkyColor.rgb * (lumisF * 0.8 * smoothstep(-0.2, 0.3, lumisR.y));
                            // 0.16.1 LR-4: the sun study's wet lobe: normalized Blinn-Phong (s + 8) / 25 at s = 200
                            // (wet stone), scaled to about the old peak, plus a wide 4% sheen, so a low sun leaves a
                            // long soft glare on wet ground like Torrente's water (0.15.12: Phong, exponent 96).
                            // 0.17.0: the golden sun switch (atmos_SunDisc.y, lib 0.17.8) picks one or the other with
                            // no branch: g = 1 is the study's lobe, g = 0 the 0.15.12 Phong lobe.
                            float lumisG = atmos_SunDisc.y;
                            vec3 lumisH = lumis_Sun.xyz - lumisV; // 0 looking straight down the light (0.18.0, B-006)
                            float lumisNH = max(dot(lumisNr, lumisH / max(length(lumisH), 1e-4)), 0.0);
                            float lumisLobe = mix(max(dot(lumisR, lumis_Sun.xyz), 0.0), lumisNH, lumisG);
                            float lumisSun = (pow(lumisLobe, mix(96.0, 200.0, lumisG)) * mix(1.0, (208.0 / 25.0) * 0.12, lumisG)
                                    + pow(lumisNH, 24.0) * (0.04 * lumisG)) * lumis_Sun.w * lumis_Wet.z;
            #ifdef ATMOS_SUN_SHADOW
                            if (lumisSun > 0.001) {
                                lumisSun *= atmos_sunVisibility(lumisRel, lumisN);
                            }
            #endif
                            lumisAdd += lumis_Tint.rgb * (lumisSun * lumisF * 6.0);
                            diffuseColor.rgb += lumisAdd * (lumisWet * lumisLit);
                        }
                    }
            #endif
                }
            """;
}
