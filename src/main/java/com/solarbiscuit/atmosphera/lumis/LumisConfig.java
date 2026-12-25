package com.solarbiscuit.atmosphera.lumis;

import com.solarbiscuit.atmosphera.lib.options.AtmosConfig;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.options.ChangeTier;
import com.solarbiscuit.atmosphera.lumis.atmosphere.LightShafts;
import com.solarbiscuit.atmosphera.lumis.shadow.SunShadows;

/** {@code config/Atmosphera/lumis-client.toml} and the "Lumis" Video Settings page. */
public final class LumisConfig {
    public static AtmosConfig.FeatureSwitch lightmap;
    public static AtmosOption<Double> blockWarmth;
    public static AtmosOption<Double> skyTint;
    public static AtmosOption<Double> caveMin;
    public static AtmosOption<Double> flicker;
    public static AtmosConfig.FeatureSwitch sunShading;
    public static AtmosOption<Double> sunStrength;
    public static AtmosOption<Double> sunBoost;
    public static AtmosOption<Double> shadeDepth;
    public static AtmosOption<Double> shadeTint;
    /** Moonlight strength (0.15.10: the "Moon" group's own strength; the key stays {@code sun.moon}). */
    public static AtmosOption<Double> moon;
    /** 0.15.10: the moon's own copies of the sun's light options (shown in the "Moon" group). */
    public static AtmosOption<Double> moonBoost;
    public static AtmosOption<Double> moonShadeDepth;
    public static AtmosOption<Double> moonShadeTint;
    public static AtmosOption<Double> moonEntityStrength;
    public static AtmosOption<Double> moonShadowStrength;
    public static AtmosOption<Double> moonShadowSoftness;
    public static AtmosOption<Double> moonShaftStrength;
    public static AtmosOption<Boolean> lodShading;
    /** 0.19.0: how every mod of the family draws the sun (lib SunLook); until 0.18.7 the switch golden_sun. */
    public static AtmosOption<com.solarbiscuit.atmosphera.lib.world.SunLook.Style> sunStyle;
    public static AtmosOption<Double> sunBrightness;
    public static AtmosOption<Double> sunGlare;
    public static AtmosOption<Boolean> sunAdapt;
    public static AtmosConfig.FeatureSwitch entityLight;
    public static AtmosOption<Double> entityStrength;
    public static AtmosConfig.FeatureSwitch shadows;
    public static AtmosOption<SunShadows.Quality> shadowQuality;
    public static AtmosOption<Double> shadowStrength;
    public static AtmosOption<Double> shadowSoftness;
    public static AtmosOption<Boolean> lodShadows;
    public static AtmosOption<Boolean> lodShadowDebug;
    public static AtmosOption<Boolean> entityShadows;
    public static AtmosOption<Double> leafDapple;
    /** 0.12.0: the near-field occupancy volume (sun through windows and roof holes). */
    public static AtmosConfig.FeatureSwitch nearOccupancy;
    /** 0.15.0 "Glass": sunlight through stained glass takes its color; 0.15.10: a strength, 0 = off. */
    public static AtmosOption<Double> glassTint;
    public static AtmosOption<Boolean> occupancyDebug;
    public static AtmosConfig.FeatureSwitch lightShafts;
    public static AtmosOption<LightShafts.Mode> shaftMode;
    public static AtmosOption<LightShafts.Quality> shaftQuality;
    public static AtmosOption<Double> shaftStrength;
    public static AtmosOption<Double> shaftMist;
    public static AtmosOption<Integer> shaftDistance;
    /** 0.18.0 (LR-9): what rain adds to the mist (RainMist). */
    public static AtmosOption<Double> shaftRainMist;
    public static AtmosOption<Double> shaftAnisotropy;
    public static AtmosOption<Double> shaftContrast;
    public static AtmosOption<Boolean> shaftSunRays;
    public static AtmosOption<Integer> shaftDebug;
    public static AtmosOption<Double> shaftHeightTint;
    public static AtmosOption<Double> shaftBlockGlow;
    public static AtmosOption<Boolean> shaftTemporal;
    public static AtmosOption<Boolean> shaftUnderwaterOn;
    public static AtmosOption<Double> shaftUnderwater;
    public static AtmosOption<Boolean> shaftUnderwaterRays;
    public static AtmosOption<LightShafts.UnderwaterMode> shaftUnderwaterMode;
    public static AtmosConfig.FeatureSwitch coloredLight;
    public static AtmosOption<com.solarbiscuit.atmosphera.lumis.color.ColoredLight.Quality> colorQuality;
    public static AtmosOption<com.solarbiscuit.atmosphera.lumis.color.LightStyle> colorStyle;
    public static AtmosOption<Double> colorFlicker;
    public static AtmosOption<Double> colorStrength;
    public static AtmosOption<Double> colorSaturation;
    public static AtmosOption<Boolean> colorDarkOn;
    public static AtmosOption<Double> colorDark;
    public static AtmosOption<Boolean> colorDump;
    public static AtmosOption<Boolean> colorParticles;
    /** 0.14.0 (R-4): how much the light color fades towards the edge of a light's reach. */
    public static AtmosOption<Double> colorEdgeFade;
    /** 0.13.0: how much light color and glow some blocks give ("modid:path=0.75", "modid:*=0.75"). */
    public static AtmosOption<java.util.List<? extends String>> emitterScale;
    /** 0.13.0 "Glow": ores glow (visual only). */
    public static AtmosConfig.FeatureSwitch oreGlow;
    public static AtmosOption<Double> oreGlowStrength;
    public static AtmosOption<java.util.List<? extends String>> oreGlowBlocks;
    public static AtmosConfig.FeatureSwitch wetSheen;
    public static AtmosOption<Double> wetStrength;
    public static AtmosOption<Boolean> wetRings;
    public static AtmosConfig.FeatureSwitch lens;
    public static AtmosOption<Boolean> lensBloomOn;
    public static AtmosOption<Double> lensBloom;
    public static AtmosOption<Double> lensBloomThreshold;
    public static AtmosOption<Double> lensBloomNightThreshold;
    public static AtmosOption<Boolean> lensFlareOn;
    public static AtmosOption<Double> lensFlare;
    public static AtmosOption<Boolean> lensVibranceOn;
    public static AtmosOption<Double> lensVibrance;
    public static AtmosOption<Boolean> lensVignetteOn;
    public static AtmosOption<Double> lensVignette;
    public static AtmosOption<Double> lensVignetteSize;
    public static AtmosOption<String> lensVignetteColor;

    private LumisConfig() {
    }

    static void register() {
        AtmosConfig config = AtmosConfig.create(Lumis.MOD_ID, "Lumis");
        config.section("lightmap", "Light color", "Light color: the color of block light and sky light, for everything that is lit.");
        config.cost("none worth naming: it changes the game's own light table.");
        lightmap = config.featureSwitch("enabled", true, "Light color",
                "Warmer torch and lamp light and a sky light that follows the time of day (amber dawn, rose dusk, "
                        + "blue night). Brightness stays vanilla. Also reaches entities and distant LODs.");
        blockWarmth = config.percent("block_warmth", 0.35, 0.0, 1.0, ChangeTier.LIVE, "Block light warmth",
                "How much block light takes the color temperature of the dimension profile (warm in the Overworld).");
        skyTint = config.percent("sky_tint", 0.6, 0.0, 1.0, ChangeTier.LIVE, "Sky light tint",
                "How strongly sky light follows the time of day.");
        caveMin = config.percent("cave_min", 0.0, 0.0, 0.2, ChangeTier.LIVE, "Minimum brightness",
                "Lifts the darkest light (caves, night) to at least this level. Off while the darkness effect is on.");
        flicker = config.percent("flicker", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Torch flicker",
                "How much block light flickers. 100% is vanilla, 0% is steady.");

        // 0.15.10: two groups, "Sun" (by day) and "Moon" (at night), each with its own light options. Groups are UI
        // only: the moon's keys sit in the TOML section of their system ([sun], [shadows], [light_shafts]), and the old
        // keys stay, so saved settings keep working.
        config.section("sun", "Sun", "Sun shading: the side of a block that faces the sun (or the moon) is lit, the other side is in shade.");
        config.cost("about 0.04 ms of GPU time; Sun shading on LODs has its own.");
        sunShading = config.featureSwitch("shading", true, "Sun shading",
                "Sunlit faces get a warm boost and faces turned away from the sun a cooler shade, on terrain and "
                        + "distant LODs (NeoVoxy or Distant Horizons). Only the sky-lit part changes; torch light is left alone. "
                        + "Also turns the moon's light on and off (the Moon group).");
        sunStrength = config.percent("strength", 1.0, 0.0, 1.0, ChangeTier.LIVE, "Sun shading strength",
                "How strong the whole effect is by day.");
        sunBoost = config.percent("sun_boost", 0.12, 0.0, 0.5, ChangeTier.LIVE, "Sunlit boost",
                "Extra brightness on faces turned to the sun.");
        shadeDepth = config.percent("shade_depth", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Shade depth",
                "How dark faces turned away from the sun get: 50% takes 30% off their sky light, 100% takes 60% off.");
        shadeTint = config.percent("shade_tint", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Shade color",
                "How blue the shade is by day (light from the sky instead of the sun).");
        config.group("moon", "Moon");
        moon = config.percent("moon", 0.25, 0.0, 1.0, ChangeTier.LIVE, "Moonlight",
                "How strong the moon's light is at night: moonlit faces, moon shadows and moon light shafts. Follows "
                        + "the moon's phase (full at full moon, none at new moon). Needs sun shading.").offAtZero();
        moonBoost = config.percent("moon_boost", 0.12, 0.0, 0.5, ChangeTier.LIVE, "Moonlit boost",
                "Extra brightness on faces turned to the moon.");
        moonShadeDepth = config.percent("moon_shade_depth", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Moon shade depth",
                "How dark faces turned away from the moon get: 50% takes 30% off their sky light, 100% takes 60% off "
                        + "(times the moonlight).");
        moonShadeTint = config.percent("moon_shade_tint", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Moon shade color",
                "How blue the shade is at night.");
        config.group("sun", "Sun");
        config.cost("about 0.07 ms of GPU time, more than the shading nearby.");
        lodShading = config.toggle("lod_shading", true, ChangeTier.LIVE, "Sun shading on LODs",
                "The same shading on distant LOD terrain (NeoVoxy or Distant Horizons), so there is no lighting step "
                        + "where the LODs begin.");
        // 0.19.0: the sun's whole look (it was the switch golden_sun, 0.17.0). The library passes it on (SunLook), so the sun
        // of Atmosphera's sky, the lens and the reflection in Torrente's water agree.
        sunStyle = config.choice("style", com.solarbiscuit.atmosphera.lib.world.SunLook.Style.RADIANT, ChangeTier.LIVE, "Sun style",
                "The look of the sun, also in Atmosphera's sky and in the reflection on Torrente's water.",
                "white-hot, with light round it that turns gold and peach as the sun sinks.", "gold light round it at any hour.",
                "the resource pack's own sun, bright, with light round it.", "a flat white disc.");
        sunBrightness = config.percent("brightness", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Sun brightness",
                "How far above white the sun shines. Not for Classic.");
        sunGlare = config.percent("glare", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Sun glare",
                "The light close round the sun. 0 leaves only the disc. Not for Classic.");
        sunAdapt = config.toggle("adapt", false, ChangeTier.LIVE, "Eyes adapt to the sun",
                "The glare closes in while you look at the sun and opens again when you look away.");
        config.subheading("entity_light", "Entities");
        config.cost("none worth naming.");
        entityLight = config.featureSwitch("entity_light", true, "Entity sun light",
                "Mobs, players and block entities are lit from the sun's side instead of vanilla's fixed directions.");
        entityStrength = config.percent("entity_strength", 0.7, 0.0, 1.0, ChangeTier.LIVE, "Entity sun light amount",
                "How far the entity light turns towards the sun.");
        config.group("moon", "Moon");
        config.subheading("moon_entities", "Entities");
        moonEntityStrength = config.percent("moon_entity_strength", 0.7, 0.0, 1.0, ChangeTier.LIVE,
                "Entity moon light amount",
                "How far the entity light turns towards the moon at night (needs \"Entity sun light\").");

        config.section("shadows", "Sun shadows", "Sun shadows: terrain, trees and buildings shade what lies behind them from the sun.");
        config.cost("about 0.04 ms of GPU time in a frame that rebuilds the map; reading it is part of the terrain shader.");
        shadows = config.featureSwitch("enabled", true, "Sun shadows",
                "Shadows of terrain, trees and buildings, from the sun and the moon, without a shadow pass: a height "
                        + "map of the world around you, rebuilt only when the sun or the camera moved. Needs sun shading. "
                        + "Overhangs shade straight down; distant LODs get their shadows from \"Shadows on distant terrain\".");
        config.cost("video memory: LOW 1.5 MB, MEDIUM 6 MB, HIGH 24 MB. HIGH also rebuilds a larger map more often.");
        shadowQuality = config.choice("quality", SunShadows.Quality.MEDIUM, ChangeTier.LIVE, "Shadow distance",
                "How far from you the sun and the moon cast shadows.",
                "about 110 blocks.", "about 240 blocks.", "about 490 blocks, and smoother motion at sunrise and sunset.");
        config.group("sun", "Sun");
        // 0.15.11: a heading of their own (they sat under "Entities" in 0.15.10).
        config.subheading("sun_shadows", "Shadows and light shafts");
        shadowStrength = config.percent("strength", 1.0, 0.0, 1.0, ChangeTier.LIVE, "Sun shadow strength",
                "How much sunlight a shadow takes away (as much as on faces turned from the sun at 100%).");
        shadowSoftness = config.percent("softness", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Sun shadow softness",
                "How soft shadow edges get with the distance to what casts them, by day.");
        config.group("moon", "Moon");
        config.subheading("moon_shadows", "Shadows and light shafts");
        moonShadowStrength = config.percent("moon_strength", 1.0, 0.0, 1.0, ChangeTier.LIVE, "Moon shadow strength",
                "How much moonlight a shadow takes away (as much as on faces turned from the moon at 100%).");
        moonShadowSoftness = config.percent("moon_softness", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Moon shadow softness",
                "How soft shadow edges get with the distance to what casts them, at night.");
        config.group("shadows", "Sun shadows");
        lodShadows = config.toggle("lod_shadows", true, ChangeTier.LIVE, "Shadows on distant terrain",
                "Mountains and cliffs far away cast sun shadows on distant LOD terrain too, from coarse heights of "
                        + "that terrain (NeoVoxy 1.44.1 or newer, or Distant Horizons; not on LOW shadow distance).");
        config.groupAtEnd("debug", "Debug");
        occupancyDebug = config.toggle("occupancy_debug", false, ChangeTier.LIVE, "Sun-through-windows debug view",
                "For testing: faces towards the sun are lit where the walk through the block map reaches the sun, dark where a "
                        + "block stops it (gray: outside the map, darker gray: facing away), without clouds. Leave off.");
        lodShadowDebug = config.toggle("lod_shadow_debug", false, ChangeTier.LIVE, "Distant shadow debug view",
                "For testing: distant LOD terrain is drawn white where the sun reaches it and red where distant "
                        + "terrain shades it, with no other shading. Leave off.");
        config.group("shadows", "Sun shadows");
        entityShadows = config.toggle("entity_shadows", true, ChangeTier.LIVE, "Shadows on mobs",
                "Mobs and players standing in a sun shadow are darker too.");
        config.cost("0.001 to 0.013 ms of GPU time outdoors, up to about 0.055 ms inside buildings; 128 KB of video memory.");
        nearOccupancy = config.featureSwitch("near_occupancy", true, "Sun through windows",
                "Within about 32 blocks, sunlight and light shafts find their way through windows, holes in roofs and "
                        + "under overhangs (a map of the blocks round you; the height map alone shades everything under a "
                        + "roof).");
        // 0.15.10: a strength slider instead of a switch (was glass_tint, on/off); 100% is half the tint of 0.15.0.
        config.cost("about 4 MB of video memory and some frame time near stained glass; 0 costs nothing.");
        glassTint = config.percent("glass_tint_strength", 0.0, 0.0, 1.0, ChangeTier.LIVE, "Stained glass colors sunlight",
                "Within about 48 blocks, sunlight and light shafts that pass through stained glass or panes take their "
                        + "color, this strongly (needs \"Sun through windows\"). Experimental.")
                .offAtZero();
        leafDapple = config.percent("leaf_dapple", 0.45, 0.0, 1.0, ChangeTier.LIVE, "Sunflecks under leaves",
                "Under a leaf canopy, patches of sunlight drift across the ground in the shade (0% = solid shade).");

        config.section("light_shafts", "Light shafts", "Light shafts: sunbeams through trees and gaps, in a thin mist.");
        config.cost("0.06 to 0.14 ms of GPU time on MEDIUM, one of the larger costs of the Atmosphera mods.");
        lightShafts = config.featureSwitch("enabled", true, "Light shafts",
                "Visible sunbeams where light falls through leaves, gaps and overhangs, and a thin mist near the "
                        + "ground that the sun lights up. Off in caves and under Fabulous graphics; under water they "
                        + "follow the underwater options below.");
        shaftMode = config.choice("mode", LightShafts.Mode.AUTO, ChangeTier.LIVE, "Light shaft type",
                "How the sunbeams are made.",
                "real beams in the air while sun shadows are on, screen rays otherwise.",
                "always the cheaper screen rays from the sun (best for weak graphics cards).");
        config.cost("HIGH takes about four times the work of MEDIUM; LOW a little less than MEDIUM.");
        shaftQuality = config.choice("quality", LightShafts.Quality.MEDIUM, ChangeTier.LIVE, "Light shaft quality",
                "How finely the beams are worked out.",
                "a quarter of the screen's width and height, 8 steps along each beam.",
                "a quarter of the screen's width and height, 12 steps.",
                "half of the screen's width and height, 16 steps: sharper beams.");
        config.group("sun", "Sun");
        shaftStrength = config.percent("strength", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Sun light shaft strength",
                "How bright the sunbeams are (in the air; under water has its own strength).");
        config.group("moon", "Moon");
        moonShaftStrength = config.percent("moon_strength", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Moon light shaft strength",
                "How bright the moonbeams are (times the moonlight).");
        config.group("light_shafts", "Light shafts");
        shaftMist = config.percent("mist", 0.3, 0.0, 1.0, ChangeTier.LIVE, "Mist",
                "How thick the air is: more mist makes beams fuller and veils distant terrain.");
        shaftRainMist = config.percent("mist_in_rain", 0.5, 0.0, 1.5, ChangeTier.LIVE, "Mist in rain",
                "How much rain thickens the mist: in full rain twice at 50%, three times at 100%, not at all at 0%. "
                        + "With Stratos a drizzle adds less than a downpour.");
        shaftDistance = config.slider("distance", 128, 64, 256, 16, ChangeTier.LIVE, "Light shaft distance",
                "How far from you beams are traced, in blocks (also limited by the shadow distance).");
        shaftAnisotropy = config.percent("forward_scatter", 0.75, 0.0, 0.95, ChangeTier.LIVE, "Glow towards the sun",
                "How much brighter the beams are when you look towards the sun.");
        shaftContrast = config.percent("beam_contrast", 0.6, 0.0, 0.9, ChangeTier.LIVE, "Beam contrast",
                "Dims air that is lit all the way (the even glow towards the sun) while keeping beams that cross "
                        + "shade, so separate rays stand out. 0 is the plain glow.");
        shaftSunRays = config.toggle("sun_rays", true, ChangeTier.LIVE, "Rays from the sun",
                "Adds streaks radiating from the sun where leaves, trees or hills cover part of it (on top of the "
                        + "beams in the air; RADIAL mode always uses them).");
        shaftHeightTint = config.percent("height_tint", 0.5, 0.0, 1.0, ChangeTier.LIVE, "Air color by height",
                "Mist near the ground is a little warmer (more at sunrise and sunset), high air a little cooler. "
                        + "0 keeps one color.");
        shaftBlockGlow = config.percent("block_glow", 0.5, 0.0, 2.0, ChangeTier.LIVE, "Light glow in the mist",
                "Lanterns, torches, lava and other lights glow in the mist in their own color, mostly at night. "
                        + "Follows the game's light, so the glow stops at walls. Needs colored light and sun shadows "
                        + "(AUTO light shafts). 0 is off.");
        shaftTemporal = config.toggle("temporal", true, ChangeTier.LIVE, "Temporal light shafts",
                "Each frame marches half the steps at a shifting offset and blends with the frames before (the camera's "
                        + "motion is followed), for smoother beams at lower cost. Off: every frame marches all steps.");
        config.group("water_lighting", "Water lighting");
        config.cost("as the light shafts in the air, and only while your head is under water.");
        shaftUnderwaterOn = config.toggle("underwater_enabled", true, ChangeTier.LIVE, "Underwater light shafts",
                "Sunbeams through the water while your head is under water (type and strength below), whatever the "
                        + "light shaft type in the air.");
        shaftUnderwaterMode = config.choice("underwater_mode", LightShafts.UnderwaterMode.BEAMS, ChangeTier.LIVE,
                "Underwater sunbeam type",
                "How sunbeams under water are made, whatever the light shaft type in the air.",
                "full sunbeams through the water, broken up by the moving caustics from the surface (needs sun shadows; without them "
                        + "the rays below).",
                "only rays from the bright window in the surface (cheaper).");
        shaftUnderwater = config.percent("underwater", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Underwater light shaft strength",
                "With your head under water: sunbeams through the water, colored by its depth and broken up by "
                        + "moving caustics from the surface. Uses Torrente's water color when it is installed. Separate "
                        + "from the light shaft strength in the air. 0 is off.");
        shaftUnderwaterRays = config.toggle("underwater_rays", true, ChangeTier.LIVE, "Underwater sun rays",
                "Looking up from under water: rays fanning out from the bright window in the surface towards the sun, "
                        + "over the beams; kelp, rock and mobs in front of it cut dark streaks. With the RAYS type they "
                        + "are the whole effect.");
        config.headerSwitch(shaftUnderwaterOn);
        config.groupAtEnd("debug", "Debug");
        shaftDebug = config.slider("debug", 0, 0, 3, 1, ChangeTier.LIVE, "Light shaft debug view",
                "For testing: 1 march length / depth / sky (radial: open-sky share / falloff), 2 sun visibility in the "
                        + "air, 3 raw light. 0 is off.");

        config.section("colored_light", "Colored block light", "Light color per light source: soul fire is blue, redstone red, lava orange.");
        config.cost("0.04 to 0.08 ms of GPU time, and the video memory named at the range below.");
        coloredLight = config.featureSwitch("enabled", true, "Colored block light",
                "Block light takes the color of the blocks that give it (torches stay as they are). Only the color "
                        + "changes; how far light reaches is still the game's own. Nothing is added to chunk building.");
        config.cost("video memory: LOW 1 MB, MEDIUM 8 MB, HIGH 32 MB.");
        colorQuality = config.choice("quality", com.solarbiscuit.atmosphera.lumis.color.ColoredLight.Quality.MEDIUM,
                ChangeTier.LIVE, "Colored light range",
                "How far around you light is colored.",
                "about 25 blocks.", "about 50 blocks.", "about 100 blocks across, 50 up and down.");
        // 0.20.0: before strength and saturation, which go on top of it.
        colorStyle = config.choice("style", com.solarbiscuit.atmosphera.lumis.color.LightStyle.VIVID, ChangeTier.LIVE, "Light color style",
                "The palette of light colors. The light stays as bright in each, and colors from resource packs stay as they are. A change "
                        + "rebuilds distant LODs once.",
                "by temperature: embers deeper than torches, lamps near white, soft dyes.",
                "clear, strong colors (the default).", "amber fires and rich color.");
        colorStrength = config.percent("strength", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Light color strength",
                "How strongly colored light tints what it falls on.");
        colorSaturation = config.percent("saturation", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Light color saturation",
                "How vivid the light colors are.");
        colorDarkOn = config.toggle("dark_light_enabled", true, ChangeTier.LIVE, "Dark light",
                "Black lanterns (Additional Lanterns) give dark light (strength below). Off: plain white light.");
        colorDark = config.percent("dark_light", 0.75, 0.0, 1.0, ChangeTier.LIVE, "Dark light strength",
                "How much the light of black lanterns (Additional Lanterns) darkens what it falls on instead of "
                        + "lighting it white. Mobs still spawn by the game's own light level. 0 gives them plain light.");
        colorEdgeFade = config.percent("edge_fade", 0.7, 0.0, 1.0, ChangeTier.LIVE, "Light color edge fade",
                "How much the color of a light fades where its light runs out: at the edge of a soul torch's reach the "
                        + "light is pale instead of fully blue. 0 keeps the full color to the last light level.");
        colorFlicker = config.percent("flicker", 0.0, 0.0, 1.0, ChangeTier.LIVE, "Firelight flicker",
                "Warm light nearby (of torches, fires, lava and lamps of such a color) wavers slowly, as a fire's does. 0% is off.");
        colorParticles = config.toggle("particles", true, ChangeTier.LIVE, "Colored particles",
                "Smoke, dust and other particles take the color of the light they drift through (flames and other "
                        + "particles that give light keep their own color).");
        emitterScale = config.stringList("emitter_scale", java.util.List.of("botania:*=0.75", "silentgems:*_glowrose=0.75"), ChangeTier.LIVE,
                "Light color scale per block",
                "Scales how much light color and glow in the air a block gives (its game light level is unchanged): "
                        + "\"modid:block=0.5\", \"modid:*=0.75\" for a whole mod or \"modid:*_name=0.75\" for every block ending "
                        + "in _name. Botania's glowing flowers and Silent's Gems glowroses give 25% less by default.");
        config.groupAtEnd("debug", "Debug");
        colorDump = config.toggle("dump_colors", false, ChangeTier.LIVE, "List light colors (for pack makers)",
                "Writes every light-emitting block, the color it gets and why to logs/lumis-light-colors.csv once, "
                        + "when a world is loaded.");

        config.section("glow", "Glow", "Glow: ores whose gems and metal glow faintly in the dark.");
        config.cost("not measured by itself; it is part of the terrain shader.");
        oreGlow = config.featureSwitch("ores", true, "Glowing ores",
                "The colored specks of ores (vanilla and modded: everything tagged as an ore) glow softly, so they "
                        + "show in dark caves; the bloom of the lens effects gives them a halo. Only how they look: they give "
                        + "no light, and mobs spawn as usual.");
        oreGlowStrength = config.percent("ore_strength", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Ore glow",
                "How strongly ore specks glow.");
        oreGlowBlocks = config.stringList("ore_blocks", java.util.List.of(), ChangeTier.REMESH, "More glowing blocks",
                "Extra blocks whose colored specks glow (\"modid:block\" or \"modid:*\"), besides every block tagged as an "
                        + "ore. Start an entry with ! to keep a block from glowing (\"!minecraft:coal_ore\").");

        config.section("wet", "Wet surfaces", "Wet surfaces: rain darkens the ground and makes it reflect the sky.");
        config.cost("not measured by itself; it is part of the terrain shader and works only while the ground is wet.");
        wetSheen = config.featureSwitch("enabled", true, "Wet surfaces in rain",
                "While it rains, ground, roofs and walls the rain reaches turn a little darker and reflect the sky, with "
                        + "raindrops on the ground near you. They dry over about a minute after the rain stops. Not under roofs or "
                        + "trees, not in snow.");
        wetStrength = config.percent("strength", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Wetness",
                "How dark and shiny wet surfaces get.");
        // 0.14.1 (LR-3): label "Rain droplets on ground" (was "Rain rings on wet ground"); the key stays, so saved
        // settings keep working.
        wetRings = config.toggle("rain_rings", true, ChangeTier.LIVE, "Rain droplets on ground",
                "Raindrops splashing rings on upward faces near you while it rains.");

        config.section("lens", "Lens and color", "Lens and color: bloom, a lens flare from the sun, vibrance and a vignette over the picture.");
        config.cost("0.07 to 0.12 ms of GPU time with bloom, one of the larger costs of the Atmosphera mods.");
        lens = config.featureSwitch("enabled", true, "Lens and color effects",
                "Effects on the finished picture, hand included. Off under shaderpacks that do their own bloom and "
                        + "color grading.");
        config.subheading("bloom", "Bloom");
        lensBloomOn = config.toggle("bloom_enabled", true, ChangeTier.LIVE, "Bloom",
                "Bright things glow softly into their surroundings: the sun, lava, lanterns and glowstone at night, "
                        + "sunlit snow. The sky itself does not bloom.");
        lensBloom = config.percent("bloom", 0.5, 0.0, 2.0, ChangeTier.LIVE, "Bloom strength",
                "How strongly bright things glow.");
        lensBloomThreshold = config.percent("bloom_threshold", 0.88, 0.3, 1.0, ChangeTier.LIVE, "Bloom threshold (day)",
                "How bright a pixel must be to bloom in daylight (brightness 0-100%). Lower: more of the picture glows.");
        lensBloomNightThreshold = config.percent("bloom_night_threshold", 0.5, 0.2, 1.0, ChangeTier.LIVE,
                "Bloom threshold (night)", "The same at night, when lights are dimmer on screen.");
        config.subheading("lens_flare", "Lens flare");
        lensFlareOn = config.toggle("lens_flare_enabled", true, ChangeTier.LIVE, "Lens flare",
                "Looking towards the sun: colored ghosts across the screen, a faint halo and a soft glow. Fades as "
                        + "leaves, hills or skybox clouds cover the sun.");
        lensFlare = config.percent("lens_flare", 0.5, 0.0, 2.0, ChangeTier.LIVE, "Lens flare strength",
                "How bright the flare is.");
        config.subheading("vibrance", "Vibrance");
        lensVibranceOn = config.toggle("vibrance_enabled", false, ChangeTier.LIVE, "Vibrance",
                "Like NVIDIA's digital vibrance: dull colors become more vivid while already vivid ones change little.");
        lensVibrance = config.percent("vibrance", 0.65, 0.0, 1.0, ChangeTier.LIVE, "Vibrance amount",
                "50% leaves colors as they are; above it dull colors gain saturation, below it colors fade evenly "
                        + "towards gray (0% = gray).");
        config.subheading("vignette", "Vignette");
        lensVignetteOn = config.toggle("vignette_enabled", false, ChangeTier.LIVE, "Vignette",
                "Shades the corners of the picture towards the vignette color.");
        lensVignette = config.percent("vignette", 0.35, 0.0, 1.0, ChangeTier.LIVE, "Vignette strength",
                "How strongly the corners are shaded.");
        lensVignetteSize = config.percent("vignette_size", 0.6, 0.0, 1.0, ChangeTier.LIVE, "Vignette size",
                "How far in from the corners the shading reaches.");
        lensVignetteColor = config.color("vignette_color", "#000000", ChangeTier.LIVE, "Vignette color",
                "The color the corners are shaded towards, for example #000000 (black, the default) or #1A0F2E.");
        config.register();
        com.solarbiscuit.atmosphera.lumis.sun.LightSet.init();
    }
}
