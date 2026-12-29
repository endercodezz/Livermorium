# Roadmap

Sizes: **S** is an evening, **M** is a few days, **L** is a project of its own. Good first tasks are marked with a star. An item is done when it has a test or a recorded measurement in [validation](docs/validation.md).

## 0.1.0-alpha.1

The starting point is a working Fabric client, native Vulkan probe, frame interval diagnostics, bounded ZIP inspection and tested temporal input checks. These features do not replace the vanilla renderer.

## 0.1.0-alpha.2 — World effects

- [x] Run identity, depth and monochrome passes before the HUD on the existing Vulkan device. Measure CPU frame intervals and effect GPU timestamps separately.
- [x] Check synthetic RGBA readback, target resize and resource recreation on Windows.
- [x] Compare full frames against vanilla with water, stained glass and the HUD. Exercise resize, minimize, fullscreen, repeated reload and shutdown on Windows.
- [ ] Repeat these checks under Vulkan validation layers and on Linux.

## 0.1.0-alpha.3 — Fullscreen ZIP packs

- [x] Load a restricted GLSL subset with literal includes, numeric defines, simple conditionals, color/depth sampling and alternating render targets. Verify the Amber composite and final passes on the GPU.
- [x] Support general GLSL preprocessing, custom vertex programs, profiles, dimension selection, fallback rules, custom PNG textures, multiple outputs, buffer flips and a SPIR-V gate before RenderPearl's reflection.
- [x] Apply blend and alpha test overrides to terrain and water.
- [ ] S: Support custom buffer sizes.
- [ ] S: Support raw textures.
- [ ] M: Show the option screens that packs define.

## 0.2.0 — In development, unreleased

- [x] Add pack options and a Sunlight effect.
- [x] Render shadow casters from world geometry, including sections outside the view. Run pack-defined shadow programs. Light opaque geometry before translucent objects. Own temporal buffers and reset them on camera jumps.
- [x] Run the fullscreen and shadow programs of BSL 10.1.10 and Complementary Reimagined and Unbound r5.10.1 in a world.
- [x] Exercise effects, reload, dimension changes and fallback on Windows with 26.4 and 26.4.1.
- [x] Run pack `gbuffers` programs for terrain, water and glass, with block ids from `block.properties`.
- [x] Compare pack output, frame time and memory with Sodium and Iris. See [validation](docs/validation.md#comparison-with-sodium-and-iris). Repeat after each large rendering change.
- [x] Light the ground from a torch in either hand when the pack supports it.

### Match Iris in the image

- [ ] M: Draw the sky, sun, moon and stars with `gbuffers_skybasic` and `gbuffers_skytextured`. This should fix the bright band at the horizon in BSL.
- [ ] M: Draw entities and block entities with pack programs. Fill `entityId` and `blockEntityId`.
- [ ] M: Draw the hand and held items with `gbuffers_hand`. A held torch looks dull at night today.
- [ ] M: Draw particles, weather and clouds with pack programs.
- [ ] M: Cast shadows from entities and the player.
- [ ] M: Cast colored shadows from glass and water, with separate depth for translucent blocks.
- [x] S: Fade new chunks in, as the game and Iris do.
- [x] S ★: Fill `heldItemId` and `heldItemId2` from `item.properties`.
- [x] S ★: Fill `relativeEyePosition` and `velocity` for third-person lighting and camera motion.
- [x] S ★: Fill `endFlashIntensity` and `endFlashPosition` for the End.
- [ ] S: Compare one fixed scene with Iris by pixel. Trees must grow the same way in each run.

### Match and beat Iris and Sodium in speed

- [x] S ★: Show GPU time per pass in Frame timing, to see where a pack spends it.
- [x] S: Profile BSL and isolate the cost of preserving translucent draws. See [measurements](docs/validation.md#pass-costs-and-long-frames-on-the-rtx-5070-ti).
- [ ] S: Compare terrain and fullscreen costs with Iris to explain the remaining BSL gap.
- [ ] S: Find the cause of the long frames in Complementary.
- [x] S: Measure GPU load and power at 60 and 144 FPS limits. Without a limit, load is always high.
- [ ] M: Skip work that cannot change the image, such as passes whose output nothing reads.
- [ ] M: Redraw distant shadows less often when neither the sun nor the player has moved far.

Speeding up the game itself has its own stage, [0.4.0](#040--faster-game).

### Run more packs

- [x] S ★: Test Solas, Bliss and Rethinking Voxels and record what each one is missing.
- [ ] M: Support compute programs. Photon 1.4 needs them.
- [ ] M: Support 3D textures and image writes. Photon also needs 3D textures.

### Make it pleasant to use

- [x] Add a key that turns the current effect off and on, for quick comparison.
- [x] S: List the keys in the game's Controls screen, so they can be changed.
- [x] S ★: Add a button that opens the `shaderpacks` folder.
- [x] S ★: Accept a ZIP dropped onto the settings screen.
- [x] S: Reload the current pack when its file changes. Useful for shader authors.
- [x] S: List what a pack is missing on the settings screen.
- [x] S ★: Translate the settings screens, starting with Russian.
- [ ] M: Add a split view with the effect on one side and the vanilla image on the other.

### One simple graphics menu

Pick a preset and play. Options appear only when they work. If the hardware cannot run one, the menu says why.

- [ ] M: Add Performance, Balanced and Ultra presets. They set the shadow map size and distance and the pack's own profile.
- [ ] S: Offer a frame limit in Performance, so the GPU stays cool and quiet.
- [ ] S: Show the measured frame time next to the current preset.
- [ ] L: Add an upscaling choice (Quality, Balanced, Performance, Off) once DLSS, FSR or XeSS works. See [performance and hardware](#performance-and-hardware).
- [ ] L: Add a ray tracing switch once the [reference pack](#060--livermorium-reference-shader-pack) supports it.

### Check before a release

- [ ] S: Verify saved settings and controls by hand.
- [ ] S: Run every world test under Vulkan validation layers.
- [ ] M: Test Linux, AMD, Intel and the fallback on other graphics backends.
- [ ] S: Play for two hours with a pack and watch memory.
- [ ] S: Test together with ten popular mods and publish the list.

## Performance and hardware

See the [NVIDIA RTX engineering notes](docs/nvidia-rtx.md) for source references, Vulkan integration steps and acceptance tests.

- Profile representative worlds before choosing bottlenecks. The tasks are in [0.4.0](#040--faster-game).
- Validate jitter, motion vectors and depth reprojection first. Then evaluate DLSS Super Resolution, DLAA, FSR, XeSS and dynamic resolution against the same captures. Review the current official SDK and license for each platform before integration.
- Evaluate frame generation and multi-frame generation only after establishing latency, UI separation, present ownership and lifetime guarantees.
- [x] Request optional Vulkan ray queries, report support and enablement, and verify hit and miss results on a translated test triangle. See [the probe results](docs/validation.md#vulkan-ray-query).
- [x] Show device features, test BLAS and TLAS allocations, temporary memory and GPU build times in the Vulkan diagnostic screen.
- [ ] S: Trace a Minecraft block-sized cube. Check hit distance and face for rays from all six sides, plus misses outside its bounds.
- [ ] S: Put multiple objects in one TLAS. Verify instance IDs and closest hits for overlapping objects.
- [ ] S: Move and remove instances across submissions. Check both old and new positions and verify that an empty scene returns only misses.
- [ ] M: Render the test rays to an image with distinct hit and miss colors. Compare a GPU readback against a fixed reference mask.
- [ ] M: Schedule section geometry builds in Rust. Reject stale rebuilds and budget acceleration structure memory, updates and retirement.
- [ ] L: Compare ray-traced sun shadows with Sunlight in a fixed terrain scene. Keep the raster fallback. Investigate path tracing after denoising and temporal stability.
- Maintain a mod compatibility matrix and automated fallback tests. Publish measurements only with reproducible methodology.

## 0.3.0 — Light shader pack

An original pack that looks good on weak PCs. It comes before the ray tracing pack because more people can use it.

The goal is 144 FPS, which leaves 6.9 ms for a whole frame. Targets at 1920x1080 in the `speed` test scene:

- At most 0.8 ms added to the frame on an RTX 5060 Ti. For scale, Sunlight adds about 0.3 ms and BSL about 2.6 ms.
- On that card with High, a steady 144 FPS: 99% of frames within 6.9 ms, and GPU load under 30% with the limit on.
- On a card like the GTX 1650, 144 FPS with Low and 120 FPS with Medium.
- On integrated graphics, never below 60 FPS with Low.

These are goals, not results. No weak PC has been tested yet, and a slow processor can miss them without any shaders.

Prepare:

- [ ] S ★: Find someone with a weak PC and record the `speed` test there with effects off, Sunlight and BSL.
- [ ] S: Choose a license for the pack. The rest of the project uses Apache 2.0.
- [ ] S: Create `shaderpacks/livermorium-light/` with a pack that changes nothing, and test that it loads.
- [ ] S: Give every pass a time budget, and record its real cost in [validation](docs/validation.md).

Build the look, one pass at a time:

- [ ] S: Warm sun, cool shade and tone mapping.
- [ ] M: Soft shadows.
- [ ] M: Water with waves and a sky reflection, without ray marching.
- [ ] M: Sky and sunset colors. Needs the pack sky programs from 0.2.0.
- [ ] S: Distance fog that matches the sky.
- [ ] S: Glow around bright blocks at half resolution.
- [ ] S: Waving leaves and grass.

Make it fast:

- [ ] M: Use the cheaper distant shadows from [0.2.0](#match-and-beat-iris-and-sodium-in-speed).
- [ ] S: Add Low, Medium and High profiles. Low must stay close to the cost of Sunlight.
- [ ] M: Lower quality automatically when a frame goes over budget, without visible jumps.
- [ ] L: Render the world at a lower resolution and upscale it with FSR. Check its license first.

Done when every target is measured, and the pack has comparison screenshots with vanilla and BSL.

## 0.4.0 — Faster game

Make the game itself faster, with or without shaders. On a weak PC the game can be slow before any shader runs, so a light pack alone is not enough.

Only the client changes. Mob behavior, redstone and world generation stay as they are. Every optimization has a switch, and turns itself off when another mod already does the same job.

Measure first:

- [ ] S: Benchmark render distances 16 and 32, flying, chunk loading and a crowd of mobs. Compare with and without Sodium.
- [ ] S: Split each frame into processor and GPU time, to see which one holds it back.
- [ ] S ★: Repeat on a weak PC. The development PC is too fast to show these problems.

Work together with Sodium:

- [ ] M: Show shadows and pack terrain when Sodium is installed. Today it turns both off.
- [ ] S: Run the world tests with Sodium in every comparison, so its updates do not break this unnoticed.

Speed up the rest. Check first what mods like EntityCulling and ImmediatelyFast already do:

- [ ] M: Skip mobs and block entities hidden behind walls. They must still cast shadows into view.
- [ ] M: Draw chests, signs and other block entities in batches.
- [ ] S: Update distant animations less often.
- [ ] M: Draw particles in batches and skip the ones outside the view.
- [ ] M: Smooth out stutter while chunks load.

Decide after measuring:

- [ ] L: Draw terrain with our own renderer in Rust. It needs our own meshing, culling and batching, and would give shadows a source that does not depend on the game's buffers. Start only if the measurements show it can clearly beat Sodium.

Done when each optimization has a measurement with the switch on and off, and the image stays the same.

## 0.6.0 — Livermorium reference shader pack

Ship an original shader pack in this repository under `shaderpacks/livermorium/`. Use it as a visual showcase and a working example for shader authors.

- Target ray-traced lighting, reflections and shadows through Vulkan Ray Tracing on NVIDIA RTX and other compatible GPUs. Include a raster fallback and an experimental path tracing preset when available.
- Supply the engine with the depth, motion vectors and temporal data needed for DLSS Super Resolution, DLAA, FSR and XeSS. Demonstrate dynamic resolution, Frame Generation and Multi Frame Generation through Livermorium on supported hardware.
- Include source files, quality presets, integration notes and reproducible comparison scenes. Document which features each preset requires and publish results only for tested configurations.
