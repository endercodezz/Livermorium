# Architecture

## Ownership and control flow

Fabric starts the Kotlin entrypoint. It loads a platform-specific library into a private temporary directory under the game directory and checks JNI ABI 1. Windows can retain a locked DLL after exit. The main hooks run at Minecraft.renderFrame, resource reload completion and Minecraft.close. A separate accessor reads FrontendGpuDevice.backend. The accessor is version-sensitive, so support is restricted to the two tested game versions.

RenderPearl owns presentation, command recording, synchronization, allocation and all long-lived GPU resources. DeviceInfo supplies backend, driver, capabilities and texture limits. The RT indicator reports the extension string exposed by the game. That alone cannot demonstrate that ray tracing features are enabled.

The optional probe compiles built-in GLSL 450 with Minecraft's LWJGL shaderc binding. Kotlin releases compiler and result objects in finally blocks. It passes copied SPIR-V, two borrowed handles and three dispatch addresses from the same live LWJGL device to Rust in one call. Rust uses ash Vulkan types, queries heap sizes and creates a VkShaderModule. The module never enters a pipeline or submission, so it is destroyed immediately. No device, queue, instance or swapchain is created. Raw pointers are trusted only for this synchronous call. A bad pointer or driver fault cannot be recovered by catching a panic.

Frame timing is opt-in. Kotlin reuses a 60-element array. Rust keeps a rolling window and uses nearest-rank p95. Resize, timing changes and reload completion start a fresh generation. Shutdown discards state. The bounded background ZIP reader owns its inputs and can finish independently during shutdown. It never receives device handles.

## Shader packs

[The Iris program reference](https://shaders.properties/current/reference/programs/overview/) describes a family of programs, buffer bindings and program variants. [Deferred passes](https://shaders.properties/current/reference/programs/deferred/) usually separate opaque and translucent geometry. Treating every file as a fullscreen pass would lose this distinction. [VulkanMod](https://modrinth.com/mod/vulkanmod/) replaces the renderer and [Beryl](https://modrinth.com/mod/beryl/) describes an integrated pack. Livermorium uses the game's existing Vulkan backend. Neither project is embedded.

The Rust reader accepts a single shaders root, including one nested in an archive folder. It rejects traversal, duplicate source names, multiple roots, cycles and excessive work. Limits include 64 MiB per archive, 4096 entries, 2 MiB per source, 16 MiB total source, 4 MiB expanded text, 32 levels and 4096 expansions. Only text input is analyzed. The properties reader counts distinct simple key=value assignments. The include resolver supports quoted relative and root paths. Root fragment programs and optional matching vertex files feed a candidate graph. Numeric suffixes determine pass order. Selected translucent variants follow deferred. Uniform counts are lexical and can include repeats. Ordering is an inspection aid.

Missing features include dimension overrides, fallback rules, full Java properties syntax, conditional preprocessing, GLSL compatibility rewriting, sampler and uniform binding, target flipping, compute stages and pack settings. Disabled includes can produce false errors. The probe compiler never receives pack bytes.

## Renderer contracts for subsequent work

- Import game images with explicit format, subresource range, owner, layout, access and completion token. Model read/write edges, insert barriers and retire allocations after the last dependent submission. Pool transient targets by descriptor and generation. Budget memory using actual usage and budget queries.
- Cache pipelines by device and driver identity, shader digest, specialization, vertex layout, attachment formats and render state. Invalidate affected entries on reload. Avoid pipeline creation on the drawing thread.
- Prepare immutable chunk snapshots asynchronously. Drop stale jobs by world and section revision. Cull bounds against the frustum, then use conservative depth-based occlusion with visibility recovery. Batch compatible materials and preserve transparency ordering.
- Keep world color separate from the HUD. Record shadow, opaque geometry, deferred, translucent geometry, composite and final work around the actual game boundaries. Track ping-pong attachments and preserve depth conventions.
- The tested Rust temporal validator checks extents, generation, aliasing and finite jitter. It expects render-resolution color, depth and current-to-previous motion in pixels, plus display-resolution output and optional history. Resize, camera cuts or invalid history require reset. No game image is bound yet. Future providers must translate units, exposure, depth direction and jitter to each SDK contract. [NVIDIA's integration notes](https://developer.nvidia.com/rtx/streamline/get-started) also identify HUD-free inputs and lifetime requirements for generated frames.
- Gate hardware tracing on enabled Vulkan acceleration structure, buffer device address and ray pipeline or ray query features. Confirm extension dependencies, scratch alignment and queue synchronization before building BLAS/TLAS. Use capability checks across vendors. No SDK or vendor DLL ships in this alpha.
