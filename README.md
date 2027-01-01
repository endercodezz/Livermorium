# Livermorium 0.2.0 (in development)

Livermorium is a client-side Fabric mod for Minecraft Java 26.4 and 26.4.1. It adds shadows, world effects and partial shader pack support to the game's own Vulkan renderer. No version has been released. Builds are for testing.

| | |
| --- | --- |
| ![Coast at noon](docs/images/coast.jpg) | ![Sunset over water](docs/images/sunset.jpg) |
| ![Aurora above a pond](docs/images/aurora.jpg) | ![Colored lamps in a room](docs/images/lamps.jpg) |

These are frames of the built-in **Livermorium** shader pack at its High profile, taken by the test client.

Without a shader pack, Minecraft draws the world itself. Livermorium adds a shadow map, lighting before translucent objects and fullscreen passes. Graphics can upscale the world with FSR 1 and add traced block shadows to Sunlight. The built-in **RTX** effect traces shadows, bounced light, lamps and reflections with hardware rays. What the camera sees directly is still rasterized, and there is no frame generation.

## Install and use

Use Java 25, Fabric Loader 0.20.1 and Fabric Language Kotlin 1.14.4+kotlin.2.5.0. Copy the JAR built for your x86-64 operating system to the instance's `mods` directory. Fabric API, Sodium and Iris are not required. Start with a clean profile. Sodium 0.9.4 for 26.4.x supports shadows and pack terrain on Vulkan devices with multi-draw indirect and nonzero first instance. Pack terrain with Sodium supports block and fluid IDs and section fade. State indices above 65534 appear as unknown. Other Sodium versions and installations with Iris, Nvidium or VulkanMod do not use this integration. Other mods are untested. Effects need the game's Vulkan backend.

Press **F9** on the title screen, in game or in the pause menu after loading finishes. Change all four keys (F9, F8, F7 and C) under **Controls → Key Binds → Livermorium**. The menu follows the game's language, with English and Russian translations.

- **Effect** cycles through Off, the built-in effects and up to 32 ZIP files from the instance's `shaderpacks/` directory. The choice is saved. If an effect fails, it turns off, the vanilla image stays and the reason appears on this screen.
- **Graphics** saves a quality preset per effect. Performance requests a 1024-pixel shadow map at 80 blocks, Balanced 2048 at 128 and Ultra 4096 at 192. They prefer the pack's Low, Medium and Ultra profiles where available. Explicit pack options still win. Custom restores the pack settings. The frame interval is a half-second average, including time in menus. Performance can cap the game at 60, 90, 120 or 144 FPS while the effect is running. A lower game limit still wins.
- **Vanilla | Effect** in Graphics shows the game's world on the left and the selected effect on the right. Each frame refreshes one side, so motion can differ by one frame. Pausing or switching the effect exits comparison.
- **Upscaling** in Graphics offers NVIDIA DLSS, AMD FSR and FSR 1. DLAA keeps the full resolution and only smooths the image. DLSS Quality, Balanced and Performance draw the world at 1/1.5, 1/1.7 or 1/2 of the window's width and height and rebuild the rest from earlier frames. DLSS works with built-in effects and [ZIP shader packs](docs/validation.md#dlss-with-zip-packs). It needs a GeForce RTX card on Windows. The Windows JAR brings everything else. If DLSS cannot run, the button tells you why.
- **DLSS with ZIP packs** replaces the mod's antialiasing and temporarily disables the pack's standard TAA and FXAA switches. Your saved settings stay intact. If you see shimmer or trails, check the pack for other antialiasing settings. Some packs use custom temporal filters that Livermorium cannot disable automatically.
- **Target FPS** in Graphics turns on [dynamic resolution](docs/validation.md#dynamic-resolution). Choose an upscaler first, then select 30, 60, 90, 120, 144, 165 or 240 FPS. The selected upscaling preset is the starting point. The game steps between Quality, Balanced and Performance as GPU load changes. Off keeps a fixed preset and is the default for each effect. DLAA stays at native resolution. The target does not cap FPS or guarantee a frame rate when the CPU, an FPS limit or the lowest available resolution holds the game back.
- **AMD FSR** is FSR 3.1. Like DLSS, it rebuilds the image from earlier frames and has a full-size mode, Native AA. On an RTX 5060 Ti it was [faster than DLSS but a little less clean](docs/validation.md#amd-fsr-31). It is meant for cards from any vendor, but AMD and Intel cards are untested. Windows only.
- **FSR 1** draws the world at 1/1.5 (Quality), 1/1.7 (Balanced) or 1/2 (Performance) of the window's width and height, then upscales and sharpens it. The HUD and menus keep the full resolution. It needs an active effect and pauses during the split view and the game's own post effects, such as spectating a creeper. FSR 1 uses a single frame and does not replace antialiasing.
- **Voxel RT** in Graphics works with Sunlight. It traces rays toward the sun or moon through a grid of full blocks around the camera and adds the contact shadows the shadow map misses. It runs in ordinary shaders and does not use RT cores. The button says when the GPU cannot run it.
- **Options** lists what the selected effect or pack can change, including the pack's own option screens and profiles. `SCENE_GAIN` sets how bright the game's image is when it enters a pack.
- **XeGTAO** in Graphics darkens corners and points of contact using the world's depth. It defaults to off. Choose Identity or Sunlight to enable it. ZIP packs and RTX use their own lighting.
- **Antialiasing** in Graphics switches between Off, SMAA and TAA, and defaults to Off for each effect. SMAA smooths the edges of a single frame at native resolution, before sharpening and the HUD. TAA averages several frames and also calms thin lines and leaves. It works before FSR 1 as well, and is available for all built-in effects except RTX. ZIP packs bring their own. Both pause during split view and the game's own post effects. Select Identity to use them without a shader pack. If TAA looks too soft, raise the RCAS sharpness.
- **RCAS sharpness** in Graphics applies when you leave the screen. Select Identity with FSR 1 off to sharpen the original world without a shader pack. Each effect remembers two strengths. Native resolution defaults to 0% and FSR 1 defaults to 75%. At 0%, FSR 1 still upscales. The HUD stays untouched.
- **Frame timing** shows the p95 of the last 240 CPU frame intervals and the GPU time of the effect. Enable it and open **GPU passes** to see each active program in milliseconds. Each reading includes its mipmap generation. Rows starting with `lv/` measure the renderer's own clears, depth conversions, color transfers and FSR 1. The total includes setup.
- **Test Vulkan** checks shader module creation and reports total device-local heap size. On a device with Ray Query enabled it also traces 1,786 rays through seven small scenes with a triangle and full blocks. The diagnostics screen lists supported and enabled features. A passing result shows **1786/1786**, device-local bytes for both test BLAS, the TLAS and scratch space, and GPU build times in microseconds when available. **Run again** repeats the measurement. The test waits for GPU completion and may pause the game briefly. Start with `-Dlivermorium.disableRayQuery=true` to skip the optional feature request and ray test.
- **Open shaderpacks** opens the folder in your file manager. You can also drop one ZIP up to 64 MiB onto the Livermorium settings screen. After validation, select it with **Effect**. Existing files are never replaced.
- **Compatibility** lists known limitations of the active effect or the reason it failed to load. Enter a world to load the selected pack. Technical messages and pack option names may remain in English.
- **Scan ZIPs** reports what each pack contains in `logs/latest.log`.

Press **F8** in game to switch the current effect off and on. It stays loaded, so the switch is instant. The switch is not saved.

Press **F7** in game to toggle the GPU overlay. It shows FPS, effect GPU time, the presentation path (Vulkan or DXGI) and the Reflex mode. The world size shows the internal resolution followed by the output resolution when they differ. The NVIDIA driver supplies load, memory, temperature, power and clock readings twice a second. Other cards use the game's load estimate.

Hold **C** to zoom in four times with a steady camera, as in OptiFine. In Creative, vanilla also uses C with a number key to save a hotbar.

Built-in effects are Livermorium (the project's own shader pack), Sunlight (sun and moon shadows from terrain, entities and the player), Identity (no change, for testing), Depth, Monochrome and RTX.

### Livermorium shader pack

Choose **Livermorium** under **Effect**. It uses ordinary shaders, so it needs no ray tracing and also works with Sodium.

- Soft sun and moon shadows, tinted by stained glass and water, with light shafts and shaded corners.
- A computed sky with volumetric clouds and their shadows, stars, shooting stars, an aurora on some nights and a rainbow after rain. The Nether and the End have their own look.
- Lamps color the light around them: froglights, soul fire, sea lanterns, redstone, amethyst and more.
- Water with waves, foam, caustics and reflections. Metal, ice, glass and polished stone reflect too, and rain leaves puddles.
- Plants and leaves sway, stronger in rain.

**Pack settings** offers the profiles Low, Medium, High (default) and Ultra, plus every option of the pack. Reflections show only what is on screen. Colored light reaches 64 blocks to each side and 32 up and down, and farther away lamps are plain warm. See [the measurements](docs/validation.md#livermorium-shader-pack). The sources in [`shaderpacks/livermorium/`](shaderpacks/livermorium/shaders) are a working example for pack authors.

### RTX

Choose **RTX: ray tracing** under **Effect**. It replaces the look of the whole world: a computed sky with volumetric clouds, soft traced sun shadows, light that bounces and takes on color, colored light from lamps, reflections in water, metal and polished stone, puddles in rain, and light shafts. It has its own look in the Nether and the End. It needs a card and driver with Vulkan ray queries, such as GeForce RTX, and does not work with Sodium.

- Mobs, players, dropped items and chests cast traced shadows and show in reflections, also behind the camera. You see your own body there in first person. Text, particles and beams are left out.
- Lamps give traced light within about three chunk sections of the camera. Farther away the game's own light levels take over.
- Traced light needs a few frames to settle after a sudden change, so fast motion can show some noise.
- See [the measurements](docs/validation.md#ray-traced-effect) for its cost.

### NVIDIA Reflex

Open **Graphics** and set **Reflex** to On or Boost. It is off by default and changes without a restart. Reflex makes the client wait before it reads your input when the GPU is the limit, so each frame shows newer input. Boost also keeps the GPU clock high and uses more power.

In a scene limited by an RTX 5060 Ti, the time from reading input to a finished frame [fell from 11.8 to 9.1 ms](docs/validation.md#reflex-latency) at the same frame rate. Scenes limited by the CPU, a frame limit or VSync did not change. Reflex needs an NVIDIA driver with `VK_NV_low_latency2` and the game's default Vulkan output. It is unavailable with **Prefer DXGI Present**. Frame generation is still unavailable.

### Experimental client optimizations

Each switch is a JVM argument. All six default to off and stay off with Sodium. See the [measurements and limitations](docs/validation.md#client-workloads-at-16-and-32-chunks).

- `-Dlivermorium.walls=true` skips cows, pigs, sheep, chickens, ordinary and trapped chests and signs when a nearby solid wall covers their padded bounds. This uses a copy of the compiled section's solid mask, up to 512 bytes of bits per section. Sunlight keeps hidden objects in its shadow pass. ZIP packs, RTX, Sodium, EntityCulling, MoreCulling and VulkanMod disable this optimization. Custom models that extend far outside their bounds may be hidden incorrectly.
- `-Dlivermorium.poses=true` reuses consecutive identical chest lid poses and poses of cows and pigs at least 16 blocks away within a model batch. At 48 blocks or farther, adult cows and pigs can also reuse [leg rotations](docs/validation.md#distant-walk-cycles) for up to a quarter tick. A large change in stride forces an earlier update. This can slightly change visible foot positions. Head movement, world position and game ticks are unchanged. ImmediatelyFast, Entity Model Features, MoreCulling and EntityCulling also disable this switch.
- `-Dlivermorium.chunkBudget=true` limits new distant section snapshots to a 0.5 ms window per extraction, allowing at least two when ready and at most 32. A single copy can overrun the window. Sections within two chunks of the camera, edits by the player and rebuilds keep their usual priority. Distant terrain may appear later. The [timing tests](docs/validation.md#timed-section-budget) still show occasional long frames. VulkanMod, Bobby, C2ME and Nvidium also disable it.
- `-Dlivermorium.localChunks=true` limits how many ready chunks the integrated server sends to the local player in one batch. It prioritizes nearby chunks and uses recent client processing times. It can delay distant terrain and does not apply to remote players or servers. It has the same mod exclusions as `chunkBudget` and works independently. [Benchmark results](docs/validation.md#local-chunk-delivery) show smaller bursts and mixed frame times.
- `-Dlivermorium.sectionGrid=true` builds the terrain grid around the camera and updates only the columns that leave the view on one-section moves. It uses the same mod exclusions as `chunkBudget`. See [rebuild and image checks](docs/validation.md#section-grid-rebuilds).
- `-Dlivermorium.quietWorkers=true` runs the game's background workers below normal priority, so chunk loading leaves processor time for the graphics driver. It has the same mod exclusions as `chunkBudget`. Distant terrain may appear later, especially while other programs are busy.

Java's garbage collector causes many of the remaining long frames. In our loading tests, adding `-XX:+UseZGC` to the launcher's JVM arguments together with these switches gave [the fewest long frames](docs/validation.md#worker-priority-and-gc). ZGC can use more memory. The mod cannot change this setting itself.

## Shader packs

While a world is open, saving or replacing the selected ZIP reloads it automatically once the file settles. If a broken ZIP disables the effect, save a corrected copy at the same path to try again.

Packs can assign IDs to items in `shaders/item.properties`. The uniforms `heldItemId` and `heldItemId2` report the main and off hand respectively. Both default to 0 without that file. With it, empty hands and unmapped items report -1. For tagged item models, `currentRenderedItemId` reports the ID of the item being drawn, including dropped items. It returns -1 for an unmapped model and 0 without the file or outside an item draw.

For third-person lighting, subtract `relativeEyePosition` (vec3) from the camera position to find the camera entity's interpolated eyes in world space. `velocity` (float) gives the distance the camera moved in blocks since the previous frame. It is zero when camera history resets.

In the End, `endFlashIntensity` (float) follows the brightness of the sky flash. `endFlashPosition` (vec3) points toward it in view space at a distance of 100 units. Both are zero outside the End.

Livermorium runs a pack's shadow, terrain, water, sky, entity, block entity, hand, particle, weather, cloud, prepare, deferred, composite and final programs. Blocks, water and glass get the pack's lighting, shadows and reflections, including ids from `block.properties` and `entity.properties`. Entities and the player cast shadows, and stained glass and water tint the light when the pack supports it. Packs also draw held maps, block breaking, lightning and beacon beams. With improved transparency, packs draw supported translucent objects, weather and clouds in their own passes. Minecraft still draws world text and lines. The status shows "partial support" and the log lists what is missing.

| Pack | Status on the tested system |
| --- | --- |
| BSL 10.1.10 | Runs, partial |
| Complementary Reimagined and Unbound r5.10.1 | Run, partial |
| Solas 3.10 | Runs, partial. Some geometry, samplers and uniforms are missing |
| Bliss 2.1.2 | Refused. The deferred vertex shader has a conflicting `tanh` declaration |
| Rethinking Voxels r0.1-beta9 | Runs, partial. [Shadows and colored lights tested](docs/validation.md#rethinking-voxels-in-a-world) |
| Photon 1.4 | Runs, partial. Colored lights work. Items get no material of their own |

Compute programs run on the game's Vulkan device with storage buffers, shared memory, barriers and atomics. They can write the pack's color buffers. Storage buffers need a driver with `VK_EXT_pipeline_robustness`. Packs can also declare their own 2D and 3D images, including integer ones, and raw 2D and 3D textures. See [compute programs](docs/architecture.md#compute-programs) and [custom images](docs/architecture.md#custom-images) for formats and restrictions.

Livermorium defines `IS_IRIS`, because packs use that name to decide whether custom images and other extensions of the format are available. It does not define `IRIS_VERSION` or any `IRIS_FEATURE_` names.

Pack code is checked before it reaches the driver, but a pack can still contain a very long loop that hangs the GPU. Use packs you trust.

## Build

Use a JDK 25, Rust stable with Cargo, rustfmt and Clippy (tested with 1.98.0), plus the platform linker. Windows builds use MSVC x64. Linux builds target x86-64 GNU. The wrapper pins Gradle 9.8.0. The default Minecraft version is 26.4.1. Pass `"-PminecraftVersion=26.4"` to test the base release.

PowerShell from the project root

```powershell
$tmp = (New-Item -Force -ItemType Directory .tmp).FullName
$env:TEMP = $env:TMP = $env:TMPDIR = $tmp
$env:CARGO_HOME = "$tmp/cargo"
$env:CARGO_TARGET_DIR = "$tmp/target"
$env:GRADLE_USER_HOME = "$tmp/gradle"
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
.\gradlew.bat --project-cache-dir .tmp/project clean build
```

Linux

```sh
mkdir -p .tmp
export TMPDIR="$PWD/.tmp" CARGO_HOME="$PWD/.tmp/cargo"
export CARGO_TARGET_DIR="$PWD/.tmp/target" GRADLE_USER_HOME="$PWD/.tmp/gradle"
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
bash gradlew --project-cache-dir .tmp/project clean build
```

Find the platform JAR in `build/libs/`. Gradle runs Cargo in release mode, packages the native library and includes dependency notices in `META-INF/native-licenses.txt`. The JVM tests load that JAR and compile every built-in effect, the Amber example and any packs in `.tmp/packs/`. For development, replace `clean build` with `runClient`. Loom uses `.tmp/run/` as the game directory. Keep local test packs in `.tmp/run/shaderpacks/`.

### Build with DLSS and FSR 3.1

Windows builds can include NVIDIA DLSS and AMD FSR 3.1. Neither SDK is not in the repository. `scripts/dlss-sdk.ps1` fetches the three files it needs from [NVIDIA's repository](https://github.com/NVIDIA/DLSS/tree/v310.9.16) with Git and checks their hashes. By running it you accept [NVIDIA's license](https://github.com/NVIDIA/DLSS/blob/v310.9.16/LICENSE.txt).

```powershell
$env:LIVERMORIUM_DLSS_SDK = .\scripts\dlss-sdk.ps1
$env:LIVERMORIUM_FSR_SDK = .\scripts\fsr-sdk.ps1
.\gradlew.bat --project-cache-dir .tmp/project clean build
```

`scripts/fsr-sdk.ps1` does the same for AMD's [libraries and license](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/blob/v2.4.0/Kits/FidelityFX/docs/license.md). CI uses both. Without a variable, the build lacks that upscaler and its name ends with `-no-dlss`, `-no-fsr3` or both. To try another version, put `nvngx_dlss.dll` or both `amd_fidelityfx_*_vk.dll` files in a `livermorium` folder inside the game directory. They are used instead of the included ones.

GPU tests need a real Vulkan device. They run without a visible window, sound or cursor capture.

```sh
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PdisableRayQuery
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=image
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=life
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=items
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=uniforms
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=packs
```

The first checks the Vulkan probe and pixel values. The second repeats it with the ray request disabled. The world tests compare frames with vanilla, exercise window and reload events, check held item IDs, camera motion and End flashes, and run the packs in `.tmp/packs/`. The `items` test deliberately writes a broken ZIP to check recovery, so expect one pack error. Screenshots go to `.tmp/shots/`. Add `-PshowWindow` to the `life` test to include minimize and fullscreen.

- `-PworldTest=materials` swaps the block IDs of white concrete and red glass while water keeps its own ID. Run `./scripts/compare.ps1 -World materials,fade` for both terrain paths.
- `-PworldTest=fade` measures coverage on a newly loaded wall. Pack terrain and water follow the game’s chunk fade setting with a stable pixel pattern beyond 16 blocks.
- `-PworldTest=stalls` loads eight areas in about a minute, alternates the worker priority and splits every submission over 8 ms into its parts. Add `-PstallProfile` for GC overlap and `-PtestZgc` for ZGC. Swap the order with `-PrunSuffix=<name>-swap`.
- `-PworldTest=motion` moves each frame back along the [motion image](docs/architecture.md#motion-image) and compares it with the one before. To look at the image in a normal client, add the JVM argument `-Dlivermorium.motionView=true` and select an effect such as Identity. Gray is still, colors show direction and black is unknown.
- `-PworldTest=pack` checks the Livermorium pack: shadows in every profile, tinted glass, colored lamps, resize, reload and shutdown. `packspeed` measures frame and pass times, so run it alone. `packlook` only takes pictures. Add `-PrunSuffix=` with `day`, `night`, `wild`, `under`, `rain` or `worlds` to choose the scenes.
- `-PworldTest=sky` checks that a pack sky has no gaps and that the sun and moon match their uniforms.
- `-PworldTest=reference -PrunSuffix=iris-<pack>` shoots the pack scene with Iris. Put Iris, Sodium and the pack in `.tmp/gpu-run-reference-iris-<pack>/` and select the pack there first. `packs` then reports how far its image is from that shot.
- `-PworldTest=compute` checks shared memory, storage buffers, atomics and setup programs across resize and reload.
- `-PworldTest=kernels` writes 3D, integer and persistent images from several shader stages, samples raw volumes and checks the resulting screen pixels.
- `-PworldTest=gtao` compares contact shading, open ground and sky with XeGTAO off and on, then checks resize, reload and effect changes.
- `-PworldTest=hdr -PrunSuffix=vulkan` records the active output, main color format and screenshots with and without the HUD. Repeat with `-PrunSuffix=dxgi` on Windows. The test fails if the game falls back to another output. See [HDR output](docs/validation.md#hdr-output).
- `-PworldTest=taa` checks edges, a still view, turning, walking, a mob that leaves and a camera jump with TAA, then resize, reload, FSR 1 and shutdown.
- `-PworldTest=smaa` compares a world and a diagonal with SMAA off and on, then checks RCAS, resize, reload and the FSR 1 bypass.
- `-PworldTest=fsr` checks each FSR 1 mode, standalone sharpening, upscaling without sharpening, resize and reload.
- `-PworldTest=fsr3`, `fsr3time` and `fsr3effects` compare FSR 3.1 with DLSS, measure GPU times and check it with each kind of effect. They need [AMD's library](#build-with-dlss-and-fsr-31).
- `-PworldTest=rays` compares Sunlight with and without Voxel RT beside slabs and full blocks, then combines it with FSR 1, resize and reload.
- `-PworldTest=lights` runs Photon with and without colored lights, then repeats resize, reload and dimension changes. Put `photon-shader.zip` in `.tmp/packs/`.
- `-PworldTest=voxels` runs Rethinking Voxels and checks colored lighting, resize, reload and dimension changes. Put `rethinking-voxels.zip` in `.tmp/packs/`.
- `-PworldTest=heavy` measures Photon and Rethinking Voxels at 1920×1080 in the same frozen terrain view. Supply both ZIPs named above. Run the client alone with Frame timing off. Use a fresh `-PrunSuffix` for default settings. With DLSS available it also measures Quality and reverses the order in the second round. Otherwise it records native results only. Look for `WORLD heavy` and `WORLD speed` in the log.
- `-PworldTest=features` checks pack colors, held maps, special effects and shadows cast from behind the camera. It also checks improved transparency when validation layers are off.
- `-PworldTest=terrain` repeats the window events with BSL and Complementary Reimagined.
- `-PworldTest=profile` logs frame intervals, JVM pauses and GPU time per pass. `-PworldTest=power` runs the same view at 60 and 144 FPS. See [measurements and setup](docs/validation.md#pass-costs-and-long-frames-on-the-rtx-5070-ti) for the ZIP names and telemetry commands.

### Collecting a benchmark on another PC

From a clean checkout in the build environment above, use PowerShell 7 and run `./scripts/weak-pc.ps1`. It starts with a fresh base client. Subsequent clients add the timed section budget, local chunk delivery and section grid updates cumulatively. Use `-GridOnly` for just the last two settings in reverse order. Use `-Repeat` to repeat the chosen set in reverse. Add `-Sodium` for a separate control with a compatible `.tmp/meta/sodium.jar` and optional `.tmp/meta/fabric-api.jar`. Keep the PC on the same power profile throughout.

Review the local `.tmp/weak-*.zip` before sharing. It contains the commit, Windows hardware details when available, benchmark counters and numeric CSVs. Include the GPU memory size and power mode separately, plus CPU, RAM, OS, GPU and driver if automatic detection failed. Raw logs, game files and caches stay local. A failed run stops without publishing or uploading results.

### Paired world tests

With PowerShell and the build environment above, put compatible local Fabric API and Sodium JARs in `.tmp/meta/fabric-api.jar` and `.tmp/meta/sodium.jar`. Run `./scripts/compare.ps1` for image, lifecycle, batching and workload tests with and without Sodium. Each variant has its own game directory and log in `.tmp/`. The lifecycle pair requests all six optimizations and checks the Sodium fallback. Use `./scripts/compare.ps1 -World bench` to run just the workload comparison. Use `./scripts/compare.ps1 -World features` to compare pack objects and shadows with a temporary test pack. The script also accepts `speed` and `terrain` with the packs listed above. The latter checks pack terrain and shadows across resize, reload and dimension changes.

For separate comparisons, pass `-PworldTest=walls` or `-PworldTest=poses` to the GPU test client. Each compares frames with the switch off and on. For chunk scheduling, compare `-PworldTest=bench -PrunSuffix=base` with `-PworldTest=bench -PrunSuffix=budget -PchunkBudget`. Keep other mods out of these directories.

Add `-PstallProfile` to a bench run to correlate frame phases with JFR pauses and waits. The [frame stall comparison](docs/validation.md#frame-stall-comparison) also tests ZGC and a limit on chunk packet processing. These experiments run only in test clients.

See [architecture](docs/architecture.md), [validation](docs/validation.md), and [roadmap](ROADMAP.md). To help, read [contributing](CONTRIBUTING.md).

## License

Copyright 2026-2027 endercodezz. Licensed under the [Apache License 2.0](LICENSE). Third-party dependencies keep their own licenses.

The Windows JAR also contains NVIDIA DLSS, an NVIDIA RTX™ technology, © NVIDIA Corporation. The Apache License does not cover it. It is under the [NVIDIA RTX SDKs License](https://github.com/NVIDIA/DLSS/blob/v310.9.16/LICENSE.txt), and you may not distribute it on its own. See the [notice](licenses/NVIDIA-DLSS-NOTICE.txt) and the [third-party software inside it](licenses/NVIDIA-DLSS-THIRD-PARTY.txt). NVIDIA does not sponsor or endorse this project.

It also contains the FSR 3.1 libraries of the AMD FidelityFX SDK, Copyright (C) Advanced Micro Devices, Inc., under the MIT License. Their license is in `META-INF/amd-fsr` of the JAR.
