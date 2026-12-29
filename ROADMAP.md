# Roadmap

## 0.1.0-alpha.1

The starting point is a working Fabric client, native Vulkan probe, frame interval diagnostics, bounded ZIP inspection and tested temporal input checks. These features do not replace the vanilla renderer.

## Next pull request — one visible, reversible pass

1. Locate the RenderPearl world-color boundary before GUI composition on both supported versions. Document usage flags, formats, ownership and the command submission that releases each image.
2. Import the frame into a minimal executable Rust graph. Build one original fullscreen identity shader and a clearly labeled diagnostic visualization. Use the game command path and reuse its swapchain.
3. Compare the identity output against vanilla captures. Check alpha, underwater scenes, translucent blocks and HUD. Disable the pass if resources cannot be imported safely.
4. Test repeated reload, resize, minimize, fullscreen transitions and shutdown under Vulkan validation. Collect CPU intervals and GPU timestamps separately on Windows and Linux. Require a clean fallback path before enabling any effect by default.

## Pack compatibility

Build fixtures for macros, includes, option profiles, dimension folders, fallback selection, uniform values, samplers, render targets and buffer flips. Add stage rewriting and SPIR-V reflection, followed by shadow, deferred, composite and final execution. Preserve interface ordering and temporal data across passes.

Test Complementary Reimagined, Complementary Unbound, BSL, Solas, Bliss, Photon and Rethinking Voxels with user-supplied, licensed local copies. Every pack is currently unverified. Record exact pack revision, options, game build, hardware, driver, reference captures and known differences. Keep archives out of Git and CI artifacts.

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
