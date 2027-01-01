# Roadmap

**1.0 will be the first public release.** All 0.x versions are internal development milestones. CI artifacts are test builds only.

During development, test the change at hand and record relevant measurements. Run the full compatibility and performance suite across supported configurations only during final preparation for 1.0.

Sizes: **S** is an evening, **M** is a few days, **L** is a project of its own. Good first tasks are marked with a star. An item is done when it has a test or a recorded measurement in [validation](docs/validation.md).

## 0.1.0-alpha.1

The starting point is a working Fabric client, native Vulkan probe, frame interval diagnostics, bounded ZIP inspection and tested temporal input checks. These features do not replace the vanilla renderer.

## 0.1.0-alpha.2 — World effects

- [x] Run identity, depth and monochrome passes before the HUD on the existing Vulkan device. Measure CPU frame intervals and effect GPU timestamps separately.
- [x] Check synthetic RGBA readback, target resize and resource recreation on Windows.
- [x] Compare full frames against vanilla with water, stained glass and the HUD. Exercise resize, minimize, fullscreen, repeated reload and shutdown on Windows.
- [x] Repeat these checks under Vulkan validation layers. See [the runs](docs/validation.md#fsr-1-and-voxel-rt).

## 0.1.0-alpha.3 — Fullscreen ZIP packs

- [x] Load a restricted GLSL subset with literal includes, numeric defines, simple conditionals, color/depth sampling and alternating render targets. Verify the Amber composite and final passes on the GPU.
- [x] Support general GLSL preprocessing, custom vertex programs, profiles, dimension selection, fallback rules, custom PNG textures, multiple outputs, buffer flips and a SPIR-V gate before RenderPearl's reflection.
- [x] Apply blend and alpha test overrides to terrain and water.
- [x] S: Support custom buffer sizes.
- [x] S: Support raw 2D and 3D textures. See [custom images](docs/architecture.md#custom-images).
- [x] M: Show the option screens that packs define.

## 0.2.0 — Shader pack compatibility and graphics settings

- [x] Add pack options and a Sunlight effect.
- [x] Render shadow casters from world geometry, including sections outside the view. Run pack-defined shadow programs. Light opaque geometry before translucent objects. Own temporal buffers and reset them on camera jumps.
- [x] Run the fullscreen and shadow programs of BSL 10.1.10 and Complementary Reimagined and Unbound r5.10.1 in a world.
- [x] Exercise effects, reload, dimension changes and fallback on Windows with 26.4 and 26.4.1.
- [x] Run pack `gbuffers` programs for terrain, water and glass, with block ids from `block.properties`.
- [x] Compare pack output, frame time and memory with Sodium and Iris. See [validation](docs/validation.md#comparison-with-sodium-and-iris).
- [x] Light the ground from a torch in either hand when the pack supports it.

### Match Iris in the image

- [x] M: Draw the sky, sun, moon and stars with `gbuffers_skybasic` and `gbuffers_skytextured`. Hide the game's clouds when a pack replaces them, which were the bright band at the horizon in BSL.
- [x] M: Draw entities and block entities with pack programs. Fill `entityId` and `blockEntityId`.
- [x] M: Draw the hand and held items with `gbuffers_hand`.
- [x] M: Draw particles, weather and clouds with pack programs.
- [x] M: Cast shadows from entities and the player.
- [x] M: Cast colored shadows from glass and water, with separate depth for translucent blocks.
- [x] S: Cast shadows from chests and other block entities outside the view.
- [x] S: Draw held maps, block breaking, lightning and beacon beams with pack programs.
- [x] M: Give packs translucent objects, weather and clouds while improved transparency is on.
- [x] S: Fade new chunks in, as the game and Iris do.
- [x] S ★: Fill `heldItemId` and `heldItemId2` from `item.properties`.
- [x] S ★: Fill `relativeEyePosition` and `velocity` for third-person lighting and camera motion.
- [x] S ★: Fill `endFlashIntensity` and `endFlashPosition` for the End.
- [x] S: Compare one fixed scene with Iris by pixel. See [the results](docs/validation.md#image).
- [x] S: Keep the gaps in leaves seen from the side, as Iris does.

### Match and beat Iris and Sodium in speed

- [x] S ★: Show GPU time per pass in Frame timing, to see where a pack spends it.
- [x] S: Profile BSL and isolate the cost of preserving translucent draws. See [measurements](docs/validation.md#pass-costs-and-long-frames-on-the-rtx-5070-ti).
- [x] S: Compare terrain and fullscreen costs with Iris to explain the remaining BSL gap.
- [x] S: Trace long frames in Complementary. [Frame timings](docs/validation.md#bsl-stage-comparison-and-complementary-pauses) show both GC pauses and GPU-bound bursts.
- [x] S: Measure GPU load and power at 60 and 144 FPS limits. Without a limit, load is always high.
- [x] M: Skip work that cannot change the image, such as passes whose output nothing reads.
- [x] M: Redraw distant opaque shadows less often in Performance with vanilla terrain while the sun and player stay nearly still.

Speeding up the game itself has its own stage, [0.4.0](#040--faster-game).

### Run more packs

- [x] S ★: Test Solas, Bliss and Rethinking Voxels and record what each one is missing.
- [x] Run independent screen and volume kernels and sample writable and raw 3D textures. See [supported operations](docs/architecture.md#custom-images).
- [x] M: Extend compute support beyond independent texels with storage buffers, shared memory, barriers and setup and shadowcomp stages. See [compute programs](docs/architecture.md#compute-programs).
- [x] M: Support several custom images and integer volumes for Photon. See [custom images](docs/architecture.md#custom-images).
- [x] M: Run Rethinking Voxels. See [shadow geometry and colored lighting](docs/validation.md#rethinking-voxels-in-a-world).
- [x] S: Report `currentRenderedItemId`, so packs can give held and dropped items their own materials.

### Make it pleasant to use

- [x] Add a key that turns the current effect off and on, for quick comparison.
- [x] S: List the keys in the game's Controls screen, so they can be changed.
- [x] S ★: Add a button that opens the `shaderpacks` folder.
- [x] S ★: Accept a ZIP dropped onto the settings screen.
- [x] S: Reload the current pack when its file changes. Useful for shader authors.
- [x] S: List what a pack is missing on the settings screen.
- [x] S ★: Translate the settings screens, starting with Russian.
- [x] M: Add a split view with the effect on one side and the vanilla image on the other.

### One simple graphics menu

Pick a preset and play. Options appear only when they work. If the hardware cannot run one, the menu says why.

- [x] M: Add Performance, Balanced and Ultra presets. They set the shadow map size and distance and the pack's own profile.
- [x] S: Offer a frame limit in Performance, so the GPU stays cool and quiet.
- [x] S: Show the measured frame time next to the current preset.
- [x] L: Add an upscaling choice (Quality, Balanced, Performance, Off) with FSR 1. See [the checks](docs/validation.md#fsr-1-and-voxel-rt). Temporal upscalers stay in [0.5.0](#050--nvidia-rtx).
- [x] L: Add a ray tracing switch. It traces sun shadows of full blocks through a voxel grid in Sunlight, whose sources live in `shaderpacks/sunlight/`. Hardware rays are a separate effect, RTX.
- [x] S: Show GPU load, memory and temperature in an overlay (F7), and zoom with C.

## Performance and hardware

See the [NVIDIA RTX engineering notes](docs/nvidia-rtx.md) for source references, Vulkan integration steps and acceptance tests.

- Profile representative worlds before choosing bottlenecks. The tasks are in [0.4.0](#040--faster-game).
- FSR 1 and the built-in RTX effect already run in the client. See the remaining work on temporal upscaling, frame generation and lighting in [0.5.0](#050--nvidia-rtx).
- [x] Request optional Vulkan ray queries, report support and enablement, and verify hit and miss results on a translated test triangle. See [the probe results](docs/validation.md#vulkan-ray-query).
- [x] Show device features, test BLAS and TLAS allocations, temporary memory and GPU build times in the Vulkan diagnostic screen.
- [x] Build a BLAS per terrain section and a TLAS per frame in Rust. [World tests](docs/validation.md#ray-traced-effect) cover slab and full-block shadows, block removal and memory use with 512 sections.

Remaining checks for the [terrain ray scene](docs/architecture.md#ray-traced-effect) and the standalone Vulkan probe:

- [x] S: Trace a Minecraft block-sized cube. Check hit distance and face for rays from all six sides, plus misses outside its bounds. See [the checks](docs/validation.md#blocks-overlaps-and-moved-instances).
- [x] S: Put multiple objects in one TLAS. Verify instance IDs and closest hits for overlapping objects.
- [x] S: Move and remove instances across submissions. Check both old and new positions and verify that an empty scene returns only misses.
- [x] M: Render the test rays to an image with distinct hit and miss colors. Compare a GPU readback against a fixed reference mask. See [the checks](docs/validation.md#ray-traced-picture).
- [x] M: Stress rapid section edits. Check that stale meshes disappear, build work stays within the frame budget and old buffers are released only after GPU completion. See [the checks](docs/validation.md#rapid-section-edits).
- [x] M: Repeat the section edits under memory pressure, with more terrain than the memory budget holds. See [pool capacity and recovery](docs/validation.md#section-edits-under-memory-pressure).
- [ ] L: Compare ray-traced sun shadows with Sunlight in a fixed terrain scene. Keep the raster fallback. Investigate path tracing after denoising and temporal stability.
- Maintain automated fallback tests. Publish measurements only with reproducible methodology.

## 0.3.0 — Better image on any card

Built-in options that need neither RTX nor a shader pack. Take code only from the original projects, never from mods that reuse it, and check the license of each file before adding it.

- [x] M: Add depth-based [XeGTAO](https://github.com/GameTechDev/XeGTAO) before translucent objects in Identity and Sunlight. Keep it off for ZIP packs and RTX. See [contact shading and GPU timings](docs/validation.md#xegtao).
- [x] M: Add [SMAA](https://github.com/iryoku/smaa) at native resolution before sharpening and the HUD. See [image and GPU checks](docs/validation.md#smaa-1x).
- [x] S: Add [standalone RCAS](docs/validation.md#standalone-rcas) at native resolution, off by default. Keep separate strength settings for native resolution and FSR 1 and sharpen only once.
- [x] S: Check [HDR output feasibility](docs/validation.md#hdr-output). Both game presentation paths use 8-bit SDR. Revisit HDR if the game supports an HDR surface and preserves the scene's dynamic range through presentation.

Record screenshots and GPU timings with each effect on and off in [validation](docs/validation.md). For HDR, record which output paths were tested and whether they can support HDR. Shipping HDR is outside this milestone.

## 0.4.0 — Faster game

Make the game itself faster, with or without shaders. The game can be slow before any shader runs, so fast shaders alone are not enough.

These changes ship with the client. Local chunk delivery also runs on its integrated server for the host's in-memory connection. Mob behavior, redstone and world generation stay as they are. Each optimization has a switch and disables itself for known conflicting mods.

See [measurements and test conditions](docs/validation.md#client-workloads-at-16-and-32-chunks). All six experiments are opt-in.

Measure first:

- [x] S: Benchmark render distances 16 and 32, flying, chunk loading and a crowd of mobs. Compare with and without Sodium.
- [x] S: Split each frame into processor and GPU time, to see which one holds it back.

Work together with Sodium:

- [x] M: Show shadows and pack terrain with Sodium 0.9.4. See [the GPU checks](docs/validation.md#sodium-terrain-and-shadows).
- [x] M: Supply block IDs and section fade to packs with Sodium 0.9.4. See [material and coverage checks](docs/validation.md#sodium-material-ids-and-fade).
- [x] S: Add paired world tests with and without Sodium to catch compatibility regressions.

Speed up the rest. Check first what mods like EntityCulling and ImmediatelyFast already do:

- [x] M: Skip supported farm animals, chests and signs hidden behind walls. [Sunlight checks](docs/validation.md#shadows-through-a-wall-opening) verify visible shadows from a cow and a chest. This remains opt-in. ZIP packs and RTX keep the original draws.
- [x] M: Draw chests, signs and other block entities in batches. [Paired GPU tests](docs/validation.md#block-entity-batches) verify existing grouping for seven types, including sign text, Sunlight shadows and a ZIP pack.
- [x] S: Update distant animations less often. The opt-in pose switch [reuses leg rotations](docs/validation.md#distant-walk-cycles) for adult cows and pigs at least 48 blocks away, with early updates for rapid changes.
- [x] M: Draw particles in batches and skip the ones outside the view. Verified the existing quad particle path with and without Sodium.
- [x] M: Limit [local chunk delivery](docs/validation.md#local-chunk-delivery) before serialization. Verify the batch ceiling and coverage at distances 16 and 32.
- [x] M: Build the [section grid](docs/validation.md#section-grid-rebuilds) around the camera and update only the columns that leave the view. Verify every section after movement.
- [x] M: Smooth out remaining stalls during chunk loading. [Submission waits](docs/validation.md#worker-priority-and-gc) came from busy worker threads, and most other long frames from GC and grid rebuilds. With every loading switch and ZGC, eight loads on the development PC had no frame over 35 ms. Client packet pacing remains a [benchmark experiment](docs/validation.md#frame-stall-comparison).

Decide after measuring:

- [x] Decide whether to draw terrain with our own renderer in Rust. Not now. The measured loading stalls came from thread scheduling, GC and grid rebuilds, which a new renderer would not remove, and nothing measured so far shows it could beat Sodium. Reconsider if weak PC results point to terrain drawing.

Done when each optimization has a measurement with the switch on and off, and the image stays the same.

## 0.5.0 — NVIDIA RTX

Bring the RTX features that work with Vulkan to Minecraft. Every feature is optional, shows up only when the hardware supports it, and leaves the normal renderer untouched when off. See [what Vulkan supports today](docs/nvidia-rtx.md#vulkan-support-by-feature). Review the license of each SDK before adding it.

Prepare the data that every feature below needs:

- [x] M: Render motion vectors for terrain and the sky, with a debug view. See [how they are drawn](docs/architecture.md#motion-image) and [the checks](docs/validation.md#terrain-motion).
- [x] M: Render motion vectors for mobs, block entities and items. See [the checks](docs/validation.md#object-motion).
- [x] M: Render motion vectors for water, particles, falling blocks and pistons. The hand stays at display resolution and needs none. See [the checks](docs/validation.md#moving-blocks-particles-and-water).
- [x] M: Add camera jitter and check depth and motion with it. It drives the built-in [TAA](docs/validation.md#temporal-antialiasing), which needs no vendor library.
- [x] S: Capture [world color before the HUD](docs/validation.md#world-color-before-the-hud) alongside the finished frame on demand.
- [x] M: Render the HUD into a separate transparent image and [verify composition](docs/validation.md#hud-composition) against the game's output.

Upscaling and antialiasing:

- [x] M: DLAA at full resolution. See [how it works](docs/architecture.md#nvidia-dlss) and [the checks](docs/validation.md#nvidia-dlss).
- [x] M: DLSS Super Resolution with Quality, Balanced and Performance modes.
- [x] S: Bundle DLSS in the Windows JAR with NVIDIA's license and notices. See [how it is built](README.md#build-with-dlss).
- [x] M: DLSS with ZIP packs. See [the GPU checks](docs/validation.md#dlss-with-zip-packs).
- [x] S: Adjust FSR 1 and DLSS resolution toward a chosen GPU frame budget. See [dynamic resolution](docs/validation.md#dynamic-resolution).

FSR 3.1, FSR 4 and XeSS use the same data as DLSS, so AMD and Intel cards benefit too. Unlike the finished FSR 1, they build each image from several frames. See [the comparison and plan](docs/upscalers.md).

- [x] S: Start and stop FSR 3.1 on the game's device. See [how it works](docs/architecture.md#amd-fsr-31).
- [x] L: Upscale with FSR 3.1 on Windows and compare it with DLSS. See [the checks](docs/validation.md#amd-fsr-31).
- [x] M: Ship AMD's library in the Windows JAR and offer FSR 3.1 in the menu.
- [ ] S: Test FSR 3.1 on an AMD and an Intel card. FSR 1 stays as a simple fallback.
- [ ] M: FSR 4 on supported Radeon cards, experimental until tested on one.
- [ ] M: XeSS, once it can be tested on Intel Arc.
- [ ] M: FSR 3.1 on Linux, built from source.

Latency and frame generation:

- [x] S: Add opt-in [Vulkan low latency pacing and frame markers](docs/validation.md#vulkan-low-latency) on the game's swapchain.
- [x] M: Offer Reflex in Graphics and [measure latency](docs/validation.md#reflex-latency) with it on and off.
- [x] S: Read what [Streamline needs](docs/nvidia-rtx.md#streamline-path-for-frame-generation) for frame generation on Vulkan.
- [ ] M: Run Streamline's own Reflex on the game's device, without frame generation. This comes before DLSS Frame Generation.
- [x] M: Compare presenting frames through Vulkan and through the game's own Direct3D 12 output on Windows. Rendering stays in Vulkan. See [the paired measurements](docs/validation.md#vulkan-and-dxgi-presentation).
- [ ] L: DLSS Frame Generation on RTX 40 and newer. It takes over presentation, so document who owns the swapchain first.
- [ ] M: Multi Frame Generation on RTX 50.
- [ ] S: Show rendered FPS, displayed FPS and latency separately, so generated frames never hide a slow game.

Very heavy packs at a comfortable frame rate. This is a main direction for the mod: run shaders that are too slow on their own, and let upscaling and frame generation make up the difference.

- [x] M: Record [native frame rates](docs/validation.md#heavy-pack-frame-rates) for Photon and Rethinking Voxels.
- [x] M: Render both packs below display resolution with DLSS Quality and [compare real frame rates](docs/validation.md#heavy-pack-frame-rates). Rethinking Voxels gained about 20% in the test scene. Photon needs further profiling.
- [ ] L: Add frame generation on top with Reflex. Find the lowest real frame rate that still feels good and looks clean.
- [ ] S: Offer this as one preset that shows both frame rates, with a simple fallback on cards without frame generation.

Ray-traced light builds on the [terrain ray scene](#performance-and-hardware). The [checks](docs/validation.md#ray-traced-effect) cover terrain, mobs and the player.

- [x] L: Sun shadows, ambient occlusion and reflections, in the built-in RTX effect. See [the checks](docs/validation.md#ray-traced-effect).
- [x] M: Add mob and player geometry to the ray scene. See [the checks](docs/validation.md#ray-traced-effect).
- [x] L: Colored light from torches and other lamps near the camera.
- [ ] L: Many more lamps with RTXDI.
- [x] M: One bounce of light with a history of past frames.
- [ ] L: More bounces with a radiance cache (SHaRC).
- [ ] L: Replace the simple noise filter with NRD on any card, and with DLSS Ray Reconstruction on RTX.
- [ ] L: Path tracing as an experimental preset.

Research, not promised:

- [ ] Opacity micromaps for faster rays through leaves and grass.
- [ ] RTX Mega Geometry for large render distances.
- [ ] Shader Execution Reordering for path tracing.
- [ ] Neural texture compression for high-resolution packs, and neural shaders.
- [ ] DLSS 5 neural rendering, once NVIDIA documents Vulkan support. Check that it keeps Minecraft's look.
- [ ] Dynamic Multi Frame Generation, if the Direct3D 12 output works for it.

Done when each feature has image and timing comparisons with the switch on and off, and unsupported hardware falls back cleanly.

## 0.6.0 — Livermorium reference shader pack

Ship an original shader pack in this repository under `shaderpacks/livermorium/`. Use it as a visual showcase and a working example for shader authors. There is no separate light pack. This one has to be fast as well.

- [x] L: Write the raster pack: shadows, sky, clouds, water, reflections and colored lamps. It is the built-in effect **Livermorium**. See [the checks](docs/validation.md#livermorium-shader-pack).
- Target ray-traced lighting, reflections and shadows through Vulkan Ray Tracing on NVIDIA RTX and other compatible GPUs. Include a raster fallback and an experimental path tracing preset when available.
- Use the upscaling, frame generation and ray tracing from [0.5.0](#050--nvidia-rtx). The pack must also look good with all of them off.
- Include source files, quality presets, integration notes and reproducible comparison scenes. Document which features each preset requires and publish results only for tested configurations.

Keep it fast. The goal is 144 FPS, which leaves 6.9 ms for a whole frame:

- [x] S: On an RTX 5060 Ti at 1920x1080 in the `speed` test scene, keep 99% of frames within 6.9 ms with the default preset, without upscaling or generated frames. [Measured](docs/validation.md#livermorium-shader-pack): 3.0 ms.
- [x] S: Give every pass a time budget and record its real cost in [validation](docs/validation.md).
- [x] S: Add Low, Medium, High and Ultra profiles. All of them are raster for now.
- [ ] M: Use the cheaper distant shadows from [0.2.0](#match-and-beat-iris-and-sodium-in-speed).
- [ ] M: Lower quality automatically when a frame goes over budget, without visible jumps.
- [x] S: Choose a license for the pack. It uses Apache 2.0 like the rest of the project.

## 1.0 — Final testing and first public release

Run these checks on the release candidate and record the configurations, results and known limitations in [validation](docs/validation.md).

- [ ] Build a compatibility matrix covering supported operating systems, GPUs, drivers, game versions, mods and shader packs. Verify fallbacks where optional features are unavailable.
- [ ] Repeat the world effects checks on real GPUs on Windows and Linux, including image comparisons, Vulkan validation, resize, minimize, fullscreen, repeated reload and shutdown.
- [ ] Repeat the 0.4.0 benchmarks on a low-end PC at 16 and 32 chunks, including flight, chunk loading and crowds of mobs. Compare CPU and GPU times with and without Sodium.
- [ ] Repeat the Sodium and Iris comparisons across the selected packs and hardware. Check image quality, frame times and memory use.
- [ ] Publish 1.0 after final testing.
