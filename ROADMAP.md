# Roadmap

## 0.1.0-alpha.1

The starting point is a working Fabric client, native Vulkan probe, frame interval diagnostics, bounded ZIP inspection and tested temporal input checks. These features do not replace the vanilla renderer.

## 0.1.0-alpha.2 — World effects

- [x] Run identity, depth and monochrome passes before the HUD on the existing Vulkan device. Measure CPU frame intervals and effect GPU timestamps separately.
- [x] Check synthetic RGBA readback, target resize and resource recreation on Windows.
- [ ] Compare full frames against vanilla in water, translucent geometry and HUD scenes. Verify minimize, fullscreen, repeated reload and shutdown under Vulkan validation on Windows and Linux.

## 0.1.0-alpha.3 — Fullscreen ZIP packs

- [x] Load a restricted GLSL subset with literal includes, numeric defines, simple conditionals, color/depth sampling and alternating render targets. Verify the Amber composite and final passes on the GPU.
- [ ] Support general GLSL preprocessing, custom vertex programs, complete properties syntax, profiles, dimension selection, fallback rules, custom textures, multiple outputs, buffer flips and SPIR-V reflection.

## 0.2.0 — In development, unreleased

The build version identifies the current development target. The README and architecture notes still describe the first alpha.

- [x] Add numeric pack options and a Sunlight effect. The shadow map uses visible depth samples. Lighting runs after world composition.
- [x] Exercise identity, sunlight, reload and fallback in a temporary Minecraft 26.4.1 world on Windows.
- [ ] Render off-screen shadow casters from world geometry. Implement pack-defined shadow and geometry passes, true deferred lighting before translucency and temporal buffer ownership.
- [ ] Complete end-to-end pack rendering. Complementary Reimagined and Unbound r5.10.1, BSL 10.1.10 and Photon 1.4 were inspected only. Dimension-specific and compute programs remain unsupported. Solas, Bliss and Rethinking Voxels remain untested. No third-party pack is verified.
- [ ] Verify saved settings and controls manually, repeat world tests on 26.4, and test Linux, AMD, Intel and non-Vulkan fallback. Update installation, architecture and validation documentation before release.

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
