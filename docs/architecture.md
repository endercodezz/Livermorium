# Architecture

## Ownership and control flow

Fabric starts the Kotlin entrypoint. It loads a platform-specific library into a private temporary directory under the game directory and checks JNI ABI 8. Windows can retain a locked DLL after exit. The main hooks run at Minecraft.renderFrame, resource reload completion and Minecraft.close. LevelRenderer hooks place the world effects. A separate accessor reads FrontendGpuDevice.backend. These hooks are version-sensitive, so support is restricted to the two tested game versions.

RenderPearl owns presentation and frame rendering. DeviceInfo supplies backend, driver and texture limits. The optional ray diagnostic uses a private command pool and fence on the existing graphics queue.

The basic module probe compiles built-in GLSL 450 with Minecraft's LWJGL shaderc binding. Kotlin releases compiler and result objects in finally blocks. It passes copied SPIR-V, two borrowed handles and three dispatch addresses from the same live LWJGL device to Rust in one call. Rust uses ash Vulkan types, queries heap sizes and creates a VkShaderModule. The module never enters a pipeline or submission, so it is destroyed immediately. No device, queue, instance or swapchain is created. Raw pointers are trusted only for this synchronous call. A bad pointer or driver fault cannot be recovered by catching a panic.

## Terrain section grid

On the client thread, `sectionGrid` maps each initial X/Z slot to the congruent world column within the camera radius. The game still calls its normal first reposition, including when the camera moved during construction. Newly constructed render sections have no previous bounds, tasks or allocations. They skip that first reset. Later resets still cancel tasks and use the dispatcher's copy lock. Only the shared, allocation-free EMPTY and UNCOMPILED markers skip buffer removal.

When the center moves by at most one section on each horizontal axis, the incoming columns reuse the outgoing slots. An X strip includes the corner and the Z strip excludes it. The old center stays valid for lookups until the last node has moved. Each changed node still goes through the game's setter. Dirty flags, live mesh release and occlusion graph invalidation remain under game control. Initial placement, larger teleports and unfamiliar storage types use the original scan.

## Worker priority

The game's shared pool has one thread fewer than the processor has logical cores. World generation and section builds can keep all of them busy. The render thread already runs at the highest Java priority, but the graphics driver's own threads run at normal priority and compete with the workers. Submission then waits for an older frame that the GPU finished long ago.

`quietWorkers` sets each new pool thread to Java priority 3 as the pool creates it. Thread count, task order and the server, render and driver threads are unchanged. The hook is not applied when the switch is off.

## Local chunk delivery

The optional `localChunks` switch applies to the integrated server's in-memory connection. The client thread measures full chunk handling after the network handoff. Every eight chunks it publishes an immutable pair of elapsed time and completion timestamp. A level clear or a one-second gap resets the sample. The server never reads the client world, packet queue or render state.

The sender calls Rust once per nonempty ready list. It supplies vanilla send credit, outstanding batch count, the previous ceiling and the latest sample. The scheduler targets 4 ms of handler work, starts with a target of 16 chunks when timing is unavailable, and caps growth at four chunks per batch. The maximum is 32, 16, 10 or 8 chunks with zero, one, two or at least three outstanding batches. The game's credit can reduce this further. A stale sample expires after one second. Invalid credit or a native panic leaves the original selection intact.

Minecraft orders ready chunks by distance. The hook shortens that list before the game removes entries from its pending set. Deferred positions stay in the game's ownership and can still be dropped or reprioritized when the player moves. Serialization, packet order within the selected prefix, acknowledgements and disconnect handling stay with the game. Multiple batches can reach one frame. The controller cannot interrupt a running handler.

## Vulkan ray diagnostic

Before device creation, RayFeatureHooks adds one optional RenderPearl feature set. It groups KHR ray queries, acceleration structures, deferred host operations and the core Vulkan 1.2 buffer device address feature. The Vulkan 1.2 structure is shared with the game. No ray tracing pipeline or shader binding table is required. The menu compares physical support with the feature set selected by the live device and distinguishes unknown, unsupported, supported but disabled, and enabled. Only the test confirms execution.

Test Vulkan runs on the render thread outside queue submission. After the basic probe succeeds, an enabled device receives one batched JNI call with loader and game handles, queue family and a built-in GLSL compute shader compiled for Vulkan 1.2. Pack shaders never enter this path. Rust checks the compute queue, triangle format, scratch alignment and entry points. It builds a BLAS for a triangle and one for a full block, then runs seven scenes in separate submissions. [cases.rs](../native/src/ray/cases.rs) holds the geometry, the rays and the expected instance ID, face and distance of every ray outside the picture:

- The triangle at x = 0, then at x = 4, with one ray at each place.
- A block away from the origin. One ray hits each of its six sides and four more pass 0.01 blocks outside the edges of that side.
- Three overlapping blocks with their own IDs, where the closest one must win.
- The same rays after one block moved and another was removed.
- The same rays with no instances at all.
- A 48×36 picture of three overlapping blocks with one ray per pixel. The shader writes misses in black and hits in a color made of the instance ID and the side. Rust reads the image back and compares every pixel with the fixed [mask](../native/src/ray/mask.txt). A Rust test checks the mask against a separate intersection routine and confirms that tiny camera shifts leave it unchanged.

Every scene rebuilds the same TLAS in place, so instances left over from the previous submission would show up as wrong hits. Result slots and the image start with a value that is neither a hit nor a miss, so a ray that never ran fails the test.

`RayProbeTest` runs the same probe during the Gradle build, without a client or a window. The game's device only exists inside a running client, so the test creates its own instance, device and queue and destroys them afterwards. It presents nothing and never runs inside the mod. Without a Vulkan loader or a device with ray queries, the test is skipped. `RaySectionTest` uses the same kind of device to run the real terrain scene through [rapid section edits](validation.md#rapid-section-edits).

The diagnostic records its own builds and dispatches with build-to-read and shader-to-host barriers. It submits synchronously on the same render thread that owns the game queue. Host-visible buffers require coherent memory. All data, descriptors, scratch and command resources stay live until the fence completes. A failed fence wait tries queue idle unless the device was lost. If completion still cannot be established, retaining the resources is safer than freeing them in flight. No game command buffers, images, device, queues or presentation resources are destroyed. This blocking diagnostic is only suitable for explicit tests.

The same JNI call returns six signed 64-bit values on success. The first three count device-local allocation bytes for both BLAS storage buffers, the TLAS storage buffer and the three scratch buffers. Each buffer has its own allocation, so this includes padding. The sum is their simultaneous allocation during the probe. It excludes host inputs, the picture, readback, driver bookkeeping and unrelated game allocations.

The next two values are GPU nanoseconds for both BLAS builds and for all seven TLAS builds together. The last one counts the rays that passed. Each submission resets three timestamp slots and records the start, the BLAS boundary and the end of the TLAS build before dispatch. The intervals include synchronization between builds. After the fence, Rust masks counter wrap using the queue family's valid bits and converts ticks using the device timestamp period. Both times are -1 if queries are unsupported or unavailable. The menu clears old measurements on each attempt and device change.

## Frame timing and background tasks

Frame timing is opt-in. Kotlin reuses a 60-element array. Rust keeps a rolling window and uses nearest-rank p95. Resize, timing changes and reload completion start a fresh generation. Shutdown discards state. The bounded background ZIP reader owns its inputs and can finish independently during shutdown. It never receives device handles.

The GPU breakdown is part of the same option. Each program and each clear, depth conversion or transfer owns one game timer query. The render thread polls it and never waits. A timer whose result is not ready skips that frame. The game already averages three results and converts ticks to nanoseconds. The chain closes its timers with its other resources.

## Shader packs

[The Iris program reference](https://shaders.properties/current/reference/programs/overview/) describes a family of programs, buffer bindings and program variants. [Deferred passes](https://shaders.properties/current/reference/programs/deferred/) usually separate opaque and translucent geometry. Treating every file as a fullscreen pass would lose this distinction. [VulkanMod](https://modrinth.com/mod/vulkanmod/) replaces the renderer and [Beryl](https://modrinth.com/mod/beryl/) describes an integrated pack. Livermorium uses the game's existing Vulkan backend. Neither project is embedded.

The Rust reader accepts a single shaders root, including one nested in an archive folder. It rejects traversal, duplicate source names, multiple roots, cycles and excessive work. Limits include 64 MiB per archive, 4096 entries, 2 MiB per source, 16 MiB total source, 4 MiB expanded text, 32 levels and 4096 expansions. Only text input is analyzed. The properties reader counts distinct simple key=value assignments. The include resolver supports quoted relative and root paths. Root fragment programs and optional matching vertex files feed a candidate graph. Numeric suffixes determine pass order. Selected translucent variants follow deferred. Uniform counts are lexical and can include repeats. Ordering is an inspection aid.

The limits above also apply to packs that are rendered. The shader compiler and the custom uniforms follow nested expressions on the stack, so the planner refuses an expression with more than 4096 nested tokens and a custom uniform with more than 2048 tokens. The compiler runs on a thread with a 64 MiB stack. A profile can include others up to 1024 words in total, and a pack can bring 32 textures. The inspection report never decides what runs.

## Pack planning

Built-in effects and ZIP packs share one path. `native/src/pipeline/` picks the dimension folder, falls back to the root, reads properties, profiles and options, and orders the shadow, terrain, water, prepare, deferred, composite and final programs. `ids.rs` reads `block.properties`, `item.properties` and `entity.properties`. A worker resolves the names against the game registries when loading the pack. `preprocess/` expands macros, conditionals and includes within a work budget. `glsl/` parses declarations and rewrites shader stages to Vulkan GLSL with generated resources. Unused declarations are dropped. A program that reads an unsupported resource is refused.

Kotlin receives a JSON plan, compiles it with shaderc on worker threads and passes each module to `spirv.rs`. That gate allows a short list of capabilities, one entry point, descriptor set zero and the declared bindings. It forbids image writes, atomics and extensions. RenderPearl then validates and reflects the module. The gate does not bound loops.

On the Kotlin side `WorldEffects` loads the selected effect and `WorldObjects` collects what the game batched. `Chain` owns the GPU objects of one plan and keeps the order of its frame. Its parts are:

| Part | Task |
| --- | --- |
| `Canvas` | Samplers, timers, fullscreen passes and pipelines of the renderer itself |
| `Targets` | Color and depth images at the size of the world |
| `Resources` | Everything programs read by name |
| `Programs` | Compiled pipelines of the pack |
| `WorldDraws`, `ShadowMap` | Terrain, sky and objects as the camera and the light see them |
| `MotionImage`, `PostProcess`, `Comparison` | Motion, antialiasing, upscaling and the split view |

Each frame makes one JNI call. Kotlin passes one float array in schema order and Rust returns the std140 block, including custom uniforms. Uniforms that are not supplied read zero and are listed in the log.

## World rendering

All work uses the game's device, queue and encoder on the render thread. No device or swapchain is created.

1. `LevelRenderer.render` starts. The chain builds one pipeline per frame until it is ready, so loading does not stall one long frame.
2. The game draws opaque geometry and the sky. While an effect is active, classic transparency is held back and the main pass ends. Improved transparency already uses its own pass.
3. The chain draws the shadow map before the main pass. After it, a pack's terrain program draws the visible sections into the pack's buffers, tested against the game's depth. The chain converts reversed-Z depth to the 0..1 depth packs expect, runs prepare and deferred passes, draws water and glass, and writes the result back.
4. The game draws whatever the pack has no program for in a new pass that loads the same targets.
5. Whatever the game added since step 3 is merged into the pack's own image, which keeps its wider range. Before the hand and HUD, composite and final passes run on the finished world.

With effects off, the game keeps its original single pass.

The shadow map reads the game's own chunk buffers with indirect draws. It includes compiled sections outside the camera view. Sections the game has not compiled yet are missing. This path needs multi-draw indirect terrain.

Each color buffer has a front and a back image. A pass writes back images, then the listed buffers swap. Buffers that a pack does not clear keep their content between frames. Resize recreates all images. A dimension change or reload replaces the chain. A camera jump of more than 32 blocks clears history. Chunk buffers are borrowed for the current frame only. The chain owns everything else, and RenderPearl delays destruction until submitted frames finish.

With the vanilla renderer, pack terrain uses the draws the game prepared, without copying geometry. The section compiler stores each face's block state in a word the game leaves unused, and a table maps it to the pack's id. If a terrain program fails to compile, the game keeps drawing its own terrain and the log says so.

One terrain program draws solid and cut-out blocks. Unless the pack sets its own alpha test, a push constant gives each layer the game's limit: none for solid blocks and 0.5 for cut-out ones. The game prepares the smaller images of cut-out textures for that value, so a lower limit would fill the gaps in leaves.

Terrain and water programs also read the game's visibility per section and discard a growing share of pixels while a chunk fades in. This needs one free varying. A pack that already uses all 16 draws without the fade.

With Sodium 0.9.4 the render thread borrows compact geometry directly from the current region allocations. The arena allocation hook adds uniform texel usage. The shader reads five 32-bit words per vertex because section offsets need not align to a four-word texel. A negative second offset selects this layout. The camera follows the visible lists and local translucent indices. The light visits loaded regions intersecting its volume, including those outside the camera. The integration retains no geometry or segment references across frames. The version check protects access to private allocation fields. Sodium is a compile-only dependency under PolyForm Shield 1.0.0 and is not distributed with the mod.

Sodium bakes occlusion into vertex color. A mesh worker scopes the block state to model emission and uses the fluid's own state for fluid faces. Each 20-byte vertex has two position words with three ten-bit coordinates each. The two spare bits per word carry four bits of the state index plus one, low nibble first across the four corners. Zero means unknown, including state indices above 65534. The shader masks the coordinate fields as before and looks up the reconstructed index in the current pack's table, so a pack change needs no mesh rebuild. The mixin gate checks the exact Sodium version and incompatible mods before applying hooks that depend on its encoder layout.

The render thread mirrors Sodium's upload timestamps in a weak-key table per region. Times are relative to the region's creation. Missing and negative timestamps mean full coverage. A zero fade duration bypasses the lookup. Visible draws pass the resulting fraction through the existing section attribute to terrain and water. Shadow draws stay fully visible.

The game always draws its own sky. When a pack has sky programs, the chain then replaces every pixel that still holds the cleared depth, after the terrain so hidden sky is never shaded. It first fills those pixels with the fog color, then draws the game's own sun, moon, star and End geometry with the pack's programs. The sky disc comes from the chain's own buffer and continues below the horizon, because packs compute their sky per pixel and expect geometry everywhere. The transform, color and `renderStage` of each draw are push constants. If either program is missing or fails, the game's whole sky stays. The End needs only the textured program.

The End flash is left out when a pack reads `endFlashPosition`, since such a pack shows it in its own way. The game's clouds are left out when a pack sets `clouds=off` or its `gbuffers_clouds` program starts with `discard`.

### Objects, hand, particles and weather

The chain does not build this geometry. The game batches it as usual, then its own drawing code runs once against a recorder instead of a render pass. The recorder keeps each draw's pipeline state, texture, transforms and borrowed buffer slices for the current frame. The chain replays them with the pack's programs, and the game's later pass skips the draws a pack program took. A draw without a program stays with the game.

The game can write many objects into one draw, so each vertex carries a tag in the unused byte of its normal. Sodium 0.9.4 writes model cuboids directly, so its vertex writer gets the same tag as the vanilla buffer builder. A table of 255 tags per frame maps it to `entityId`, `blockEntityId` and `currentRenderedItemId`. Item render states retain the top-level item type until submission. The render thread resolves it against the active pack and restores the enclosing object tag after submitting all layers. Objects beyond that limit get no id. No call to Rust is made per object.

The hand is collected before the world is drawn. Packs find it by its depth, so its projection squeezes depth toward the camera as OptiFine does. `depthtex2` holds the depth without the hand. A held map uses textured text quads in this pass. World labels stay with the game. If the recorder cannot handle a layer of the hand, the game draws the whole hand.

Breaking overlays, beacon beams and lightning use `gbuffers_damagedblock`, `gbuffers_beaconbeam` and `gbuffers_lightning`. Lightning has vertex colors and no texture, so a program that samples its texture gets white.

With improved transparency, the game submits the same translucent geometry for depth bounds, transmittance and accumulation. The recorder takes the accumulation draws once and uses their ordinary blend and depth state in pack buffers after water. The game skips those draws in all three stages. Unsupported draws still use the game's order-independent transparency. Pack draws use the pack's blending and do not participate in the game's transparency bins.

Pipelines for every state the game declares are built while the chain loads. Others are built when first seen. If a translucent program cannot run, the opaque one for the same objects is used. Complementary writes five images from its translucent entity program, and the game allows four.

### Shadows of objects and colored light

With wall culling enabled, Sunlight can move up to 256 hidden farm animals and 256 hidden block entities per frame from the camera list to the shadow pass. Overflow stays in the camera list. The block dispatcher provides the original extracted state, and the subsequent offscreen scan excludes those positions. The camera filter runs only during visible block extraction so it cannot remove objects from the offscreen scan. Split comparison, pause and pending reloads bypass this path. External shaders can change geometry, so ZIP packs keep the original draws.

Entities and block entities in view reuse the recorded draws. Up to 256 entities outside the view are extracted and batched separately each frame, along with the player in first person. Up to 256 additional block entities come from already loaded chunks, including sections that have no compiled mesh. The search starts in the camera chunk and expands one ring at a time so nearby chunks get priority. Extraction skips positions already in the camera list, removed objects and positions outside the shadow range plus a 16-block margin. The dispatcher applies its own distance and renderer checks. The game's round shadow is hidden when the pack draws real ones.

The shadow map is drawn in two steps. After terrain and objects, its depth is copied to `shadowtex1`. Water and glass follow, so `shadowtex0` includes them and `shadowcolor` holds their tint. Glass on an entity counts as solid. Packs without translucent shadows skip the second step and the copy.

A shadow program can insert a geometry stage between its vertex and fragment stages. It takes triangles and emits triangle strips with at most 12 vertices per invocation. Rust links each input array to the vertex output of the same name and type. Depth conversion happens at each emission, so the shader sees the original clip coordinates. The SPIR-V gate checks the execution model, input and output primitives, vertex bound and invocation count.

RenderPearl exposes vertex and fragment stages. During synchronous pipeline compilation the render thread supplies the geometry module to Vulkan and uses its outputs for fragment input validation. The same device owns all three modules and retires them with the pipeline. A device without the optional geometry shader feature keeps rendering the game when a pack requires it.

Known gaps are line programs, geometry stages outside shadows, custom buffer sizes and more than five color attachments. Objects have no neighbor data, so `mc_midTexCoord` and `at_tangent` are only approximate for them.

## Renderer contracts for subsequent work

- Import game images with explicit format, subresource range, owner, layout, access and completion token. Model read/write edges, insert barriers and retire allocations after the last dependent submission. Pool transient targets by descriptor and generation. Budget memory using actual usage and budget queries.
- Cache pipelines by device and driver identity, shader digest, specialization, vertex layout, attachment formats and render state. Invalidate affected entries on reload. Avoid pipeline creation on the drawing thread.
- Prepare immutable chunk snapshots asynchronously. Drop stale jobs by world and section revision. Cull bounds against the frustum, then use conservative depth-based occlusion with visibility recovery. Batch compatible materials and preserve transparency ordering.
- Keep world color separate from the HUD. Record shadow, opaque geometry, deferred, translucent geometry, composite and final work around the actual game boundaries. Track ping-pong attachments and preserve depth conventions.
- The tested Rust temporal validator checks extents, generation, aliasing and finite jitter. It expects render-resolution color, depth and current-to-previous motion in pixels, plus display-resolution output and optional history. Resize, camera cuts or invalid history require reset. The [motion image](#motion-image) feeds TAA and [DLSS](#nvidia-dlss), which check their own inputs. Future providers must translate units, exposure, depth direction and jitter to each SDK contract. [NVIDIA's integration notes](https://developer.nvidia.com/rtx/streamline/get-started) also identify HUD-free inputs and lifetime requirements for generated frames.
- Gate hardware tracing on enabled Vulkan acceleration structure, buffer device address and ray pipeline or ray query features. Confirm extension dependencies, scratch alignment and queue synchronization before building BLAS/TLAS. Use capability checks across vendors. The only vendor libraries in the mod are [NVIDIA DLSS](#nvidia-dlss) and [AMD FSR 3.1](#amd-fsr-31) in the Windows JAR.

## Compute programs

RenderPearl has no compute API, so `Kernel` creates pipelines and descriptor sets on the game's device and records dispatches into the game's current command buffer, on the render thread and outside render passes. There is no second device, queue or submission. Descriptor pools and pipelines go to the encoder's destroy queue and live until the submission retires. A full memory barrier surrounds each dispatch.

- Programs named `setup`, `shadowcomp`, `prepare`, `deferred` and `composite` with an optional number and an `_a` to `_z` suffix run before the fragment program with the same number. `setup` runs once after buffers are cleared, which happens on load, resize and camera resets. `shadowcomp` follows the shadow map.
- Declare a literal local size and either `const ivec3 workGroups` or `const vec2 workGroupsRender`, a scale up to 1. One dispatch covers at most 67,108,864 invocations.
- `colorimg0` to `colorimg31` address the image that `colortex` samples, and writes happen in place without a flip. Up to eight images can be RGBA8, RGBA16F, RGBA32F, R32F, R32UI, RGBA16I or R32I. The format must match the buffer's own. Fullscreen graphics programs can bind RGBA8, RGBA16F and R32UI color images for storage. A pass with only image writes keeps color writes masked and does not flip buffers by default. Integer buffers require storage bindings and cannot replace `colorimg0`.
- `bufferObject.<0-7> = <bytes>` in shaders.properties declares a storage buffer up to 16 MiB. A program can bind four with `layout(std430, binding=N)`. They keep their contents between frames and are zeroed together with the color buffers. Graphics and compute programs share the same allocation for each slot.
- Indirect dispatch is not supported. Block textures and the lightmap read black.

The planner assigns every binding and refuses any other resource declaration. After compilation, the SPIR-V gate checks the entry point, the workgroup and the bindings. It also computes the size of each storage block and refuses one larger than its buffer, and limits shared memory to 65,536 bytes. The client then compares it with the limit of the device. Indices are only known on the GPU, so pipelines with storage buffers request robust buffer access through `VK_EXT_pipeline_robustness`. Without that extension, programs with storage buffers are refused. The rest of the game keeps its own pipeline settings.

Storage usage flags are added only to the images and buffers that pack programs access through storage bindings.

## Custom images

RenderPearl has no 3D or storage images. Mixins in the game's Vulkan backend create them through its own allocator, views, samplers and descriptor sets, but only for pipelines and textures of this mod. They stay in the general layout and are destroyed after the last submission that used them.

- `image.<name> = <sampler> <channels> <format> <type> <clear> false <width> <height> [depth]` in shaders.properties declares an image. All 8, 16 and 32 bit formats with one, two or four channels work, in float, normalized and integer form. Sizes relative to the screen are refused.
- A 3D image has at most 512 texels per side within the device limit and a 2D image 4096. A pack can declare 16 images, and those its programs use can take 512 MiB together. One program can write eight.
- Terrain, shadow, object and fullscreen programs can write images as well as compute programs. The type in the shader must match the declared format. A barrier follows every pass that writes one. Images with `clear` set are zeroed each frame, others only when history is reset.
- `texture.<stage>.<sampler>` accepts up to 16 raw `TEXTURE_2D` or `TEXTURE_3D` entries with R8, RGBA8, RGB16F or RGBA16F data, at most 4096 texels per side in 2D, 256 in 3D and 2,097,152 in total each. A 2D and a 3D texture may share a sampler name. X runs first, then Y, then Z. The loader checks the exact byte count before upload. A `.mcmeta` file beside the data sets `clamp` and `blur`. The default repeats and filters.
- An entry that cannot work is refused only when a program uses it.

Writing images outside compute programs needs the `vertexPipelineStoresAndAtomics`, `fragmentStoresAndAtomics`, `shaderStorageImageExtendedFormats` and `shaderStorageImageWriteWithoutFormat` device features. Blending the targets of one program differently needs `independentBlend`. The mod asks for them when the device is created. Packs that need a missing one are refused with a reason.

`size.buffer.<colortex> = <width> <height>` sets the size of a color buffer. Whole numbers are texels, and decimals are parts of the screen. All targets of a program must have the same size.

Two stages can exchange 16 vectors on every Vulkan device. Structures and, when needed, flat values are packed into shared vectors to fit.

## Performance shadows

With Performance and vanilla terrain, sections centered more than 48 blocks away are drawn into the opaque shadow map first. The chain keeps a device-local copy of its colors and depth for up to three further frames. It refreshes on a camera block change, shadow matrix changes above 0.0002, or a history reset. Near sections, entities and translucent casters still redraw. Distant edits or wind can lag by three frames. Sodium keeps its normal shadow path.

## Motion image

`Motion.kt` draws one RGBA16F image at render resolution once the world is finished, before the hand. Red and green hold the way from the current pixel to the previous one, in render pixels and without jitter. The game stores rows from the bottom up, so positive green points up on screen. Blue is one where the motion is known. Alpha holds the depth. Only TAA, DLSS and the debug view turn the image on, otherwise it costs nothing.

- Terrain does not move, so its motion follows from depth and two cameras. `Reprojection` subtracts world positions and combines the matrices in doubles, then hands the shader one matrix. View bobbing and nausea are part of it. A still camera gives exactly zero. The sky only follows rotation.
- The game draws terrain and objects in one pass. While the image is on, the objects move to a second pass and the depth between the two is kept. A pixel is terrain when that depth is still in front at the end. A pack that draws terrain itself gets a copy before and after its own terrain program instead.
- The game builds the vertices of mobs, block entities and items on the CPU every frame. `ObjectMotion` copies their positions right before the upload and matches them with the last frame by entity id or block position, model and order. A second draw covers the same surfaces with current and last positions, so walking, turning heads and arms are included. It keeps only the surface that is in front in the depth image. At most 1,048,576 vertices are kept per frame.
- Falling blocks and pistons go the same way. Particles are noted while the game reads them, because their vertices no longer say which particle they belong to. The particle itself is the key.
- Water and glass do not move, so a copy of the depth before them marks their surface as known. The motion is that of the surface, not of what is behind it, and matches the depth image. In a test over a busy floor it was up to 7% worse than the floor's motion. With improved transparency the game writes no depth for them, so those pixels follow the background.
- Objects that just appeared or changed their vertex count, leashes, flames and text get the camera's motion with blue at zero. Waves, clouds and rain get the camera's motion too.
- After a resize, reload, dimension change, pause or a jump over 32 blocks, the first image is all zero and `motionValid` is false.

## XeGTAO

The GLSL passes adapt Intel's [XeGTAO.hlsli](https://github.com/GameTechDev/XeGTAO/blob/a5b1686c7ea37788eeb3576b5be47f7c03db532c/Source/Rendering/Shaders/XeGTAO.hlsli) under the [MIT license](../src/main/resources/dev/livermorium/xegtao/LICENSE.txt). The preparation worker compiles both shaders once. The render thread uses the existing Vulkan device and the opaque world's reversed-Z depth. Projection scales and depth terms reconstruct view positions and normals.

The horizon pass samples three slices with three steps on each side and a one-block base radius. It uses full-resolution depth directly, static interleaved noise and no temporal history or depth pyramid. It stores visibility and four packed edge weights in one RG8 image. A 3×3 edge-aware filter multiplies RGB in place with fixed-function blending before the game draws translucent surfaces. Alpha and depth stay intact. The effect chain owns the intermediate image and replaces it on resize.

Only Identity and Sunlight can enable this path. External packs and RTX can provide their own occlusion. Geometry outside the screen or hidden behind the front surface is missing from the depth input.

## SMAA 1x

The effect preparation worker compiles the High preset once. The render thread runs luma edge detection into RG8, computes RGBA8 weights and blends the finished world into a separate full-size image. The shader writes zero for rejected edges so stale values cannot survive between frames. RCAS reads that image directly when enabled. Otherwise the blend timing includes a copy back to the game target. Resize releases the three screen-sized images. The two fixed lookup textures live with the effect chain.

The shader and tables come from [iryoku/smaa at 71c806a](https://github.com/iryoku/smaa/tree/71c806a838bdd7d517df19192a20f0c61b3ca29d). The [license](../src/main/resources/dev/livermorium/smaa/LICENSE.txt) ships alongside them. Only trailing whitespace and line endings change in `SMAA.hlsl`. The binary files contain the hexadecimal bytes in order from `Textures/AreaTex.h` (160×560 RG8) and `Textures/SearchTex.h` (64×16 R8).

## Temporal antialiasing

Written for this project, in `Taa.kt` and `taa/resolve.frag`.

- The hook on the level's projection moves the camera by part of a pixel, following a Halton sequence of 16 steps. Pack programs get the same offset through their projection uniforms. Motion vectors, the shadow map, the game's own hand and the HUD do not.
- After the effect has finished the world and before FSR 1, SMAA or RCAS, one pass reads the last result along the motion of the nearest surface in 3×3 pixels. It limits that color to what the 3×3 pixels show now, then mixes in 6% or more of the new frame. Unknown motion, fast motion and colors that had to change a lot take more of it.
- Two RGBA16F images hold the result. The chain owns them and drops their content after a resize, reload, dimension change, pause, camera jump or any frame that skipped the pass.
- A pack draws the hand closer than any block can be. Those pixels do not move with the world.

## World color before the HUD

On the render thread, `WorldFrame.request` asks for the next frame's world color, finished image and optional HUD. After the hand, outlines and game post effects, the renderer copies the display-sized color on the game's device. The game draws the GUI into its usual target. The callback can record GPU commands using the borrowed textures before the frame ends. It must not retain their handles. A menu-only frame drops the request.

For a requested frame, replay the prepared GUI draws over transparent black and opaque white. Ordinary alpha blending alone cannot represent a crosshair that inverts the background. For each normalized RGB channel use `mix(transparent, white, world)` in attachment color space. This interpolates the two measured outputs, including a negative slope for inversion. It assumes each output channel depends linearly on the corresponding background channel plus a constant. Menu blur samples neighbouring pixels, so the callback receives no HUD in that case. Use the game's finished image when the HUD is unavailable.

Consecutive requests reuse the three color targets while the device, size and format match. The first idle frame or renderer shutdown releases them. No prior pixels serve as history. The presentation path is unchanged.

## NVIDIA DLSS

`Dlss.kt`, `native/src/dlss` and `native/build.rs`. `LIVERMORIUM_DLSS_SDK` names a local copy of the SDK at build time. Without it the native library has only a stub that says so, and nothing from NVIDIA is linked. CI fetches the SDK for Windows with `scripts/dlss-sdk.ps1`, which pins the revision and the hashes. Linux builds have no DLSS. There is no C++ wrapper. Rust declares the few structures and functions of the SDK it needs, and a test checks their sizes.

- NGX must have its say before the game creates its Vulkan instance and device. Two mixins ask it for the extensions and add them if the driver has them all, along with buffer device addresses. If anything is missing, the game starts as before and the menu shows the reason. Everything runs on the game's own device, queue and command buffer.
- NGX starts when an effect with DLSS first loads, which takes about a second on the render thread. It stays until the device closes, and a hook shuts it down just before that.
- DLSS reads the finished world, its depth, the motion image in two channels and the camera offset in pixels. The hand of a pack gets zero motion. It writes an RGBA16F image, which is then drawn to the game's target or handed to RCAS. The HUD and the game's own hand come later at full resolution.
- NGX expects its inputs to be readable by shaders, while the game keeps images in the general layout. Rust moves them there and back around the call, with full barriers.
- The camera offset repeats after 32 frames instead of 16. Terrain uses a mipmap bias of log2 of the render scale. NVIDIA suggests one more level, which measured slightly worse here.
- A resize or a new mode creates a new feature. The old one is released after the last submission that used it. History is dropped in the same cases as for TAA.
- An error from NGX turns DLSS off for the session and loads the effect again without it.
- For ZIP packs, the client adds `@dlss=true` to the plan request only when DLAA or DLSS is active. Rust overrides boolean `TAA` and `FXAA` options in the merged settings before evaluating properties and compiling shaders. Numeric options and other names keep their pack values. The next plan without DLSS uses the original profile and user settings. The pack's final pass runs at world resolution before NGX.

- The JAR holds `nvngx_dlss.dll` with NVIDIA's license and notices in `META-INF/nvidia-dlss`. On an NVIDIA card the client unpacks it once to a folder named after its hash and removes those of older versions. Other cards never unpack it. A library the player put in the `livermorium` folder wins.
- The mod never asks NGX to update itself over the network.

NGX keeps its data and logs in `.tmp/livermorium/dlss` inside the game directory. The unpacked library is there too.

## AMD FSR 3.1

`LIVERMORIUM_FSR_SDK` names a local copy of AMD's SDK at build time, which `scripts/fsr-sdk.ps1` fetches and checks. The Windows JAR then holds AMD's two Vulkan libraries, with AMD's license in `META-INF/amd-fsr`. That file puts both under the MIT terms at its end. The client unpacks them once to a folder named after their hash, the first time a player selects FSR. `Bundled.kt` does this for DLSS too. Libraries that the player puts in the `livermorium` folder, or in the folder that `-Dlivermorium.fsr` names, win.

Graphics offers it as **AMD FSR**, without a version, as [AMD asks](https://gpuopen.com/amd-fsr-naming-guidelines/). Its tooltip says that only an NVIDIA card was tested.

AMD publishes finished, signed libraries, so Rust loads them while the game runs. No C++ wrapper is needed. Rust loads the upscaler by its full path first. AMD's loader then reuses it instead of looking next to the Java executable. Both stay loaded until the process ends.

FSR runs on the game's own device. The library asks the card, not the device, which features exist. `Fsr3.required` therefore enables what its programs use before the game creates the device: 16-bit floats and integers, storage images with extended formats and without a declared format, and `VK_KHR_compute_shader_derivatives`. A card without them gets an error instead of FSR.

`Upscaler.kt` holds what DLSS and FSR share: the motion image, the output image, the history reset and the release after the last GPU use. In Rust, `frame.rs` checks the images and moves their layouts for both. Each library only adds its own sizes and calls.

- **Input:** FSR gets the finished world, its depth, motion in render pixels from this frame to the last one, the camera offset, the near and far planes and the field of view. It measures exposure itself.
- **Modes:** the saved `@fsr` value `fsr3_native`, `fsr3_quality`, `fsr3_balanced` or `fsr3_performance` selects a scale of 1, 1.5, 1.7 or 2. The camera repeats its offsets after 8, 18, 23 or 32 frames, as AMD advises. Textures use the detail level of the output size. AMD's extra level was further from the full-size image.
- **Lifetime:** the runtime belongs to one device and the render thread. A new size gets a new upscaler, and the old one is destroyed after the last frame that used it. The runtime closes after the last GPU work and before the device.
- **Failure:** the effect loads again without FSR, as with DLSS. The library's own warnings go to the log once.
- **Missing:** FSR gets no mask for particles and translucent surfaces, so it has to recognize them by their color.

## Dynamic resolution

The selected FSR or DLSS preset is the starting point. Each active chain with a target FPS owns one RenderPearl timer on the render thread. It samples GPU work from the start of world rendering through the upscale and sharpening passes, independently of the timing overlay. The hand drawn later by the game, HUD, presentation, frame limiter and CPU work outside this interval are excluded.

Poll completed timestamps at least 50 ms apart without waiting. One JNI call sends 24 samples to Rust. If the 75th percentile exceeds 95% of the frame budget, move one step toward Performance. Below 60%, move one step toward Quality. Otherwise hold the current preset. The gap allows for the increase in pixels when raising quality. Skip the first half second after a change, resize or interruption. Menus and split view discard incomplete windows.

The game's display target stays at native size. A step changes the internal target, terrain mip bias and, for DLSS, the NGX mode and recommended input size. The usual resize path clears temporal history and retires old images. Samplers are cached per bias. A step never rewrites preferences or recompiles the pack.

## FSR 1

`Fsr.kt` compiles AMD's MIT-licensed `ffx_a.h` and `ffx_fsr1.h` once per game start. Only trailing spaces differ from AMD's files, so keep local changes in `Fsr.kt`. The level renders into a smaller color and depth target owned by WorldEffects. Its sides are rounded down to even numbers, because at odd widths the game's sky disc can show a seam in the middle column. A hook hands that target to the game only for the duration of the level draw, so the 3D HUD and menus use the original one. The chain then runs EASU into its own full-size image and RCAS into the game's target. Both passes work on the finished display-referred image. The sharpening input is kept slightly above zero, because the pass divides by the brightest neighbor. While the world is small, terrain uses a sampler with a mipmap bias of half of log2(1 / ratio). AMD recommends the full value, but that makes pixel art noisy. Resize replaces the small target and the intermediate image. If upscaling fails, the effect turns off and the small image is stretched for that frame.

At native resolution, RCAS reads a copy of the finished world so it never samples its own attachment. Its GPU time includes that copy. With FSR 1, RCAS reads the EASU result directly. Zero strength skips RCAS and the intermediate image in both paths. Each effect remembers separate native and upscaled settings. The slider sends attenuation in stops through the first float of the existing push constants.

## Voxel shadows in Sunlight

Sunlight's sources are in `shaderpacks/sunlight/shaders/` and are compiled into the native library. The Voxel RT switch defines `VOXEL_RT` and adds one 96³ `r32ui` image, cleared every frame. The shadow vertex program marks the cell of each solid terrain vertex. A vertex away from the corners of its block sets a second bit, so slabs, stairs and fences are not mistaken for full cubes. The deferred program walks the grid toward the light for up to 32 blocks and darkens a pixel when it meets a full cube. Leaves, partial blocks, entities and everything outside the grid rely on the shadow map, which always stays active. Only compiled sections that the shadow pass draws enter the grid.

The switch needs image writes from vertex shaders and atomic operations on `R32_UINT` images. Without them the button is disabled and Sunlight uses the shadow map alone.

## Livermorium shader pack

The pack lives in `shaderpacks/livermorium/shaders/` and is compiled into the native library. It goes through the same planning, translation and checks as a ZIP. `passes.rs` adds the dimension folders and fills in the lists of sources. Every option is in `lib/settings.glsl`, and the defaults equal the High profile, which a test enforces.

Order within a frame:

1. `shadow` draws the shadow map, squeezed so that texels are smaller near the camera. With colored light it also writes each lamp's color into a 128×64×128 grid.
2. `shadowcomp` spreads that light by one block per frame between two 3D images. The grid sets only the hue. Brightness still comes from the game's light level, so light never leaks through walls.
3. The terrain and entity programs write color, normals, light levels and a material.
4. `prepare` draws the sky into a small image and `prepare1` the clouds at half size. `deferred` finds shaded corners at half size.
5. `deferred1` lights the opaque surfaces and adds the stars and aurora.
6. `composite` collects light shafts at half size. `composite1` shades water and adds reflections, puddles, haze and the rainbow.
7. `composite2` measures the exposure and `final` adds bloom, edge smoothing and the film curve.

For all packs, `at_midBlock.w` holds the light a block gives off, from 0 to 15. The block table keeps it next to the id, so terrain needs no extra lookup.

## Ray traced effect

RTX is a pack in `shaderpacks/rtx/shaders/`, compiled into the native library, plus compute programs in `src/main/resources/dev/livermorium/rt/`. They are written for this project. The sky, clouds and exposure come from the [Livermorium pack](#livermorium-shader-pack). The compute programs use ray queries on the game's own device. They are fixed client code, and packs cannot supply such programs.

`native/src/scene/` owns the ray scene. It builds one bottom level structure per compiled terrain section from the section's own vertex buffer, and one top level structure per frame. `decode.comp` turns the vertices into faces with four corners, tint, light and material. Edits rebuild only their section, and old structures are freed once the GPU has finished with them. All of this is recorded into the game's command buffer on the render thread, with one JNI call per stage.

Mobs, players, items and block entities share one more structure. `RayScene.kt` lists the draws the game prepared, plus the casters outside the view that a shadow map would need. `object.comp` reads their vertices from the game's own buffer, which gets one extra usage flag for that, and writes faces in the form of terrain. Positions are already relative to the camera, so the structure is rebuilt every frame and never moved. Each frame slot keeps its own copy until the GPU has finished with it. The limits are 65,536 faces, 1,024 draws and 64 textures besides the block atlas. What does not fit stays out of the scene.

The faces of the player behind the camera carry a mark, taken from the object tags. Rays from the hand and through the air skip them, because both start inside that body.

`RayLights.kt` looks for lamps in the loaded sections around the camera, up to 512 of them. Rust sorts them into a grid of 16³ cells of 8 blocks with up to 15 lamps each, so a surface picks only from the lamps near it.

Order within a frame:

1. The terrain and entity programs write color, normals, light levels and a material number per pixel.
2. `prepare` draws the sky into a small image and `prepare1` the clouds at half size.
3. `lv/rays` runs `light.comp` (sun visibility, one bounce and one lamp per pixel, blended with the previous frames), four passes of `blur.comp` and `join.comp`.
4. `deferred` lights the opaque surfaces. RTX has no shadow map.
5. Water and glass write their own normals. `lv/reflections` then runs `reflect.comp`.
6. `composite` adds water, reflections and haze, `composite1` measures the exposure and `final` adds bloom and the film curve.

History is dropped after a resize, a reload, a dimension change or a jump of the camera.

## GPU overlay

`gpu.rs` loads NVML, which the NVIDIA driver installs, from the system folder on Windows or as `libnvidia-ml.so.1` on Linux. Nothing is bundled. A daemon thread asks it twice a second while the overlay is open, because the driver can take milliseconds to answer. The card is matched by its device name, so with two identical cards the numbers belong to the first one.
