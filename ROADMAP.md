# Roadmap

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
- [ ] Complete the properties syntax: custom buffer sizes, blend and alpha overrides, raw textures and option screens.

## 0.2.0 — In development, unreleased

- [x] Add pack options and a Sunlight effect.
- [x] Render shadow casters from world geometry, including sections outside the view. Run pack-defined shadow programs. Light opaque geometry before translucent objects. Own temporal buffers and reset them on camera jumps.
- [x] Run the fullscreen and shadow programs of BSL 10.1.10 and Complementary Reimagined and Unbound r5.10.1 in a world.
- [x] Exercise effects, reload, dimension changes and fallback on Windows with 26.4 and 26.4.1.
- [x] Run pack `gbuffers` programs for terrain, water and glass, with block ids from `block.properties`.
- [ ] Run the remaining `gbuffers` programs: sky; entities, block entities and the hand; particles, weather and clouds.
- [ ] Cast shadows from entities and translucent blocks. Support compute programs and 3D textures, which Photon 1.4 needs. Solas, Bliss and Rethinking Voxels remain untested.
- [x] Compare pack output, frame time and memory with Sodium and Iris. See [validation](docs/validation.md#comparison-with-sodium-and-iris). Repeat after each large rendering change.
- [ ] Match Iris pack images. Blocks, shadows, water and glass are close in the test scene. Sky, entities and the hand still differ.
- [ ] Match Iris frame time in BSL, which is about 14% slower here.
- [ ] Keep GPU load low in normal play. Measure load and power at 60 and 144 FPS limits, not only without a limit, and skip passes that cannot change the image.
- [ ] Draw terrain faster than Sodium. This needs our own section meshing, culling and batching, which would also give shadows a source that does not depend on the game's buffers. Benchmark longer render distances first.
- [ ] Verify saved settings and controls manually. Test Linux, AMD, Intel and non-Vulkan fallback.

## Performance and hardware

- Profile representative worlds before choosing bottlenecks. Add asynchronous section meshing, conservative culling, draw batching, GPU retirement and pipeline caches in independently measurable changes.
- Validate jitter, motion vectors and depth reprojection first. Then evaluate DLSS Super Resolution, DLAA, FSR, XeSS and dynamic resolution against the same captures. Review the current official SDK and license for each platform before integration.
- Evaluate frame generation and multi-frame generation only after establishing latency, UI separation, present ownership and lifetime guarantees.
- Introduce portable Vulkan ray queries or ray tracing pipelines behind feature gates. Budget acceleration structure builds, updates and memory. Investigate path tracing separately after establishing denoising and temporal stability.
- Maintain a mod compatibility matrix and automated fallback tests. Publish measurements only with reproducible methodology.

## 0.6.0 — Livermorium reference shader pack

Ship an original shader pack in this repository under `shaderpacks/livermorium/`. Use it as a visual showcase and a working example for shader authors.

- Target ray-traced lighting, reflections and shadows through Vulkan Ray Tracing on NVIDIA RTX and other compatible GPUs. Include a raster fallback and an experimental path tracing preset when available.
- Supply the engine with the depth, motion vectors and temporal data needed for DLSS Super Resolution, DLAA, FSR and XeSS. Demonstrate dynamic resolution, Frame Generation and Multi Frame Generation through Livermorium on supported hardware.
- Include source files, quality presets, integration notes and reproducible comparison scenes. Document which features each preset requires and publish results only for tested configurations.
