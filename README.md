<p align="center">
  <img src="docs/img/showcase/banner.png" alt="Lumis: light, shadows and shafts for Minecraft Forge 1.20.1" width="100%">
</p>

# Lumis

Lumis is the light mod of the [Atmosphera](https://github.com/SolarBiscuit/Atmosphera) suite for Minecraft 1.20.1 on Forge. It gives the game colored light, sun shadows and volumetric light shafts **without a shaderpack**: no second geometry pass, no shadow map and no G-buffer, so it runs on the same hardware the game already runs on.

> **Client, optional on servers.** Lumis is never required on a server and never blocks joining one. Installed on a server too, it runs only its coral light there; everything else runs on the client. On the client it needs [AtmospheraLib](https://github.com/SolarBiscuit/AtmospheraLib), and it steps aside when a shaderpack replaces the terrain shaders.

## Features

### Colored light

- **Colored lightmap.** Warm block light with a per-dimension Kelvin color, and a time-of-day sky tint. Dimension profiles live in `config/Atmosphera/lumis-dimensions.json` (the Nether is warm and sunless, the End is cool and sunless).
- **Per-emitter color.** Every light source has its own hue, held in a 3D volume around the camera. Light does not color through walls, and neighboring lights blend smoothly instead of meeting at a seam.
- **Light color styles.** Natural, Vivid (the default) or Fantasy, and an optional slow flicker of firelight.
- **Far color.** A coarse second volume colors terrain between the near volume and the render distance, on Embeddium-based renderers and on NeoVoxy LODs.
- **Held and dropped lights.** Lantern and torch color follows the player's hands and dropped items, through CheapLighting's dynamic light sources.
- **Tinted entities and particles.** Mobs, armor and first-person arms take the color of the light they stand in, on Embeddium's fast vertex path, and particles are tinted from the same data.
- **Coral light.** Living coral gives light in its own color. It changes light levels, so the server decides it: it needs Lumis on the server, and mobs that need darkness spawn less near coral. Settings are in `config/Atmosphera/lumis-common.toml`.
- **Glowing ores.** The colored specks of ores, vanilla and modded, glow softly in the dark. They give no light, so mobs spawn as before.
- **Resource-pack colors.** `assets/lumis/light_colors/*.json` overrides the built-in color rules, and a dump command shows where each color came from.

### Sun and shadows

- **Sun-directed shading.** Terrain, entities and distant LODs are shaded by their angle to the sun, and by the moon at night.
- **Heightfield sun shadows.** A horizon map gives soft, accurate shadows from terrain, trees and buildings, plus entity shadows. It rebuilds only when the sun, the window or the terrain changes.
- **LOD shadows.** A coarse second cascade extends the shadows over NeoVoxy and Distant Horizons LODs (not on LOW).
- **The sun you see.** Shadows, shafts and glints follow the sun a skybox actually draws (Nuit Forged), not only the vanilla sun angle.
- **Sun through windows.** A one-bit-per-block occupancy volume lets sunlight and beams pass through windows and roof gaps within about 32 blocks.
- **Leaf dapple.** Moving sun flecks under canopies.
- **Stained-glass tint** (experimental, off by default). Sunlight and beams take the color of stained glass.

### Light shafts and mist

- **Volumetric light shafts.** An energy-conserving march with a two-lobe phase function, so the step count never changes the brightness, and a warm-to-cool height grade.
- **Temporal reprojection.** Half the steps per frame, blended with reprojected history that is clamped against ghosting, for the quality of a full march at a lower cost.
- **Colored mist.** Lantern and portal glow lights the air and stops at walls.
- **Underwater shafts.** Beams in water with the water's density and absorption color, modulated by Torrente's caustics.
- **Mist in rain.** Rain thickens the mist, from not at all to four times (0-150 %, default 50 %: twice); with Stratos a drizzle adds less than a downpour.
- **Fog hand-over.** Mist and a two-layer fog tail continue over LODs as one fog.
- **A real sun.** White-hot, with light round it that is near white at noon and gold at sunset. Styles Radiant, Golden, Resource pack and Classic, on Atmosphera's sky, a skybox's or vanilla's.
- **Bloom** from the sun core, emissive pixels and other known-bright sources.
- **Wet sheen.** In rain, surfaces open to the sky darken a little and gain a sun and sky specular.

### Quality and compatibility

- **Three quality levels,** LOW, MEDIUM and HIGH, for shadows, shafts and colored light, with live options that need no restart.
- **Shaderpack aware.** With a shaderpack that provides a capability, Lumis turns that capability off and logs why.
- **Compatibility.** NeoVoxy LODs and Distant Horizons depth are read through reflection. Chunk meshing only gains one marker bit, for glowing ores.

## Performance

Lumis is built to a budget: **at most 0.15 ms of GPU time at 1440p on the MEDIUM level** (the whole suite is budgeted at 0.6 ms), and at most 0.1 ms of render-thread CPU per frame. On the older NVIDIA RTX 2080 Ti, Lumis 0.17.0 took 0.32 to 0.43 ms at that level.

<p align="center">
  <img src="docs/img/lumis-cost.png" alt="Measured cost of Lumis features against the 0.15 ms budget" width="90%">
</p>

The figures below are the project's own measurements, taken with the in-repo scenes and tools on the RatPack 2.9 test client, an RX 7900 XTX, with every comparison made in one session (feature on, off, on). **They are AMD figures;** Lumis has also been run on an NVIDIA RTX 2080 Ti (Linux), and Intel is untested.

| Metric | Result |
|---|---|
| **Frame rate**, sun shadows on / off / on, 1440p uncapped | 513 / 544 / 519 fps (about 0.09 ms per frame) |
| **GPU**, sun shadows (terrain pass), MEDIUM | about 0.066 ms; horizon map rebuild about 0.06 ms, at most 20 a second only while the sun moves |
| **GPU**, colored light, whole set, 1080p | 0.04 to 0.08 ms |
| **GPU**, temporal light shafts, 1080p MEDIUM | march 0.061 → 0.041 ms (−33 %) plus 0.015 ms for the resolve |
| **Sync**, GL state queries | none for color, far-volume and heightfield uploads or LOD unit binds |
| **CPU**, render thread | about 0.3 % of samples for all of Lumis over a session (loading, noon, moving sun) |
| **Allocation**, steady state, 103 s | 116.7 MB → 42.4 MB (−64 %); 615 MB of Collections of Optimizations callback objects through Lumis's scans → 0 |
| **VRAM**, sun shadows | LOW 1.5 MB, MEDIUM 6 MB, HIGH 24 MB |

Frame rate between separate runs swings far more than these costs, which is why every figure here is a same-session reading.

## Settings

Options are in Video Settings (a page per mod, and Atmosphera Home for all of them: whole mods on or off, presets, profiles), and in `config/Atmosphera/`. Settings are grouped in dropdowns (closed by default, and remembered). Without Xenon or Embeddium, the library's own settings screen (the "Atmosphera..." button in Video Settings, or Config in the Mods list) shows the same groups.

## Requirements

- Minecraft **1.20.1** with Forge **47.x**
- Java **17** or newer
- [AtmospheraLib](https://github.com/SolarBiscuit/AtmospheraLib) **0.19.0** or newer (current builds: Lumis 0.18.2, AtmospheraLib 0.19.0)
- An Embeddium-based terrain renderer (developed and tested with Xenon 0.3.31)
- Optional: NeoVoxy or Voxy for LODs, CheapLighting for held lights, Nuit Forged for skybox suns, Torrente (underwater shafts take its water color; without it they use Lumis's own), Atmosphera (the sunset light color)

## Building

```bash
./gradlew :Lumis:build
```

Lumis builds from the Atmosphera Gradle multi-project: the six repositories checked out side by side under one root that holds `settings.gradle`, `gradle.properties` and the wrapper. It needs a JDK 17 and writes `Lumis/build/libs/lumis-<version>-mc1.20.1-forge.jar`.

## License and attribution

- Lumis is licensed under the **GNU General Public License v3.0 only** ([`LICENSE`](LICENSE)). Copyright (C) 2026 SolarBiscuit.
- Additional terms under GPL-3.0 section 7 are in [`NOTICE`](NOTICE). Every copy or substantial portion that you distribute, original or modified, must keep that notice and credit "SolarBiscuit" with a link to <https://github.com/SolarBiscuit/Lumis>. A modified version must be clearly marked as modified, and must not be presented as the original work or under its name and author without that marking.
- The Lumis jar bundles no third-party libraries. It is built against Minecraft, Forge and AtmospheraLib, which are not redistributed with it.
- Lumis is an independent project. It is not affiliated with, endorsed by, or supported by Mojang Studios, Microsoft, Minecraft Forge or the authors of the mods it works with.

## Reporting issues

Issues belong in the [Lumis issue tracker](https://github.com/SolarBiscuit/Lumis/issues). Please include the Lumis and AtmospheraLib versions, your renderer and shaderpack (if any), your GPU and driver, and `latest.log`. The output of `/atmosphera status` helps.
