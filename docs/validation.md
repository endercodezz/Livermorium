# Validation

These results describe the 0.2.0 development build. No version has been released.

System: Windows 11 x86-64, GeForce RTX 5060 Ti, driver 610.88, Vulkan backend. Java 25.0.1, Rust 1.98.0, Gradle 9.8.0, Loom 1.19.7, Fabric Loader 0.20.1, Fabric Language Kotlin 1.14.4+kotlin.2.5.0. Run the tests with the commands in the [README](../README.md#build).

| Check | Result |
| --- | --- |
| Cargo format, Clippy with warnings denied, 39 Rust tests | Passed |
| Gradle clean build and two JVM tests, 26.4 and 26.4.1 | Passed. The tests load the packaged library with JNI checking and compile every built-in effect, Amber, a small terrain pack and the local packs |
| Pack import, JVM | Verified byte-for-byte installation, duplicate protection, invalid ZIP rejection and cleanup in a temporary directory |
| Menu, 26.4.1 GPU client | Verified both key mappings, English and Russian resources, and settings and compatibility screen initialization at 320 × 240 with title and pause parents. Physical key presses, OS file drops and opening the file manager were not tested manually. |
| GPU readback, 26.4.1 | Passed. 15 readbacks of five effects match calculated colors within one step of 255, before and after resize and reload |
| `image` world test, 26.4 and 26.4.1 | Passed. See below |
| `life` world test, 26.4.1 | Passed. Three resizes, three reloads, Nether and back, exit with an effect running. Minimize and fullscreen passed in one run with a visible window |
| `terrain` world test, 26.4.1 | Passed. BSL and Complementary Reimagined survive two resizes, a reload, Nether and back, both transparency modes and exit |
| `packs` world test, 26.4 and 26.4.1 | BSL and both Complementary packs stay active for the test. Photon was refused with a reason then. See [custom images](#custom-images-and-photon) |

## Vulkan ray query

Windows 11, GeForce RTX 5060 Ti, driver 610.88, Vulkan 1.4.341, hidden 854×480 client. The smoke tests used Khronos validation layer 1.4.370 from a local SDK directory. To reproduce in the README build environment, point `VK_LAYER_PATH` at the directory containing its manifest and DLL. Set `VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation`, `VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT` and `VK_LOADER_DEBUG=layer`. Confirm that the loader inserted the device layer.

| Gradle runClient arguments | Observed |
| --- | --- |
| `-PgpuTest` on 26.4.1 and with `-PminecraftVersion=26.4` | Ray Query enabled. The GPU returned `[1, 0, 0, 1]` on each version. All 15 raster readbacks passed per run. |
| `-PgpuTest -PdisableRayQuery` on 26.4.1 | Physical support true, device feature disabled. Only the module probe ran. All 15 raster readbacks passed. |
| `-PgpuTest -PworldTest=life` on 26.4.1 | All four rays matched after each resize (640×480, 1100×620, 854×480) and each of three resource reloads. Dimension changes and shutdown passed. |

No Vulkan validation errors or synchronization hazards appeared in these runs. The loader reported a missing third-party overlay manifest. The opt-out run uses the same capable GPU. Hardware without ray query support and manual menu interaction remain untested. These probes trace only built-in test geometry.

### Blocks, overlaps and moved instances

`RayProbeTest` ran the extended probe on a headless device on Windows 11, GeForce RTX 5060 Ti, driver 610.88, JDK 25.0.1. All 58 rays in six scenes returned the expected instance, face and distance, including block sides, near misses, overlapping blocks, moved and removed blocks and an empty scene. See [what each scene checks](architecture.md#vulkan-ray-diagnostic). The probe used 5,632 bytes for two BLAS, 2,304 bytes for the TLAS and 5,632 bytes of scratch space.

Skipping the TLAS rebuild made the test fail on the moved block. Khronos validation layer 1.4.370 reported no errors with `VK_LAYER_VALIDATE_SYNC=1` and `VK_LAYER_SYNCVAL_SHADER_ACCESSES_HEURISTIC=1`. With the write access removed from the barrier after the builds, the same settings reported a read-after-write hazard in every submission. The `VK_LAYER_ENABLES` setting above missed that hazard, so use the two new variables to check shader access.

Run it with `gradlew test --tests "*RayProbeTest" -i` and look for `RAY PROBE`. The updated diagnostics screen and the probe inside the game compile but have not been run in a client yet. AMD and Intel GPUs were not tested.

### Ray traced picture

The seventh scene draws three overlapping blocks into a 48×36 image. On the same system and driver, all 1,728 pixels matched the fixed mask, and the whole probe passed 1,786 of 1,786 rays. The validation layer reported no errors with the two new variables above.

Three deliberate faults were caught. A wrong row width and a picture that was never drawn failed the comparison. Removing the barrier before the image copy gave a read-after-write hazard. This run was headless as well, so the probe inside the game remains untested.

### Rapid section edits

`RaySectionTest` runs the real terrain scene, including its decoding program, on a headless device. It keeps four frames in flight and edits a 16×16 grid of sections for 600 frames. Sections are added, rebuilt, removed and swapped at random, one of them is rebuilt in every frame, and every 60 frames all of them are rebuilt at once. Each build has its own tag and shape, and one ray per quarter of a section checks the tag and the distance. Old terrain data is overwritten as soon as its last frame has finished.

On the system and driver above, 611 frames with 6,782 built sections and 625,664 rays passed. No ray found an older version. No frame built more than 120,000 faces, and the nearest sections came first. Memory of removed sections stayed in use until their last frame had finished, and the empty scene ended at zero bytes. Three other random seeds passed as well, and the validation layer reported no errors.

Five deliberate faults were caught: keeping old sections, reusing the ID of an edited section, freeing a section at once, retiring a frame before its fence and ignoring the face budget.

A rebuilt section leaves the scene at once, so when more changes than one frame may build, rays see a gap until its turn comes. The test accepts that gap. It uses synthetic terrain of up to 1,000 faces per section and does not fill the memory budget. Edits inside the game, AMD and Intel GPUs were not tested.

Run it with `gradlew test --tests "*RaySectionTest" -i` and look for `RAY SECTIONS`.

### Section edits under memory pressure

Run `gradlew test -PrayPressure --tests "*RaySectionTest.editsUnderMemoryPressure" -i` on a Vulkan ray query device. Look for `RAY PRESSURE` to confirm the test ran. It needs room for the 1,536 MiB terrain pool, about 651 MiB of mapped input and the scene's other buffers. It exhausts the scene budget without trying to exhaust device memory.

Each of 256 sections has 82,000 opaque faces. Only one fits the per-frame build budget. The test measures one mesh on the driver and calculates how many fit in 24 blocks of 64 MiB. After filling the pool it checks four frames with no new builds. In each of 12 rounds it replaces one resident section per frame for four frames. The old geometry disappears immediately, but its range stays occupied until the corresponding fence signals and the frame retires. Each retired frame makes room for one new mesh.

On Windows 11 26H2, GeForce RTX 5060 Ti, driver 610.88, JDK 25, one mesh used 16,709,376 bytes. The pool held 96 sections with 1,604,100,096 bytes in use. All 304,128 rays across 297 frames passed the version, hit and distance checks. After reducing demand to 96 sections, all 96 appeared. After clearing the scene and retiring the frames, mesh usage returned to zero. The pool itself stays allocated until scene destruction. This was a headless test with synthetic terrain.

### Ray diagnostics screen

These numbers come from the earlier probe with one triangle and two TLAS.

One 26.4.1 run with `-PgpuTest` and the validation settings above logged 2,304 bytes for one BLAS, 4,096 bytes for both TLAS and 5,888 bytes of scratch space (12,288 bytes combined). The measured build intervals were 48,256 ns and 47,232 ns respectively. These single measurements include synchronization and are specific to the tiny probe. They do not predict chunk costs.

The smoke client captures the screen under `.tmp/shots/ray-query.png` or `.tmp/shots/ray-fallback.png`. Check that the enabled view shows both allocations and build times. The opt-out view must show the disabled state with no stale numbers. Rust tests cover fractional timestamp periods, counter wrap and missing timing support.

## Held items and ZIP reload

The `items` world test passed on Windows 11, GeForce RTX 5070 Ti, NVIDIA 617.42, Vulkan, 854×480, Minecraft 26.4.1, JDK 25.0.5.1 and Rust 1.100.1 (Windows GNU). The generated pack reported 17 for a torch in the main hand and 42 for a stick in the off hand (red). Editing the ZIP gave -1 for an unmapped torch and an empty off hand (green). An invalid ZIP disabled the effect. Saving a valid ZIP without `item.properties` at the same path restored it with both IDs zero (blue). No manual reload was used.

## Checks after merging camera and ray query support

On Windows 11 with the RTX 5070 Ti, NVIDIA 617.42, JDK 25.0.5.1 and Windows GNU Rust, formatting, Clippy with warnings denied, 31 Rust tests and both Gradle clean builds (26.4 and 26.4.1) passed. On Minecraft 26.4.1 Vulkan the ray query probe was enabled and all 15 readbacks passed. Repeating the fade test produced 362, 4,726 and 11,716 pixels. The `terrain` test passed with BSL and Complementary Reimagined, including both resizes, resource reload, Nether and back, both transparency modes, held torches and shutdown with an active pack.

## Checks after merging the ray diagnostics screen

On Windows 11 with the GeForce RTX 5060 Ti, NVIDIA 610.88, JDK 25.0.1 and Minecraft 26.4.1 Vulkan, formatting, Clippy with warnings denied, 34 Rust tests and both Gradle clean builds (26.4 and 26.4.1) passed. All 15 readbacks passed with the ray query request enabled and disabled. The `image`, `life`, `items`, `uniforms`, `packs`, `terrain` and `fade` world tests passed. The fade test counted 352, 4,455 and 11,716 pixels. A temporary pack using all 16 varyings loaded and drew its terrain without the fade.

Another game started using the GPU during the `profile` run, so its frame times were discarded. See the [repeat run](#repeat-on-the-rtx-5060-ti). AMD and Intel GPUs were not tested.

## Solas, Bliss and Rethinking Voxels

On Windows 11, RTX 5070 Ti, NVIDIA 617.42, JDK 25.0.5.1 and Minecraft 26.4.1 Vulkan, the `packs` test used the default pack options, 854×480, render distance 8, seed 42, clear weather and time 1500 in the Overworld. The JVM test also prepared each pack for the Nether and End. Those two dimensions only had compilation checks.

Use the original Modrinth archives below in `.tmp/packs/`. Run the README clean build and `-PworldTest=packs`, then compare the `PACK` lines in the JVM test report with the `WORLD` lines in the client log. A passed scan includes safe rejection of unsupported packs.

| Pack and version ID | Result |
| --- | --- |
| Solas 3.10 (`wRYuBRyE`) | The Overworld screenshot shows terrain, tree shadows, water reflections and stained glass. The pack ran shadow, terrain, water and nine fullscreen passes. It skipped 16 geometry programs, unknown samplers read black, and `heavyFog` and `lightningBoltPosition` read zero. In the Nether and End the compiler reported 14 skipped geometry programs and missing `lightningBoltPosition`. |
| Bliss 2.1.2 (`kC2Y8q1P`) | The parser now handles a continued block list before `#endif` and an integer `hideGUI`. In all three dimensions the compiler rejected a parameter precision conflict on `tanh` in `deferred.vert`. |
| Rethinking Voxels r0.1-beta9 (`cpD4esk9`) | Planning stopped at the unsupported `deferred1` compute program in all three dimensions. Later requirements remain untested. |

Both rejected packs left the vanilla frame available. The next pack loaded in the same client. No third-party archives are included.

## Chunk fade

The `fade` test passed on Windows 11, GeForce RTX 5070 Ti, NVIDIA 617.42, Minecraft 26.4.1 Vulkan, 854×480. It creates a wall before loading the surrounding chunks, then teleports the spectator to a viewpoint 42 blocks away. With a one-second fade, the test pack drew 377 wall pixels in the first nonempty sample, 4,519 after another 300 ms and 11,716 after settling. The shader uses the per-section visibility and the game's 16–32 block distance transition. Dithering preserves depth and material data for covered pixels. Shadow casters remain solid.

## Pack sky

Windows 11, GeForce RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan, 854x480.

The `sky` test uses a temporary pack that paints each part of the sky in one color, with the game's clouds enabled. Looking level from 100 blocks above the platform, the test found no gaps in the upper 70% of the frame, checking the middle half of each row, with classic and improved transparency. With `sunPathRotation` at -40, the sun and moon were drawn where `sunPosition` and `moonPosition` point. Blocks stayed in front of the sky, and the End used the textured program.

BSL and Complementary Reimagined look close to Iris at the horizon, judged by eye. The bright band in BSL was the game's clouds, which BSL discards. The `terrain` test repeated resize, reload, the Nether and shutdown with both packs. The `image`, `life`, `items`, `uniforms`, `packs`, `fade` and readback tests also passed.

The `sky` and `packs` tests ran under Khronos validation with synchronization checks and logged no errors. Improved transparency was left out, because the game's own render pass fails validation there. This run found that the smallest level of a non-square image had a height of zero. Levels now stop at the shorter side.

At 1920x1080 in the `profile` scene, rounds 1 to 4 averaged 2.83 ms per frame with BSL and 2.90 ms with Complementary Reimagined. The first round was slower for both, at 3.18 and 3.60 ms. The view looks down at terrain, so little sky was visible. A frame full of sky was not measured.

## Pack objects, weather and colored shadows

Windows 11, GeForce RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan, 854x480.

The `features` test uses a temporary pack that paints each object by its id. A pig, a slime, an armor stand without an id and a chest had the expected colors. The hand, clouds and rain were drawn by the pack. With Sunlight, a ghast behind the camera cast a shadow into the view.

The extended `features` test on the same system checked a held map, breaking overlay, lightning and a beacon beam. Improved transparency kept the pack colors on the translucent slime, beam, overlay, lightning, clouds and rain. That mode ran without validation layers. With classic transparency and Khronos synchronization validation, a chest in a separate section behind the camera shaded 8,948 pixels. The test verifies that the chest is absent from the game's visible block entity list. The `terrain` test passed resize, reload, dimension changes, both transparency settings and shutdown with BSL and Complementary Reimagined.

The `features` test also ran with Sodium 0.9.4 for 26.4 on the same system, without validation layers. Put the Sodium JAR in `.tmp/gpu-run-features-sodium/mods/` and add `-PrunSuffix=sodium` to the command. The pig, slime and chest kept their pack colors. The chest behind the camera shaded 13,788 pixels with Sunlight. That run predated [Sodium material IDs and fade](#sodium-material-ids-and-fade).

The `cast` test loads each local pack in a scene with entities, a chest, stained glass, water and a held item. It takes four shots: by day, with a low sun, in third person and in rain. With BSL and Complementary Reimagined they are compared with Iris in the same way as [the fixed scene](#image). Each cell is the mean difference and the share of pixels above 16.

| Pack | Shot | Sky and trees | Ground |
| --- | --- | --- | --- |
| BSL | Day | 14.77, 36.44% | 3.77, 5.51% |
| BSL | Low sun | 6.41, 10.97% | 2.00, 2.30% |
| BSL | Third person | 0.59, 0.24% | 8.51, 11.13% |
| BSL | Rain | 7.50, 3.59% | 8.12, 11.22% |
| Complementary Reimagined | Day | 5.92, 5.01% | 4.29, 5.40% |
| Complementary Reimagined | Low sun | 4.48, 3.99% | 2.73, 3.38% |
| Complementary Reimagined | Third person | 1.45, 0.06% | 4.84, 5.47% |
| Complementary Reimagined | Rain | 9.01, 15.94% | 5.07, 7.65% |

- The player has a random default skin in each run, which raises the third-person numbers. Raindrops also fall in different places.
- The BSL day sky differs because of its moving clouds, as in the fixed scene.
- Rain in Complementary was too bright at first. In Iris, `smooth()` in `shaders.properties` counts its half-life in tenths of a second, measured by watching its output. Matching that lowered the ground difference from 17.60 to 5.07.

The `image`, `life`, `items`, `uniforms`, `packs`, `terrain`, `fade` and `sky` tests also passed.

The `features` and `cast` tests ran under Khronos validation with synchronization checks and logged no errors. All 15 readbacks passed.

At 1920x1080 in the `profile` scene, rounds 1 to 4 averaged 2.94 ms per frame with BSL and 3.07 ms with Complementary Reimagined, against 2.83 and 2.90 ms before this change. The scene is mostly terrain. A crowd of entities was not measured.

## Camera motion and End flashes

The `uniforms` world test passed on Windows 11 with Minecraft 26.4.1, JDK 25.0.5.1, Rust 1.100.1 (Windows GNU), GeForce RTX 5070 Ti, NVIDIA 617.42 and Vulkan. It ran in a hidden 854×480 window with seed 42, render distance 8 and frozen ticks.

A temporary ZIP colors the frame according to the uniforms it receives. The first-person frame was red. Switching to the rear camera at 35° pitch gave a positive Y offset, a negative Z offset and four blocks of travel (green). The next frame reported zero travel (blue). Moving back to first person while the pack was paused gave zero travel on resume (red).

The test finds a tick with flash intensity above 0.6 using Minecraft's `EndFlashState`, sets the End clock to that tick and faces the flash. The frame was yellow, indicating that intensity matched within 0.001 and the view-space position was within 0.1 of `(0, 0, -100)`. Returning to the Overworld gave zero for both flash uniforms (red).

## Frame comparison

The scene has water, stained glass, a hand and the HUD at 854x480. A stone roof sits above the view.

- With improved transparency, Identity matches vanilla exactly.
- With classic transparency, about 2% of pixels differ by at most 2 of 255. Two vanilla frames in the same scene also differ. The test accepts Identity only if it adds no more than 0.05 percentage points over that.
- Under the roof, Sunlight measures 0.602 of vanilla brightness and 1.050 in the open. The shader's targets are 0.60 and 1.05. The roof is off screen, so the shadow comes from world geometry.

## GPU time

On Windows 11, RTX 5070 Ti, driver 617.42, Minecraft 26.4.1 Vulkan and JDK 25.0.5.1, the GPU readback test checked positive timings for every active program after reload, including separate shadow and deferred samples for Sunlight. All 15 pixel checks passed. The test initializes the pass list at 320×240. Each program uses a separate asynchronous game timer. Samples can come from different frames, so the rows need not add up to the total.

Single readings at 854x480 with render distance 8 while another test client was running. They are not benchmarks.

| Effect | GPU time |
| --- | --- |
| Identity | 0.04 ms |
| Sunlight | 0.16-0.47 ms |
| BSL, Complementary | 0.84-0.91 ms |

## Comparison with Sodium and Iris

Sodium 0.9.4 and Iris 1.12.5 on Minecraft 26.4.1. Iris requires Sodium, so its rows include it. All ran on the Vulkan backend.

The original Sodium runs of `image`, `life` and `packs` used the fallback without shadows or pack terrain. See [the newer checks](#sodium-terrain-and-shadows).

### Image

In the pack scene, lit and shadowed grass, leaves, stone, water reflections and stained glass look close to Iris with BSL and Complementary Reimagined. Objects, the hand and weather are compared [separately](#pack-objects-weather-and-colored-shadows).

The `packs` and `reference` tests build the same trees in every run and take one shot without the HUD and hand. `packs` compares its shot with the Iris one. The table shows the largest channel difference per pixel, from 0 to 255: its mean, and the share of pixels above 16. It was measured on the RTX 5060 Ti at 854x480 with the same texture filtering and cloud range. "Repeat" compares runs of Livermorium with each other and shows the larger of two results, one of them with Vulkan validation on.

| Pack | Part | Iris, mean | Iris, above 16 | Repeat, mean | Repeat, above 16 |
| --- | --- | --- | --- | --- | --- |
| BSL | Sky and trees | 17.35 | 36.49% | 0.81 | 0.20% |
| BSL | Ground | 2.70 | 3.63% | 0.54 | 0.00% |
| Complementary Reimagined | Sky and trees | 2.41 | 3.05% | 2.14 | 2.82% |
| Complementary Reimagined | Ground | 2.33 | 2.40% | 0.65 | 0.41% |

- The BSL sky differs because its clouds are in another position. They move with time, and the two mods probably start that clock at different moments. This was not confirmed.
- Leaves seen from the side keep their gaps, as in Iris. Runs differ mostly at the edges of leaves.
- This table predates colored shadows, which add a tint to the pool and below stained glass.

### Frame time with pack terrain

Same scene as below, 376 loaded chunks, measured in one session with one client at a time. Livermorium values average four five-second rounds, Iris three.

| Setup | Mean frame | p95 |
| --- | --- | --- |
| Off | 0.42 ms | 0.64 ms |
| Sunlight | 0.69 ms | 0.97 ms |
| BSL | 2.97 ms | 3.74 ms |
| BSL in Iris | 2.60 ms | 3.31 ms |
| Complementary Reimagined | 3.39 ms | 5.43 ms |
| Complementary Reimagined in Iris | 3.33 ms | 3.94 ms |

On the 5060 Ti, BSL took about 14% longer per frame than in Iris. Complementary had a similar mean, but its rounds ranged from 2.88 to 3.92 ms. This run had no pass or pause trace. The following measurements use a different GPU.

### Pass costs and long frames on the RTX 5070 Ti

Windows 11, Ryzen 7 5700X, NVIDIA 617.42, Minecraft 26.4.1 Vulkan, JDK 25.0.5.1. Same view and settings as the capped run below, with the limiter disabled. The timing runs used commit `7dee2ef`, before the upstream ray query and camera changes were merged. The comparison used the default packs, BSL 10.1.10 and Complementary Reimagined r5.10.1. Iris 1.12.5 with Sodium 0.9.4 and Fabric API 0.170.1 reported High for both. All three clients saw 376 loaded chunks. Only one client ran during each measured interval.

| Pack and renderer | Mean | p95 | p99 |
| --- | ---: | ---: | ---: |
| BSL, Livermorium | 1.915 ms | 2.230 ms | 2.362 ms |
| BSL, Iris | 1.590 ms | 1.889 ms | 2.041 ms |
| Complementary, Livermorium | 2.113 ms | 2.435 ms | 2.591 ms |
| Complementary, Iris | 1.892 ms | 2.244 ms | 2.507 ms |

Each cell averages the corresponding statistic over three five-second rounds with Frame timing off. Use the same ZIP names as the capped test and run `runClient -PgpuTest -PworldTest=profile`. The client alternates packs, requests GC before the 2.5 s settling period, and uses Flight Recorder to compare intervals of at least 5 ms with `jdk.GCPhasePause` events. For Iris use `-PworldTest=speed -PrunSuffix=iris-<pack>`, install the three mods under `.tmp/gpu-run-speed-iris-<pack>/mods` and select the ZIP in that client's Iris settings. Verify the Iris log names the pack. The test's Off label refers to Livermorium.

Two additional Livermorium rounds sample GPU timers every eighth frame. The table shows mean milliseconds. GPU queries are asynchronous. The timing rounds are separate from the comparison above.

| Pack | Whole effect | Terrain | Water | Shadow | Clears, depth and transfers | Most expensive fullscreen program |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| BSL | 1.776 | 0.429 | 0.130 | 0.118 | 0.155 | composite4, 0.195 |
| Complementary | 1.994 | 0.613 | 0.095 | 0.140 | 0.170 | composite1, 0.247 |

BSL took 0.324 ms longer per frame here (20.4%). The effect alone exceeded the entire Iris frame. GPU utilization averaged 95% across the uncapped BSL rounds. Terrain was the most expensive individual pass. The renderer also clears both sides of each clearable buffer (0.066 ms) and converts or transfers full-resolution images (0.089 ms). These are absolute costs. Iris uses different geometry and draws more of the scene through the pack, so subtracting all of these costs from the gap would overstate the evidence.

A separate diagnostic copy of `ba71f32` tested how much of the BSL cost comes from preserving the game's translucent draws. In the same frozen view (376 loaded chunks, 413 shadow casters), six five-second rounds kept one BSL instance warm with Frame timing off. A ran normally. B omitted only the opaque color store, snapshot copy and late merge in `Chain`. In A/B/B/A/A/B order the means were 1.919, 1.849, 1.852, 1.910, 1.901 and 1.868 ms. The difference between group means was 0.054 ms, close to the 0.044 ms summed GPU readings for these operations. The bypass loses later game draws and the screenshots differed. It is not shipped. This isolates one contributor but leaves most of the Iris gap unexplained. A matching Iris terrain and fullscreen breakdown is still needed.

Complementary's three round means were 2.102, 2.109 and 2.129 ms. Of 7,098 intervals, one lasted at least 5 ms (11.41 ms). It overlapped a JVM garbage collection pause. The other two rounds peaked at 3.56 and 3.13 ms. This run did not reproduce the sustained slow rounds on the 5060 Ti.

### Repeat on the RTX 5060 Ti

Windows 11, Core i5-12400F, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, JDK 25.0.1, commit `b799bcb`. Same `profile` test, view, packs and 376 loaded chunks as above. No other game was running. In the sampled rounds GPU load averaged 97-98% and the clock stayed at or above 2685 MHz. Iris was not measured in this run.

| Pack | Mean | p95 | p99 |
| --- | ---: | ---: | ---: |
| BSL | 2.961 ms | 3.298 ms | 3.510 ms |
| Complementary | 3.080 ms | 3.385 ms | 4.527 ms |

Each cell averages three five-second rounds with Frame timing off. Two more rounds sampled the GPU timers:

| Pack | Whole effect | Terrain | Water | Shadow | Most expensive fullscreen program |
| --- | ---: | ---: | ---: | ---: | --- |
| BSL | 2.698 | 0.705 | 0.186 | 0.176 | composite4, 0.251 |
| Complementary | 2.675 | 0.801 | 0.150 | 0.188 | composite1, 0.366 |

The first Complementary round averaged 3.600 ms and had 35 of 1,388 frames of at least 5 ms, up to 7.88 ms. None overlapped a garbage collection pause. Light file reads ran on the same computer during the test, so outside interference is possible. The other four rounds averaged 2.81-2.89 ms with no frame of 5 ms or more. The earlier sustained slow rounds did not return, and their cause is still unknown.

### GPU load with a frame limit

Windows 11, Ryzen 7 5700X, RTX 5070 Ti, NVIDIA 617.42, Minecraft 26.4.1 Vulkan, JDK 25.0.5.1. The hidden client used the terrain fade and frame limiter changes before the upstream camera and ray query merge. It used the frozen `speed` view (seed 42, 1500.5 130 -1500.5, yaw 0°, pitch 20°, render distance 8, 376 loaded chunks), 1920×1080, VSync and Frame timing off, default pack settings. The test sets the game's limiter directly for 144 FPS.

| Effect | Mean FPS at 60 / 144 | GPU load at 60 / 144 | Board power at 60 / 144 |
| --- | --- | --- | --- |
| Off | 59.9 / 142.9 | 3.7% / 7.2% | 32.9 / 39.3 W |
| Sunlight | 59.8 / 143.0 | 5.6% / 9.6% | 35.6 / 43.6 W |
| BSL 10.1.10 | 59.8 / 142.9 | 13.3% / 27.7% | 52.9 / 89.3 W |
| Complementary Reimagined r5.10.1 | 59.9 / 143.1 | 15.0% / 30.4% | 56.3 / 97.3 W |

Place the original ZIPs at `.tmp/packs/bsl-shaders.zip` and `.tmp/packs/complementary-reimagined.zip`. Run the following in separate terminals with the README environment. Keep sampling for 20 seconds after the test to flush buffered rows.

```sh
nvidia-smi --query-gpu=timestamp,utilization.gpu,power.draw --format=csv,noheader,nounits -lms 200 -f .tmp/power.csv
bash gradlew --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=power
```

Average the device readings between each logged `startMs` and `endMs` (Unix milliseconds, convert the CSV from local time). Each row uses one five-second interval per limit after 2.5 seconds of settling, with 24–25 samples per interval. FPS is 1000 divided by mean frame time in ms. These are short whole-board readings including the desktop. They do not measure energy attributable to the mod alone.

### Load and memory before pack terrain

These runs predate terrain programs, so the pack rows for Livermorium are out of date.

The `speed` test hovers over a forest with hills and water, seed 42, 1920x1080, 329 loaded chunks (about render distance 8, with fog set for 16), VSync off, hidden window. Clients ran one at a time. Values average two five-second rounds, or three for Iris. Off means Livermorium is installed with no effect.

| Setup | Mean frame | p95 | GPU load | GPU power | Process VRAM | Process RAM |
| --- | --- | --- | --- | --- | --- | --- |
| Off | 0.53 ms | 0.74 ms | 80% | 105 W | 500 MB | 2.4 GB |
| Off, Sodium | 0.45 ms | 0.61 ms | 84% | 114 W | 440 MB | 2.6 GB |
| Sunlight | 0.90 ms | 1.27 ms | 79% | 108 W | 580 MB | 2.4 GB |
| Sunlight, Sodium, no shadows | 0.60 ms | 0.84 ms | 91% | 122 W | 510 MB | 2.6 GB |
| BSL | 2.31 ms | 2.92 ms | 94% | 134 W | 680 MB | 2.5 GB |
| BSL, Sodium, no shadows | 2.11 ms | 2.75 ms | 96% | 129 W | 610 MB | 2.6 GB |
| BSL in Iris | 3.11 ms | 3.92 ms | 98% | 145 W | 850 MB | 2.8 GB |
| Complementary Reimagined | 2.31 ms | 2.91 ms | 93% | 130 W | 720 MB | 2.5 GB |
| Complementary Reimagined, Sodium, no shadows | 1.91 ms | 2.50 ms | 95% | 131 W | 680 MB | 2.6 GB |
| Complementary Reimagined in Iris | 3.22 ms | 4.07 ms | 98% | 151 W | 960 MB | 3.3 GB |

The pack rows are not a like-for-like race, because Livermorium skipped `gbuffers` programs and drew a plainer image. Rounds of one setup differ by up to 8%. RAM depends on JVM heap growth.

For longer distances, moving cameras and chunk loading with effects off, see the client workloads below.

## Client workloads at 16 and 32 chunks

Windows 11 IoT Enterprise LTSC, Ryzen 7 5700X, RTX 5070 Ti, NVIDIA 617.42, Vulkan, JDK 25.0.5.1, Minecraft 26.4.1 and Loader 0.20.1. The Sodium column includes Sodium 0.9.4 and Fabric API 0.170.1. Each configuration uses one run in a fresh seed 42 world. These measurements do not establish results on a weak PC.

Run `scripts/compare.ps1 -World bench` in the README environment. To measure the section budget separately, use `runClient -PgpuTest -PworldTest=bench -PrunSuffix=budget -PchunkBudget`. All runs use 1920×1080 with VSync and effects off, the game's unlimited setting and a hidden window. Each sample lasts five seconds. The crowd is 192 frozen cows at distance setting 8. The wall is then added without moving the camera. The remaining samples run with ticks enabled. At each distance we teleport to (1500.5, 130, 1500.5), measure loading immediately, wait 20 seconds, measure the view and move south in spectator mode by four blocks every 100 ms. The second load expands the previous area. Both clients reached 1,057 and 3,725 loaded chunks for the stationary views.

Each cell gives the median and p99 frame interval in ms. CPU and GPU columns give the corresponding render times for the base run. CSVs in each test directory pair the CPU wall time from just before the GUI update through command recording with Vulkan timestamps around that same work. Intervals also include ticks, waiting and presentation. CPU and GPU work can overlap. Timestamps can include queue idle time.

| Scene | Base | Base CPU | Base GPU | Sodium | Original eight-section budget |
| --- | ---: | ---: | ---: | ---: | ---: |
| crowd | 1.248 / 3.180 | 1.112 / 2.675 | 0.241 / 0.399 | 0.868 / 1.700 | 1.090 / 2.592 |
| wall | 1.116 / 2.411 | 1.008 / 2.190 | 0.223 / 0.376 | 0.777 / 1.162 | 1.007 / 1.588 |
| load-16 | 0.447 / 3.979 | 0.257 / 1.091 | 0.119 / 3.007 | 0.443 / 3.344 | 0.424 / 2.534 |
| view-16 | 0.526 / 1.219 | 0.352 / 0.733 | 0.335 / 0.521 | 0.440 / 0.878 | 0.497 / 1.117 |
| flight-16 | 0.587 / 2.450 | 0.441 / 1.633 | 0.245 / 0.582 | 0.490 / 2.154 | 0.548 / 2.501 |
| load-32 | 1.078 / 5.590 | 0.906 / 3.571 | 0.589 / 2.402 | 0.710 / 5.102 | 0.865 / 8.174 |
| view-32 | 1.016 / 2.820 | 0.861 / 2.477 | 0.718 / 0.972 | 0.800 / 1.421 | 0.960 / 1.952 |
| flight-32 | 1.888 / 10.067 | 1.656 / 7.660 | 0.581 / 1.476 | 0.841 / 5.417 | 1.531 / 8.634 |

The base flight at 32 chunks spends considerably longer recording frames on the CPU than executing them on the GPU. The eight-section budget lowered flight p99 in that run but increased the initial load p99 from 5.590 to 8.174 ms. At 16 chunks the change in flight p99 went the other way. Keep this experiment off by default. World generation, server updates and worker completion order introduce noise. The run gives no evidence that a replacement Rust terrain renderer would beat Sodium.

### Timed section budget

Repeat the workload above without Sodium, first with `-PrunSuffix=base` and then with `-PrunSuffix=budget -PchunkBudget`. The client starts a 0.5 ms window at the first ready distant section in each extraction. It allows up to two copies even when the first is slow and caps bursts at 32. Nearby sections, player edits and existing meshes bypass this check. Deferred sections stay dirty. Sodium uses its own scheduler.

The table gives p99 frame intervals in ms on the same PC. Each column pair uses a fresh world per run. A separate Gradle test ran during the first budget client's warmup and crowd scene. The repeat ran without a concurrent build.

| Scene | Base 1 | Timed 1 | Base 2 | Timed 2 |
| --- | ---: | ---: | ---: | ---: |
| load-16 | 3.552 | 3.101 | 2.830 | 2.363 |
| flight-16 | 2.645 | 2.352 | 4.883 | 2.351 |
| load-32 | 5.825 | 4.344 | 6.738 | 4.580 |
| flight-32 | 8.768 | 7.274 | 7.427 | 7.147 |

In the repeat the timed client deferred zero copies during the 16-chunk load and flight. Its 16-chunk stationary view had 1,057 loaded chunks versus 1,282 for the base run. Differences there cannot be attributed to throttling. At 32 chunks the timed load admitted 1,617 distant copies and deferred 3,392 attempts including retries. Both stationary views reached 3,725 loaded chunks. The timed flight deferred 115 attempts.

For the repeated 32-chunk load, subtract consecutive `start_ns` values in `load-32.csv`. The maximum fell from 82.175 to 65.116 ms, but intervals over 1/60 s increased from 11 to 14 and those over 50 ms from one to two. The longest timed interval included only 1.4 ms of measured CPU rendering and 0.2 ms of GPU work. These samples do not isolate the remaining delay. The budget stays off by default. The benchmark logs interval counts, the longest interval and the corresponding render times under `WORLD stalls`.

### Frame stall comparison

Use the same Windows PC, versions, seed, route and settings as the timed section test. Run each variant in a fresh directory without other mods. Start with `runClient -PgpuTest -PworldTest=bench -PchunkBudget -PstallProfile -PrunSuffix=phasebase`. Change the suffix for each run. Add `-PpacketBudget` for pacing and `-PtestZgc` for ZGC. The latter passes `-XX:+UseZGC` to the test client only. The default here was G1. The section budget stayed on throughout.

The packet experiment applies only to the local benchmark client. It leaves every packet in order. When at least 2 ms have elapsed since the first full chunk in a queue drain, the client can stop before the next full chunk. With `-PpacketBudget` it drains normally after two consecutive yields. With `-PpacketBudget=timed` it stops yielding once 50 ms have elapsed since the first yield. Neither policy can interrupt a running handler. Other updates behind the chunks can arrive later. Both policies stay out of the shipped JAR.

For each CSV row except the last, subtract its `start_ns` from the next one. The test checks that the result equals CPU render time plus these wall times, in nanoseconds.

- `submit` includes the closing timestamp and command submission. Submission can wait for prior work. `present` measures the surface call separately.
- `between` covers the remaining frame tail, limiter and loop work before packet processing. `chunks` covers full chunk handlers inside the packet drain. `packets` covers the rest of that drain up to the task queue.
- `tasks` measures the task drain. `updates` includes ticks, sound and input up to render entry. `setup` includes test polling and surface acquisition before the next CPU sample.

The `chunk_count` and `max_chunk_ns` columns count full chunk handlers and report the longest one per interval. They are available starting with the G1 repeat. The final row has no following start, so its interval columns are blank.

GPU time overlaps the CPU phases. With `-PstallProfile`, JFR adds `gc_ns` for JVM pauses and `wait_ns` for render-thread parks, monitor waits, lock contention and sleeps of at least 1 ms. The test clips events to each interval. These times can overlap each other and the phases. Native waits may be invisible to JFR. The profiler adds overhead, so compare like runs.

Each row covers one five-second load at 32 chunks. The last two columns count intervals longer than 1/60 s and the subset that overlapped a GC pause. A pause can explain only part of an interval.

| Test | p99 (ms) | Max (ms) | Peak chunk handling per interval (ms) | Slow | With GC |
| --- | ---: | ---: | ---: | ---: | ---: |
| G1 | 4.805 | 95.471 | 25.523 | 13 | 6 |
| G1 with pacing | 5.620 | 101.723 | 97.607 | 16 | 7 |
| ZGC | 3.944 | 81.496 | 65.128 | 4 | 0 |
| ZGC with pacing | 5.233 | 38.909 | 26.256 | 6 | 1 |
| G1 with pacing, repeat | 4.822 | 34.246 | 24.670 | 10 | 5 |
| G1 with timed pacing | 5.117 | 53.594 | 24.149 | 13 | 7 |

In the G1 repeat, the two intervals before the peak handled 15 and 18 chunks in 2.071 and 2.024 ms. The next interval handled 187 in 24.670 ms with no GC overlap. Its longest individual handler took 0.308 ms. The two-yield limit shifted the remaining work into one drain. Timed pacing yielded 39 times during loading but still handled 171 chunks in 24.149 ms in one interval. Its longest handler there took 0.363 ms.

Other stalls have different causes. In the G1 run without pacing, 39.86 ms of a 42.79 ms interval went to submission with no measured GC overlap. On the 32-chunk flight, six of seven slow G1 intervals overlapped GC. ZGC without pacing had one slow flight interval and no such overlap. These are short samples with variable worker completion and chunk delivery. The runs reached 3,725 chunks in the stationary 32-chunk view. Neither pacing policy consistently improved load p99. Keep them in the benchmark and measure submission waits separately before changing the renderer.

### Local chunk delivery

The largest 32-chunk load burst took 29.5–32.8 ms in the controls and 4.3–5.5 ms with local delivery limits. The 16-chunk load p99 rose in both pairs. Keep this option off by default. The 32-chunk runs still had frames over 50 ms.

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 1920×1080, VSync and effects off, no other mods. The same seed and route as the [client workloads](#client-workloads-at-16-and-32-chunks) ran in four fresh directories. Both settings used the section budget and JFR. The client packet pacing experiment stayed disabled.

Run the following from the README environment. The order reverses in the second pair.

```powershell
foreach ($variant in "streambase", "stream1", "stream2", "streambase2") {
    $options = @("-PgpuTest", "-PworldTest=bench", "-PchunkBudget", "-PstallProfile", "-PrunSuffix=$variant")
    if ($variant -in "stream1", "stream2") { $options += "-PlocalChunks" }
    .\gradlew.bat --project-cache-dir .tmp/project runClient @options
    if ($LASTEXITCODE) { throw "Failed $variant" }
}
$files = foreach ($variant in "streambase", "stream1", "stream2", "streambase2") {
    foreach ($scene in "load-16", "flight-16", "load-32", "flight-32") {
        ".tmp/gpu-run-bench-$variant/$scene.csv"
    }
}
cargo run --locked --example chunk_stalls -- $files
```

Each row covers the first five seconds of loading at distance 32. The peak column gives the most cumulative client chunk handling time in one frame interval. Counts above 16.67 and 50 ms refer to whole intervals. The final column is the GC overlap of the longest interval.

| Run | Total handled | Max per interval | Peak (ms) | p99 (ms) | >16.67 / >50 ms | Longest (ms) | GC (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Control 1 | 1,315 | 252 | 32.830 | 5.190 | 9 / 1 | 63.955 | 4.412 |
| Limited 1 | 1,189 | 32 | 4.297 | 5.037 | 9 / 1 | 71.948 | 0.000 |
| Limited 2 | 1,163 | 43 | 5.483 | 6.734 | 11 / 2 | 79.970 | 13.600 |
| Control 2 | 1,186 | 265 | 29.529 | 7.714 | 11 / 2 | 91.906 | 18.239 |

The longest interval in each row spent most of its time in CPU rendering. In Limited 1 that phase took 68.013 ms, with no measured GC or thread wait overlap. The trace cannot isolate the cause within that phase. The largest individual batch in both limited runs was 32 chunks. Several batches can arrive between frames. Smaller batches can postpone distant terrain, and fewer chunks arrived in the first five seconds of both limited runs.

The remaining measurements are p99 frame intervals in ms.

| Scene | Control 1 | Limited 1 | Limited 2 | Control 2 |
| --- | ---: | ---: | ---: | ---: |
| Load 16 | 2.479 | 3.475 | 3.828 | 3.641 |
| Flight 16 | 2.242 | 4.211 | 3.528 | 3.279 |
| Flight 32 | 6.781 | 8.803 | 6.531 | 6.942 |

All four stationary views reached 1,057 and 3,725 chunks. Limited 2 also checked every coordinate in the game's tracking view after the stationary sample and found zero missing positions at both distances. The check reads only already loaded chunks. A separate Rust test suite for the CSV reader runs with `cargo test --locked --example chunk_stalls`. It checks the frame time sum, handles traces with and without JFR, and rejects incomplete rows.

The paired `life` clients requested all four experimental switches. The base run enabled local delivery and the Sodium 0.9.4+mc26.4 run checked that it stayed disabled. Both completed three resizes, three resource reloads, a Nether round trip and shutdown. The hidden client skipped minimize and fullscreen. No remote player joined during testing.

### Section grid rebuilds

Creating and placing the 32-chunk grid took 25.0 and 27.9 ms in the controls and 10.3 and 9.1 ms with `sectionGrid`. Overall frame times did not improve consistently, and one run with the switch on had a 62.5 ms frame. Keep this option off by default.

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 1920×1080, VSync and effects off, no other mods. Four fresh directories used the seed and route of the [client workloads](#client-workloads-at-16-and-32-chunks), with the section budget, local chunk delivery and JFR on in every run. The order was control, grid, grid, control. The second pair ran at commit 111ce34 through `./scripts/weak-pc.ps1 -GridOnly`. The first used the working tree before that commit:

```powershell
$common = "-PgpuTest", "-PworldTest=bench", "-PchunkBudget", "-PlocalChunks", "-PstallProfile"
.\gradlew.bat --project-cache-dir .tmp/project runClient @common -PrunSuffix=gridbase
.\gradlew.bat --project-cache-dir .tmp/project runClient @common -PrunSuffix=gridon -PsectionGrid
```

The columns split one rebuild after the render distance changes, in ms. Only creation and placement use the new code. Clearing releases the previous grid and varies between runs.

| Distance | Run | Clear | Create | Graph | Place | Total |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 16 | Control 1 | 2.16 | 6.86 | 0.03 | 4.83 | 13.89 |
| 16 | Grid 1 | 2.29 | 5.25 | 0.04 | 0.59 | 8.17 |
| 16 | Grid 2 | 1.90 | 4.64 | 0.04 | 0.63 | 7.20 |
| 16 | Control 2 | 2.20 | 6.75 | 0.03 | 3.54 | 12.52 |
| 32 | Control 1 | 12.54 | 14.47 | 0.08 | 10.49 | 37.57 |
| 32 | Grid 1 | 5.91 | 8.65 | 0.05 | 1.70 | 16.31 |
| 32 | Grid 2 | 19.32 | 7.31 | 0.06 | 1.79 | 28.48 |
| 32 | Control 2 | 6.80 | 15.98 | 0.05 | 11.88 | 34.70 |

The separate update tracker took 2.9 and 3.1 ms in the controls and 3.9 and 3.8 ms with the grid at distance 32. That gives back about 1 ms of the saving.

Whole frames at distance 32 are below, in ms.

| Run | Load p99 | Load longest | Load >16.67 / >50 ms | Flight p99 | Flight longest |
| --- | ---: | ---: | ---: | ---: | ---: |
| Control 1 | 7.140 | 46.540 | 12 / 0 | 6.600 | 30.324 |
| Grid 1 | 5.224 | 38.783 | 9 / 0 | 5.330 | 26.130 |
| Grid 2 | 5.812 | 62.458 | 12 / 1 | 6.008 | 31.895 |
| Control 2 | 5.068 | 42.680 | 10 / 0 | 24.180 | 48.882 |

In both controls the longest load frame was CPU rendering, at 45.2 and 41.5 ms. With the grid it moved to submission, at 33.1 and 55.7 ms. Control 2 was also about twice as slow at the median in the stationary view and flight at distance 32. The cause is unknown, so its flight result is not evidence for the grid. Every run reached 1,057 and 3,725 chunks with no missing positions.

`-PworldTest=grid` moves the camera one section at a time along X, along Z and diagonally, across positive and negative coordinates. It then teleports away and back. With the switch off and on, all 6,936 sections had the right position and lookup at each of eight stops. Frames after the return matched the first frame exactly within each run. A block edit appeared afterwards. Add `-PsectionGrid -PrunSuffix=on` for the second client. JVM tests compare the moved columns with a full reposition at radii 2, 8, 16 and 32.

The paired `life` clients requested all five switches. The base run enabled the grid and the Sodium 0.9.4+mc26.4 run checked that it stayed off. Both completed three resizes, three resource reloads, a Nether round trip and shutdown. The hidden client skipped minimize and fullscreen. The cost of a single one-section move was not timed separately, and no weak PC has been tested.

### Worker priority and GC

Long submissions during loading were waits for an older frame, not GPU work. Running the background workers below normal priority cut them from 82 to 31 with G1 and from 65 to 20 with ZGC. All loading switches together with ZGC gave 13 frames over 16.67 ms in eight loads, against 60 with the game's defaults. Keep `quietWorkers` off by default until it has been tested on other processors.

Windows 11, Core i5-12400F with 12 logical cores, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 1920×1080, VSync and effects off, no other mods. Each client loads four new places for five seconds, first at distance 16 and then at 32. The priority alternates between places, and a second client in a fresh directory swaps the order. This gives eight loads per setting at the same coordinates. The test changes the priority of the running worker threads directly.

```powershell
$common = "-PgpuTest", "-PworldTest=stalls", "-PstallProfile"
$loading = "-PchunkBudget", "-PlocalChunks", "-PsectionGrid"
foreach ($order in "", "-swap") {
    .\gradlew.bat --project-cache-dir .tmp/project runClient @common "-PrunSuffix=a$order"
    .\gradlew.bat --project-cache-dir .tmp/project runClient @common -PtestZgc "-PrunSuffix=z$order"
    .\gradlew.bat --project-cache-dir .tmp/project runClient @common -PtestZgc @loading "-PrunSuffix=all$order"
}
```

A probe splits each submission into the queue call, the wait for the frame two submissions back, and releases. In the first run without any switch, 27 submissions of at least 8 ms in one 16-chunk load spent 431 ms waiting and 1 ms in the queue call. The GPU median was 0.175 ms. No new device memory was allocated around these waits.

Counts cover all eight loads. Slow submissions took over 8 ms. The last column compares p99 at the same place.

| Collector and switches | Workers | Frames >16.67 / >33.33 / >50 ms | Longest (ms) | Slow submissions | Lower p99 |
| --- | --- | ---: | ---: | ---: | ---: |
| G1 | Normal | 60 / 6 / 0 | 46.4 | 82 | |
| G1 | Quiet | 55 / 9 / 2 | 71.4 | 31 | 7 of 8 |
| ZGC | Normal | 35 / 5 / 1 | 66.0 | 65 | |
| ZGC | Quiet | 17 / 6 / 0 | 44.0 | 20 | 8 of 8 |
| ZGC, budget, delivery and grid | Normal | 25 / 4 / 3 | 59.2 | 49 | |
| ZGC, budget, delivery and grid | Quiet | 13 / 1 / 0 | 34.8 | 13 | 7 of 8 |

Priority alone barely changes the number of long frames with G1, because GC pauses overlap 33 of the remaining 55. Its two frames over 50 ms fell in the first two loads of a new client and were mostly CPU render and update work. The loaded chunk counts after five seconds were mixed. Across eight loads quiet workers had 11% more with G1, 2% fewer with ZGC and 14% fewer with every switch. The counts include chunks left from the previous place, so they do not measure loading speed exactly.

The paired `life` clients requested all six switches and checked the priority of every worker. It was 3 without other mods and stayed at 5 with Sodium 0.9.4+mc26.4. Both passed three resizes, three resource reloads, a Nether round trip and shutdown. Flight, weak PCs, other processors, Linux and a PC busy with other programs were not tested.

### Object visibility and animation

[EntityCulling](https://github.com/tr7zw/EntityCulling) already checks visibility asynchronously. [ImmediatelyFast](https://github.com/RaphiMC/ImmediatelyFast) batches immediate rendering, including particles and block entities. The switches in the README skip overlapping work when these mods are present. Only Sodium was tested here.

The `walls` test uses the same crowd with 17 chests. It compares frozen frames with the HUD hidden, first with the optimization off and then on. The test removes a three-block-wide strip from a stone wall to check partial visibility. With Sunlight active, the same test counted 223 casters and no wall skips. The `poses` test moves the camera ten blocks back and adds 63 chests. It checks that both animal and lid poses were reused. The two samples share a JVM and the enabled sample comes second, so the small pose difference needs more runs to separate it from warm-up.

| Scene | Median interval off / on (ms) | p99 off / on (ms) | Maximum RGB difference |
| --- | ---: | ---: | ---: |
| Open | 1.148 / 1.203 | 1.967 / 1.810 | 0 |
| Solid wall | 1.131 / 0.396 | 1.527 / 0.578 | 0 |
| Opening | 1.133 / 0.892 | 1.598 / 1.511 | 0 |
| Identical poses | 1.063 / 1.026 | 1.734 / 1.447 | 0 |

### Distant walk cycles

Use `runClient -PgpuTest -PworldTest=poses -PrunSuffix=stride3` and repeat with `-PrunSuffix=stride4`. Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, no other mods, 1920×1080, distance 8, VSync off. The test removes the chests after the original frozen comparison and adds a pig to the 192 cows. It drives distinct walk cycles in place once per client tick, with speeds from 0.2 to 0.392. The camera moves from (0.5, 206, −10.5) to (0.5, 210, −42.5). Each five-second pair runs in one JVM with pose reuse off first.

The extra hooks load only when the pose switch is available and enabled at startup. Each eligible animal stores two diagonal leg rotations and their animation inputs. The game resets the model and updates its head on every stride lookup. Reuse requires the same quarter of the animal's current tick and an estimated change of at most 0.035 radians. For a walk phase change Δp and speed change Δs, the estimate is `1.4 × (|Δs| + 0.6662 × previousSpeed × |Δp|)`. This follows from the maximum slope of cosine. A larger change refreshes the sample immediately. Only the standard cow and pig models at least 48 blocks away qualify. Babies, enlarged animals, stationary legs and fields of view below 60° bypass the stride cache.

| Run | Distance | Median off / on (ms) | p99 off / on (ms) | Fresh / reused rotations with switch on |
| --- | --- | ---: | ---: | ---: |
| 1 | Near | 1.146 / 1.032 | 3.362 / 2.742 | 0 / 0 |
| 1 | Far | 1.015 / 1.000 | 2.223 / 2.133 | 77,586 / 807,636 |
| 2 | Near | 1.027 / 0.968 | 2.587 / 2.288 | 0 / 0 |
| 2 | Far | 0.966 / 0.942 | 2.120 / 1.959 | 77,586 / 868,164 |

The distant runs reused 91.2% and 91.8% of the sampled leg poses. Frame times also fell in the near control where there was no stride reuse. The fixed order and JVM warm-up prevent attributing the small timing changes to this optimization.

The test then freezes ticks, resizes to 1100×620 and reloads resources. It sets three known stride inputs and compares the same frame with reuse off and on. A small change of 0.01 should hold the initial pose, while a jump of 0.4 must produce the game's updated pose. The comparison counts pixels with a channel difference above one. The test checks leg poses in isolation. Motion through the world and custom models remain unmeasured.

Both runs matched the initial and jumped frames exactly. The small change held the initial pose and differed from continuous animation at 36 of 682,000 pixels, with a maximum channel difference of 194. Both clients shut down normally.

### Shadows through a wall opening

Run `runClient -PgpuTest -PworldTest=walls -PrunSuffix=shadow` in the README environment without other mods. Repeat with `-PrunSuffix=repeat`. Both runs used Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, view distance 8, VSync off and frozen ticks. Each five-second pair at 1920×1080 uses the same JVM with wall culling off first. The Sunlight scene retains the opening, 192 cows and 17 chests from the previous comparison.

| Sunlight run | Median interval off / on (ms) | p99 off / on (ms) | Median CPU off / on (ms) | Median GPU off / on (ms) |
| --- | ---: | ---: | ---: | ---: |
| 1 | 1.879 / 2.091 | 3.728 / 3.668 | 1.718 / 1.905 | 0.576 / 0.573 |
| 2 | 2.021 / 1.749 | 3.617 / 3.125 | 1.842 / 1.612 | 0.566 / 0.567 |

The second run followed a refactor that moved the block extraction guard into the wall filter. The median changed in opposite directions across runs. There is no consistent Sunlight speedup, so the switch stays off by default.

After resize to 1100×620 and a resource reload, the test clears the crowd and captures the empty floor at time 1500. It then places a chest and a cow in turn behind the wall at (6, 204, 12). Their shadows fall into the opening. The test counts pixels where the green channel drops by more than 24 from the empty floor and checks the corresponding skip counter. Each object must darken over 100 pixels with either setting.

Both runs measured 1,002 darkened pixels for the chest and 1,530 for the cow with either setting. All six pairs per run matched exactly in RGB, including the three scenes with effects off. Both clients shut down normally.

### Sodium comparison

The paired `life` runs completed three resizes, three resource reloads, a round trip through the Nether and shutdown with Sunlight active. The tests requested all three switches and checked that they were disabled with Sodium. Minimize and fullscreen were skipped in the hidden client.

The earlier `image` runs measured a shadow ratio of 0.602 on the base renderer and 1.051 with the Sodium fallback. The Sodium timing and power rows above predate pack terrain support.

The particle test clears ambient particles, adds 512 flames in front and 512 behind the camera and advances the particle engine once. The largest submitted quad group held 512 particles in both clients. Minecraft 26.4.1 already tests particle centers against the frustum in `QuadParticleGroup` and groups the survivors by layer. Custom particles remain untested.

### Block entity batches

All 48 samples matched between the base client and Sodium 0.9.4+mc26.4 on Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, view distance 8. The base mods directory was empty. The second client had only Sodium in that directory. Both started at 854×480, resized to 1100×620 with Sunlight active, reloaded resources before the shadow comparison and shut down normally.

Run `./scripts/compare.ps1 -World batches` in the README environment. The test places one object and then 13 identical objects in a row, first for each type separately and then for all seven rows together. A spectator looks south from (0.5, 206, 0.5) with ticks frozen and the HUD hidden. Each sample covers one frame after a 900 ms settling period.

The test counts submissions to the block entity dispatcher and reads the index count at each `drawIndexed` call in `PreparedRenderType.draw` and `WorldDraws.features`. With effects active, the former includes recording and the game's own pass. The latter counts feature draws in the Sunlight shadow pass or the temporary ZIP pack's block program. The two counters overlap and should not be added. These probes run only in the test client.

The earlier test paired chests with blank signs. Blank signs submitted no glyph indices, so the single draw in that scene only covered chests. The new test puts five letters on each sign. The board belongs to terrain and the game retains text rendering in both effects.

Each cell gives draw calls / indices for one object of each listed type. The test requires the same number of calls and exactly 13 times the indices when the row grows to 13 objects. It also checks the exact number of submissions in each scene.

| Scene | Effects off | Sunlight shadows | ZIP block program |
| --- | ---: | ---: | ---: |
| Chest | 1 / 108 | 1 / 108 | 1 / 108 |
| Oak sign text | 1 / 30 | 0 / 0 | 0 / 0 |
| Ender chest | 1 / 108 | 1 / 108 | 1 / 108 |
| Red shulker box | 1 / 72 | 1 / 72 | 1 / 72 |
| White banner | 2 / 144 | 1 / 108 | 2 / 144 |
| Bell | 1 / 72 | 1 / 72 | 1 / 72 |
| Decorated pot | 1 / 168 | 1 / 168 | 1 / 168 |
| All seven | 7 / 702 | 5 / 636 | 6 / 672 |

At 91 objects the same three paths drew 9,126, 8,268 and 8,736 indices respectively. These measurements cover grouping with default models and materials. They do not establish frame time savings or cover custom renderers.

## Sodium material IDs and fade

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, render distance 8, texture filtering off. Compare `-PworldTest=materials` and `-PworldTest=fade` with `-PrunSuffix=base` and `-PrunSuffix=sodium`. The base directories contained no mods. The Sodium runs used only Sodium 0.9.4+mc26.4 in each test's mods directory.

| Test | Base | Sodium |
| --- | --- | --- |
| Concrete, red glass, water (RGB hex) | FF0000, 00F900, 0000F9 | FF0000, 00F900, 0000F9 |
| Same scene after swapping two pack IDs | 00FF00, FA0000, 0000FA | 00FF00, FA0000, 0000FA |
| Wall coverage in pixels, first visible / 300 ms later / fully visible | 352 / 4486 / 11716 | 375 / 4519 / 11716 |

The material test rewrites the temporary pack while the world stays loaded. The two translucent samples allow a difference of up to 11 per channel. The wall uses a one-second fade. Early coverage depends on upload timing, so the test checks increasing coverage. These runs measure correctness, not throughput.

Both Sodium tests passed again with the [Khronos synchronization checks](#vulkan-ray-query). The loader confirmed the device layer in both runs. Wall coverage was 1008 / 5134 / 11716. No validation errors or synchronization hazards were reported. The compact state index limit of 65534 was not exercised with a heavily modded registry.

The Sodium `features` test initially showed a black sword. After tagging packed item draws, the shader reported 34,986 blue pixels for the sword and 3,032 magenta pixels for dropped stone. The test passed with classic and improved transparency.

With Sodium, `terrain` repeated both resizes, resource reload, the Nether round trip, both transparency modes and shutdown with the local BSL and Complementary Reimagined packs. Both submitted 40 camera sections and 651 shadow sections. Ground luminance without a torch, with one in the main hand and with one in the off hand was 18.5 / 27.8 / 28.2 for BSL and 13.6 / 27.0 / 27.0 for Complementary. Pack programs without geometry still report partial support.

## Sodium terrain and shadows

Same Windows PC, Vulkan driver, game, loader and Sodium configuration as the client workloads. Use `scripts/compare.ps1 -World image,terrain` with the local packs described above. At 854×480 the Sodium Sunlight test measured 0.602 at the off-screen caster shadow and 1.050 on the lit ground relative to the vanilla frame, with both classic and improved transparency. Pausing restored 1.000 at the shadow sample and resuming restored 0.602.

With BSL 10.1.10 and Complementary Reimagined r5.10.1 the Sodium client resized to 1100×620 and back, reloaded resources, visited the Nether, returned to the Overworld and shut down. Each pack submitted 40 camera section draws and 657 solid shadow section draws in both transparency modes in this run. Counts vary with loading. Ground luminance without a torch, then with one in the main hand and off hand, was 18.5 / 27.9 / 29.4 for BSL and 13.6 / 27.0 / 27.1 for Complementary. This checks that the pack draws geometry and responds to light. That build lacked block-specific materials and section fade. See [the later checks](#sodium-material-ids-and-fade).

## Not verified

- Validation layers have only been exercised for the runs listed under Vulkan ray query, Pack sky, Pack objects, Compute programs, Custom images and Photon, Rethinking Voxels, and FSR 1 and Voxel RT. The game's improved transparency fails validation by itself and is skipped there.
- Linux, AMD, Intel and non-Vulkan backends.
- Entity, hand, particle and weather programs were only compared with Iris in one scene. The End flash with a pack that does not read its position was not tested.
- Settings screens were not tested by hand. Mods other than Sodium and Iris, running Livermorium effects together with an active Iris pack, long sessions and memory growth were not tested.
- A pack loop that never ends can still hang the GPU.

## BSL stage comparison and Complementary pauses

Windows 11, RTX 5060 Ti, NVIDIA 610.88, Vulkan, Minecraft 26.4.1, 1920×1080, frozen overlook with 376 chunks. Run the profile workload and then speed with `-PrunSuffix=iris-bsl-shaders` using Iris 1.12.5, Sodium 0.9.4 and BSL 10.1.10 selected in the Iris instance. The effect selector in the speed log says Off because Iris owns the shaders. The test samples one Iris frame in 16 with GPU timestamps. Livermorium samples each pass independently in rounds 3 and 4.

| Mean time in ms | Livermorium | Iris |
| --- | ---: | ---: |
| Frame interval | 2.978 | 2.541 |
| Terrain including water, excluding shadows | 0.882 | 0.721 |
| Deferred, composite and final | 1.312 | 1.140 |

Terrain and fullscreen work both contributed to the 0.437 ms gap. Boundaries differ across engines. Iris times whole composite renderers, including their setup. Livermorium counts its transfers separately. The measurements do not isolate a single cause.

In the same profile run, Complementary Reimagined had 12, 12, 1, 2 and 2 intervals of at least 5 ms across five rounds. JFR recorded overlapping GC pauses in 1, 2, 1, 2 and 2 respectively. All five late outliers coincided with GC. This leaves 21 early intervals unexplained. Overlap alone cannot establish how much of the delay came from GC.

For a second run on the same machine, use `runClient -PgpuTest -PworldTest=stalls -PstallProfile`. This selects Complementary after warm-up. Read `complementary-0.csv` through `complementary-3.csv` in the game directory and subtract successive start_ns values. The four five-second rounds recorded 4, 10, 0 and 1 intervals of at least 5 ms. Two mechanisms were visible.

- In round 0, a 13.641 ms interval included 10.307 ms of GC pause during a frame with 12.373 ms in submission. GPU work took 3.793 ms. In round 3, GC occupied 5.177 ms of a 7.630 ms interval.
- In round 1, nine of ten outliers had at least 5 ms of GPU time. Five had at least 5 ms in submission. None overlapped GC. One 7.630 ms interval had 7.806 ms on the GPU and 5.423 ms in submission. CPU and GPU times overlap and must not be added.

These traces distinguish JVM pauses from GPU-bound bursts and submission delays. They cannot attribute a GPU burst to one specific shader or explain every outlier.

## Graphics controls and image kernels

Windows 11, RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan at 854×480. Run the GPU world workloads with the build environment in README.

- `image` compared the left half against vanilla and the right half against Depth with both transparency modes.
- `life` applied Performance and a 60 FPS cap to Sunlight. It checked the effective limit, three window sizes, three resource reloads, dimension changes with Amber and shutdown. The hidden client skipped fullscreen and minimize.
- `terrain` passed with BSL and Complementary Reimagined across resize, resource reload, dimension changes, both transparency modes and shutdown.
- `kernels` ran deferred.csh, composite.csh and final in order. The first wrote an 8×8×8 RGB ramp into RGBA8. The second sampled (1, 0, 0.5) and set green from a separate 2×2×2 R8 file before writing colorimg0. The test checks a 33×33 area beside the crosshair for red, quarter green and half blue.

## Compute programs

Windows 11, RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan at 854×480, hidden client.

- `compute` ran setup, two compute programs and final under Khronos validation with synchronization checks and logged no errors. A workgroup of 64 counted itself through shared memory and barriers, wrote the count to a storage buffer and incremented an R32UI image. The second program wrote two color buffers from those values. The pixels also show that setup ran once and that indices far outside a storage buffer changed nothing visible. The checks repeated at 640×480, back at 854×480 and after a resource reload.
- `kernels`, `life`, `image`, `terrain` and `packs` passed without validation layers. BSL and Complementary still ran. Photon stopped at its raw volume bindings and Rethinking Voxels at its custom images, so no published pack has exercised these programs yet.

Drivers without `VK_EXT_pipeline_robustness`, AMD and Intel GPUs and GPU cost were not tested.

## Custom images and Photon

Windows 11, RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan at 854×480, hidden client.

- `lights` ran Photon 1.4 under Khronos validation with synchronization checks and logged no errors. At night a red torch and a blue lantern stood on white concrete. The ratio of red to blue on the floor beside the torch was 1.10 times the ratio beside the lantern with `COLORED_LIGHTS` off and 3.31 times with it on. The run continued at 1100×620, back at 854×480, after a resource reload and in the Nether, the End and the Overworld, with colored lights on.
- `kernels` also passed under validation. It writes an integer image from a vertex shader, keeps a 2D image from setup, samples raw volumes with repeat, clamp and nearest filtering and uses buffers of their own size.
- On Minecraft 26.4, `lights` and `kernels` passed under validation too.
- `compute`, `features` and `uniforms` passed under validation. `terrain`, `life`, `image`, `sky` and `packs` passed without it.
- With `IS_IRIS` defined, the ground differed from Iris by a mean of 2.35 to 2.59 in BSL and 1.80 to 1.87 in Complementary Reimagined over two runs. The [earlier values](#image) were 2.70 and 2.33.

Photon has not been compared with Iris. At the time of this Photon run, `currentRenderedItemId` still read zero. Lightning, AMD and Intel GPUs and devices without the optional features were not tested. At that point Rethinking Voxels stopped at its geometry shader for shadows.

## Rendered item IDs

On Windows with Minecraft 26.4.1, Vulkan, RTX 5060 Ti and driver 610.88, run the hidden client with `-PgpuTest -PworldTest=features -PrunSuffix=renderid`. At 854×480 the test pack colored 34,986 pixels blue for a held diamond sword (item 31) and 3,078 magenta for dropped stone (item 32). The stone also had to retain entity ID 13. The pig, slime, armor stand, chest and map checks passed. This run used vanilla geometry without Sodium or validation layers.

The `life` run passed at 640×480, 1100×620 and 854×480, including resource reload and shutdown. Both runs used a hidden window, so minimize and fullscreen were skipped. Photon was not retested with these IDs.

## Rethinking Voxels in a world

Windows 11, RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan, hidden 854×480 window, vanilla terrain. Put Rethinking Voxels r0.1-beta9 in `.tmp/packs/rethinking-voxels.zip` and run `runClient -PgpuTest -PworldTest=voxels` with the README build environment and the default pack settings. The tested ZIP had SHA-256 `a8cd9d4338c7d3d1fffecc4525348a31ea3d219ef31382c51d5ddc3b4b0114e1`.

The client ran 22 passes. The day shot showed tree shadows and water reflections. At night the red-to-blue ratio on white concrete beside the redstone torch was 2.96 times the ratio beside the soul lantern. The test requires a ratio above 1.5 and a nonempty shadow caster list. The pack stayed active at 1100×620, back at 854×480, after resource reload and through the Nether, End and Overworld. The loader confirmed the Khronos device layer. Synchronization validation was enabled and no Vulkan validation errors were reported through shutdown.

Support remains partial. The client listed the Distant Horizons programs, glowing entities and lines as unsupported. It also reported zero values for some camera and object uniforms, including `currentRenderedItemId` outside tagged geometry. These checks do not measure parity with Iris. Sodium, other GPU vendors and Minecraft 26.4 were not tested in this run.

## FSR 1 and Voxel RT

Windows 11, RTX 5060 Ti, driver 610.88, Vulkan, hidden client starting at 854×480.

- `fsr` measured world widths of 568, 502 and 426 pixels for Quality, Balanced and Performance and 854 with FSR off. Performance stayed active at 1100×620 and after a resource reload.
- `rays` compared Sunlight with and without Voxel RT. Beside a full stone block, the green channel of a ground pixel that the shadow map left lit fell from 60 to 44. Beside a slab, a pixel that only a full block would shade stayed within one step. The scene's effect took 0.18 ms of GPU time without Voxel RT and 0.24 ms with it, one reading each. Voxel RT and FSR 1 Quality also ran together through a resize and reload.
- With Sodium 0.9.4, `rays` passed with the same change from 60 to 44.
- `kernels` checks raw 2D textures and buffers with fixed and relative sizes.
- On 26.4.1, `rays`, `fsr`, `kernels`, `image`, `life` and the pixel readback passed under Khronos validation with synchronization checks. The loader log confirmed the layer and no errors were reported. `image` skipped improved transparency there and passed with it in a run without layers. `packs`, `terrain` and `voxels` passed without layers.
- On 26.4, `rays`, `fsr`, `kernels` and `life` passed without layers.

At odd window widths the game itself draws a faint vertical seam in the sky when the camera faces due south. FSR 1 therefore uses even sizes.

FSR 1 was not compared with other upscalers, and its effect on frame rate was not measured. Voxel RT does not use hardware ray tracing. Minimize and fullscreen, Linux, AMD and Intel were not tested in these runs. Neither were the new buttons by hand.

## Ray traced effect

Windows 11, RTX 5060 Ti, driver 610.88, Vulkan, hidden client starting at 854×480.

- `rtx` checks the shadows of a slab and a full block, the removal of a block, the shadow of a pig, how it goes with the pig, a pig behind the camera and the player's own body in a wall of iron, a resize to 1100×620, a resource reload, FSR 1 Quality and the Nether, End and Overworld. It then checks the zoom key and the GPU overlay. It passed on 26.4.1 and 26.4.
- On 26.4.1, `rtx` and `life` passed under Khronos validation with synchronization checks and no errors were reported. The loader log confirmed the layer in the `rtx` run.
- With Sodium 0.9.4, RTX is refused with a reason and the game's own image stays.
- `rtxlook` drew 13 views at 1920×1080 and 12 chunks. The whole effect took 3.6 to 6.8 ms of GPU time, one reading per view. Tracing and filtering took 1.9 to 4.6 ms of it, reflections 0.1 to 0.8 ms. The slowest view was a jungle with 822 sections.
- `rtxload` at 1920×1080 and 16 chunks measured 5.3 ms with 512 sections. Their ray data took 45 MB. Video memory in use on the whole card was 2759 MiB with effects off, 2815 MiB with Sunlight and 3346 MiB with RTX, one reading each. RTX therefore added about 590 MiB.
- `image`, `rays`, `features`, `fsr` and `lights` passed again without layers.
- In the same `rtxload` run, 150 cows in view (9,000 faces) raised the whole effect from about 5.1 to 5.8 ms and tracing from about 3.0 to 3.5 ms, four readings each.
- After mobs joined the ray scene, `rtx` passed again on 26.4.1, on 26.4 and under Khronos synchronization checks without errors. `cast`, `features`, `taa`, `motion`, `pack`, `lights`, `items`, `terrain` and `life` passed on 26.4.1.

Shadows of fast mobs trail for a few frames. Multiplayer with many skins was not tested. The pictures were judged by eye from still images. Noise and ghosting in motion, long sessions, 1440p and 4K, Linux, AMD, Intel and older RTX cards were not tested. The overlay was only tested with an NVIDIA driver. The F7 and C keys were driven by the test, not pressed by hand.

## Livermorium shader pack

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan.

`-PworldTest=packspeed` uses the view of the `speed` test at 1920×1080 and 8 chunks, without other mods, upscaling or generated frames. Each profile ran twice for five seconds, alternating with the others. The GPU column is one reading per profile.

| Profile | Mean, ms | 99% of frames within, ms | GPU, ms |
| --- | ---: | ---: | ---: |
| Off | 0.42 / 0.42 | 0.76 / 0.79 | |
| Low | 2.19 / 2.19 | 3.09 / 3.85 | 1.63 |
| Medium | 2.22 / 2.24 | 2.70 / 2.77 | 2.34 |
| High (default) | 2.42 / 2.41 | 2.99 / 3.01 | 2.40 |
| Ultra | 2.68 / 2.71 | 3.54 / 3.43 | 2.46 |

The goal of 6.9 ms holds with room to spare in this scene. Low is barely faster than High here. Budgets leave room for slower cards and heavier views:

| Pass at High | Budget, ms | Measured, ms |
| --- | ---: | ---: |
| `shadow` | 0.8 | 0.28 |
| `shadowcomp` | 0.1 | 0.04 |
| `gbuffers_terrain` | 0.8 | 0.34 |
| `prepare`, `prepare1` | 0.8 | 0.50 |
| `deferred`, `deferred1` | 0.6 | 0.33 |
| `composite`, `composite1` | 0.8 | 0.28 |
| `composite2`, `final` | 0.6 | 0.43 |
| Clears, copies and the rest | 0.5 | 0.43 |

- `-PworldTest=pack` compares lit and shaded floor in every profile, the tint below red glass, green, blue and warm lamps, a resize to 1100×620, a resource reload and shutdown with the pack active. It passed on 26.4.1 and 26.4, and on 26.4.1 with Sodium 0.9.4.
- The same test ran under the [Khronos synchronization checks](#vulkan-ray-query) without errors.
- JVM tests compile the pack for every dimension and profile.
- RTX now shares the pack's sky, clouds and exposure. Its tests and those of every other effect passed again.

Pictures were judged by eye from still images. Long sessions, 1440p, 4K, Linux, AMD, Intel and weaker cards were not tested, nor were performance with Sodium or many players on screen.

## HDR output

Both game presentation paths are limited to SDR in the versions checked. Livermorium keeps the game's surface and leaves HDR unavailable. Higher precision inside a shader pack cannot recover highlights after conversion to the 8-bit main target.

On Windows 11, RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, Identity, 854×480 and eight chunks, run the following in the [build environment](../README.md#build).

```powershell
.\gradlew.bat --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=hdr -PrunSuffix=vulkan
.\gradlew.bat --project-cache-dir .tmp/project runClient -PgpuTest -PworldTest=hdr -PrunSuffix=dxgi
```

| Output | Live `windowSurface().isDXGI` | Main color | PNG with and without HUD | Changed RGB pixels in central 17×17 |
| --- | --- | --- | --- | ---: |
| Vulkan | false | RGBA8_UNORM | 8-bit RGBA | 62 |
| Direct3D 12 via DXGI | true | RGBA8_UNORM | 8-bit RGBA | 62 |

The two runs use separate test directories. Compare `.tmp/shots/hdr-vulkan-hud.png` with `hdr-vulkan-world.png` and the corresponding `hdr-dxgi-*.png` files. The crosshair is already in the captured image. The probe reads the PNG header and calls the game's screenshot API on the main target. It does not measure monitor luminance, OS tone mapping or the physical signal.

Surface constraints come from inspecting the local 26.4 and 26.4.1 client classes with `javap -c -p`. Only 26.4.1 was run for this check.

- `VulkanGpuSurface.pickSwapchainSurfaceFormat` accepts [Vulkan formats](https://docs.vulkan.org/refpages/latest/refpages/source/VkFormat.html) 37 and 44 (RGBA8 and BGRA8 UNORM) in [color space](https://docs.vulkan.org/refpages/latest/refpages/source/VkColorSpaceKHR.html) 0 (sRGB nonlinear). Swapchain creation also specifies 0.
- `D3D12GpuSurface.configure` uses [DXGI format](https://learn.microsoft.com/en-us/windows/win32/api/dxgiformat/ne-dxgiformat-dxgi_format) 28 (RGBA8 UNORM) for the swapchain and shared resources, with Vulkan format 37 for the imported images. Neither [Windows HDR output option](https://learn.microsoft.com/en-us/windows/win32/direct3darticles/high-dynamic-range) is selected.
- `Minecraft.renderFrame` blits the main color view to the surface. `Screenshot.takeScreenshot` reads the target into a buffer and writes pixels through `NativeImage`. Revisit HDR only when scene precision, surface color space, HUD brightness and screenshot conversion can be handled together.

## Terrain motion

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, eight chunks. Run `-PgpuTest -PworldTest=motion`, and add `-PrunSuffix=sodium` for Sodium 0.9.4. The test reads back the world and the motion image of consecutive frames around one camera change. It moves the earlier frame along the vectors and reports the mean difference of the green channel out of 255 over known pixels. The other columns use no motion and the same vectors with X, Y or both flipped.

| Identity, no other mods | Correct | None | X flipped | Y flipped | Both flipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| Turn by 1.5° | 1.65 | 9.40 | 12.02 | 6.52 | 11.96 |
| Tilt by 1.5° | 1.62 | 12.27 | 5.73 | 16.29 | 16.12 |
| Move by 0.44 blocks and turn | 4.82 | 15.47 | 13.09 | 17.72 | 19.33 |

Improved transparency and a pack with its own terrain program gave the same order, with and without Sodium. The remaining difference comes from filtering and newly exposed pixels. Every other frame was exactly zero.

- The first frame after a jump of 40 blocks, a resize, an effect reload and a turn while paused had no history and zero motion. The next one had both.
- The image followed a resize to 1100×620, a resource reload and FSR 1 Quality. The client shut down with it active.
- With Identity, the lower half of the picture was identical with the motion image on and off.
- The pass took 0.016 ms at 1100×620 in one reading, without the depth copy.
- A run with `-PrunSuffix=val` and the [Khronos synchronization checks](#vulkan-ray-query) reported no errors. It skips improved transparency, which fails validation in the game itself.

The figures predate [object motion](#object-motion), which adds more known pixels to the comparison. Not checked: view bobbing, nausea, AMD, Intel, Linux and packs other than the small test pack.

## Object motion

Same system and command as [Terrain motion](#terrain-motion), which now also has an armor stand with a chestplate and a sword, and a chest. All of them, and more than 99.9% of the picture, had known motion with Identity. A still scene gave exactly zero.

The test then moves a pig by 0.19 blocks and turns it by 4° while the camera stays still. Over the pig, the mean difference from the last frame out of 255 was:

| Setup | Correct | None | X flipped | Y flipped | Both flipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| Identity | 3.16 | 21.44 | 17.91 | 24.25 | 25.20 |
| Identity with Sodium 0.9.4 | 3.10 | 21.48 | 17.92 | 24.24 | 25.23 |
| Pack with its own terrain | 3.13 | 21.25 | 16.28 | 24.63 | 24.84 |

The pass took 0.012 ms in one reading with this small scene. The test also passed on Minecraft 26.4 and under the [Khronos synchronization checks](#vulkan-ray-query) without errors. The CPU cost with crowds was not measured, and walking animations were not compared separately.

## Temporal antialiasing

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, eight chunks. Run `-PgpuTest -PworldTest=taa`. Differences are means of the green channel out of 255 and the share of pixels that differ by more than 24, compared with the settled TAA image of the same view.

| Identity | No other mods | Sodium 0.9.4 |
| --- | ---: | ---: |
| Smoothed pixels on a black and white border, off / on | 6 / 229 | 12 / 229 |
| No antialiasing | 0.93, 0.55% | 1.27, 0.60% |
| Next frame of a still view | 0.12, 0.01% | 0.13, 0.01% |
| While turning by 0.7° a frame | 0.78, 0.18% | 0.96, 0.19% |
| While walking 0.05 blocks a frame | 0.86, 0.21% | 1.02, 0.21% |
| Eight frames after a pig left | 0.45, 0.04% | 0.52, 0.04% |

- The pass took 0.03 ms, or 0.10 ms in one slower reading. The motion image it needs adds about 0.03 ms.
- Sunlight and the Livermorium pack, a resize to 1100×620, a resource reload, FSR 1 Quality, split view, pausing and shutdown with TAA active passed. A ZIP pack never got it.
- A sword in the hand stayed sharp while turning with the Livermorium pack, judged by eye.
- A run under the [Khronos synchronization checks](#vulkan-ray-query) reported no errors. The `motion`, `smaa` and `fsr` tests passed again.

Not checked: view bobbing, crowds, heavy rain and particles, long play, 4K, AMD, Intel and Linux. Swaying plants and water waves have no motion of their own, so they can look softer.

## Moving blocks, particles and water

Same system as [Object motion](#object-motion). Run `-PgpuTest -PworldTest=moving`. Ticks are frozen. The test moves one thing for one frame and compares the motion at its middle with the path computed from world positions, in pixels.

| Moved | Motion | Expected, whole pixels |
| --- | ---: | ---: |
| Falling block | 11.9, 15.9 | 12, 16 |
| Block pushed by a piston | 13.5, 0.0 | 14, 0 |
| Flame | 13.3, −10.1 | 14, −10 |
| Campfire smoke, see-through | 13.3, −10.1 | 14, −10 |
| Water while the camera moves | −11.6, 4.5 | −11, 5 |

Exactly one frame moved each time, and the whole picture had known motion. The test also passed on Minecraft 26.4, with Sodium 0.9.4 and under the [Khronos synchronization checks](#vulkan-ray-query) without errors. Water and glass drawn by a pack now count as known in the `motion` test.

Not checked: heavy rain, thousands of particles and the CPU time they take, moving see-through blocks, and water with improved transparency, which has the motion of its background.

## World color before the HUD

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, eight chunks, Sunlight Performance at a 60 FPS limit. Run `runClient -PgpuTest -PworldTest=life -PrunSuffix=hud050` with the Gradle wrapper. The test reads back two distinct textures from the same frame and counts pixels that differ in RGB.

With the HUD visible, 262,549 pixels differed at 640×480, 578,326 at 1100×620 and 344,547 at 854×480. With the HUD hidden at 854×480, zero pixels differed. After three resource reloads with the HUD visible, the counts were 340,350, 339,651 and 337,264. Counts vary with GUI content. The hidden client completed dimension changes and shutdown. Minimize and fullscreen were skipped.

### HUD composition

With the same hardware and settings, run `runClient -PgpuTest -PworldTest=life -PrunSuffix=hudlayer`. Read back the world, native composite and GUI drawn over both transparent black and white. Reconstruct RGB on the CPU using the [two backgrounds](architecture.md#world-color-before-the-hud) and compare every pixel against the native composite. The test allows two steps per 8-bit channel for rounding.

The largest observed difference was one step at 640×480, 1100×620 and 854×480, after closing settings and after each of three resource reloads. With the HUD hidden, the transparent target was all zero, the white target stayed white and RGB matched exactly. The blurred settings screen returned no HUD layer. The client completed dimension changes and shutdown. This checks reconstruction on the current frame only. It does not measure the cost of continuous capture or test generated frames.

The same checks passed again together with low latency pacing and dynamic resolution, once without Reflex and once each with Vulkan and DXGI presentation. The largest difference stayed at one step. The run without Reflex used the Khronos validation layer with the [two synchronization variables](#blocks-overlaps-and-moved-instances), which reported no errors or hazards. Minimize, fullscreen, and AMD and Intel GPUs were not tested.

## Vulkan and DXGI presentation

Windows 11 26H2, Core i5-12400F, GeForce RTX 5060 Ti, driver 610.88, Minecraft 26.4.1, Fabric Loader 0.20.1, JDK 25. Both clients render with Vulkan. The DXGI path uses the game's Direct3D 12 output. The test checks `windowSurface().isDXGI` before and after every sample.

Run `runClient -PgpuTest -PworldTest=present -PrunSuffix=vulkan` and repeat with `-PrunSuffix=dxgi`. Then reverse the order. Save the CSV files from `.tmp/gpu-run-present-*/` between pairs because each launch reuses the same names. Each client creates a seed 42 world at eight chunks, freezes the pack scene and uses the built-in Livermorium effect. The window stays hidden, with VSync, Reflex and the frame limiter off. At each resolution allow three seconds after resize, then take three consecutive five-second samples.

The two FPS columns give the median render rate of each launch. The other columns take the median of the six sample statistics in milliseconds. Frame intervals run between render starts. GPU timestamps bracket rendering before submission. CPU time inside `GpuSurface.present()` includes any waits there. These measurements do not isolate the GPU copy or measure display latency.

| Output | Resolution | FPS, first pair | FPS, reverse pair | Frame p50 | Frame p95 | GPU p50 | Present CPU p50 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Vulkan | 1920×1080 | 310.5 | 335.6 | 2.398 | 4.405 | 2.319 | 0.046 |
| DXGI | 1920×1080 | 374.6 | 440.6 | 2.331 | 3.019 | 2.241 | 0.197 |
| Vulkan | 3840×2160 | 149.6 | 129.3 | 7.363 | 9.120 | 7.315 | 0.061 |
| DXGI | 3840×2160 | 124.0 | 166.0 | 7.053 | 7.746 | 7.035 | 0.318 |

Vulkan spent less CPU time in present at both resolutions. DXGI had higher throughput in both 1080p pairs. At 4K the order reversed between pairs, and GPU render times varied too. Keep the game's output selection unchanged. These runs used no generated frames and cannot establish how a frame generation plugin would affect either path.

## Reflex latency

Windows 11, Core i5-12400F, GeForce RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 with Vulkan presentation, Java 25, hidden client, nothing else on the GPU. Run `runClient -PgpuTest -PworldTest=latency -PrunSuffix=vulkan`. A test thread waits for the game's own submission counter and notes when the GPU finishes each frame. The value is the time from the input poll to that moment. It leaves out the mouse, the display and the presentation queue, so it is not click-to-photon latency. Each mode ran three times for 1.8 seconds, in turns. The table shows the middle of the three medians, with the frame rate in brackets.

| Scene | Off | On | Boost |
| --- | --- | --- | --- |
| GPU limit: Livermorium pack, 3840×2160 | 11.84 ms (167) | 9.08 ms (171) | 9.17 ms (166) |
| CPU limit: no effect, 640×480 | 0.44 ms (3387) | 0.43 ms (3266) | 0.43 ms (3293) |
| 60 FPS limit: Livermorium pack, 1920×1080 | 3.47 ms (60) | 3.55 ms (60) | 3.39 ms (60) |
| VSync at 144 Hz: Livermorium pack, 1920×1080 | 3.22 ms (144) | 3.22 ms (144) | 3.20 ms (144) |

- Reflex removes about 2.7 ms, or 23%, where the GPU is the limit. Nothing waits for the GPU in the other scenes, so there is nothing to remove. NVIDIA documents the same pattern. VSync can still queue finished frames for the display, which this test cannot see.
- Boost was not faster than On here. At 60 FPS it was about 0.1 ms faster.
- The driver's own reports name the wrong frame for GPU times. They were one frame late at first, and each swapchain made in the middle of a frame could add another. Real latency stayed the same with a shift of 1 to 17 frames, so pacing is not affected. The test does not use those fields.

`-PworldTest=reflex` switches between the modes, resizes in each one and reloads resources. It then sets the allowed wait to zero, which stands for frames slower than 100 ms. Pacing continued through 54 such frames and recovered. Before this change one such frame disabled it until a restart. The same test and `life` passed with Vulkan and DXGI presentation. The Vulkan runs used the Khronos validation layer with the [two synchronization variables](#blocks-overlaps-and-moved-instances) and reported nothing. With DXGI the button is disabled and no frame is paced.

Minimize, fullscreen, variable refresh displays, other NVIDIA cards, and AMD and Intel GPUs were not tested.

## Vulkan low latency

Windows 11, Core i5-12400F, GeForce RTX 5060 Ti, driver 610.88, Minecraft 26.4.1 Vulkan, Java 25, hidden client, eight chunks, Sunlight Performance with a 60 FPS limit. Run the Gradle wrapper with `runClient -PgpuTest -PworldTest=life -PrunSuffix=vulkan` and repeat with `-PrunSuffix=dxgi`. The test checks the actual surface type and counts successful or suboptimal presents with pacing. The Vulkan run used `VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation` and `VK_LOADER_DEBUG=layer` with the local layer directory in `VK_LAYER_PATH`.

- Vulkan presentation passed at 640×480, 1100×620 and 854×480. The paced present count rose from 645 to 675 to 704. No complete driver reports were available at those early checks. After each of three reloads, all 64 sampled reports had ordered simulation, input, render submission and presentation markers with IDs belonging to the live swapchain. The loader confirmed the Khronos device layer. No Vulkan validation errors were logged. The loader separately reported a missing Epic overlay manifest.
- DXGI presentation stayed inactive for low latency, with zero paced presents and zero reports through all six checks. Both clients completed dimension changes and shutdown. The Vulkan log recorded the final detach after 1,901 paced presents on the last swapchain.

This checks [the low latency integration](nvidia-rtx.md#vulkan-low-latency). [Latency](#reflex-latency) is measured separately.

## Dynamic resolution

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, eight chunks, DLSS SDK 310.9.16. Run `runClient -PgpuTest -PworldTest=dynamic` with the Gradle wrapper and the timing overlay off. The test uses Amber and, when present, `.tmp/packs/complementary-reimagined.zip` (SHA-256 prefix `f40440916515`). The workload checks depend on the GPU. A faster card may have no reason to step down at 4K.

| Pack and settings | Output size | Observed world widths in pixels |
| --- | --- | --- |
| Amber, FSR 1 Performance, 30 FPS target | 854×480 | 426 → 502 → 568 |
| Amber, DLSS Performance, 30 FPS target | 854×480 | 428 → 494 → 568 |
| Amber, FSR 1 Performance, target off | 854×480 | 426 throughout |
| Complementary Reimagined, FSR 1 Quality, 240 FPS target | 3840×2160 | 2560 → 2258 |
| Same pack and target after resize | 854×480 | 502 → 568 |

The active runs lasted six seconds per row and the fixed control lasted three. Both Amber runs preserved the saved preset. Complementary reported partial geometry support. Reload, opening the graphics menu and shutdown passed. These tests verify the direction of the response to GPU load. They do not measure sustained displayed FPS or the cost of switching presets.

After merging the low latency work, a second run gave the same widths, and the FSR 1 and DLSS tests passed again. Another run added `-PrunSuffix=val` and the Khronos validation layer with the [two synchronization variables](#blocks-overlaps-and-moved-instances). It reported nothing in Livermorium's own commands. It did report two write-after-write hazards on `nv.ngx.dlss.resource` images, where NVIDIA's library changes the layout of its own image and then clears it. The image showed no visible fault. AMD and Intel GPUs were not tested.

## AMD FSR 3.1

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, FSR SDK 2.4.0, FSR 3.1.6. Set up [both SDKs](../README.md#build-with-dlss-and-fsr-31) and run `runClient -PgpuTest -PworldTest=<test>` with the Gradle wrapper. Without the DLSS SDK, DLSS is left out of the comparison.

`fsr3` compares a still view at 854×480 with the same view at full size after 80 frames of TAA. The numbers are the mean difference of the green channel in steps of 255, so lower is better. Turning and walking compare a frame in motion with the same mode at rest.

| Mode | World width | From full size | Turning | Walking |
| --- | --- | --- | --- | --- |
| FSR 3.1 native | 854 | 0.69 | 0.93 | 0.97 |
| FSR 3.1 Quality | 568 | 0.89 | 1.12 | 1.09 |
| FSR 3.1 Balanced | 502 | 1.07 | 1.13 | 1.09 |
| FSR 3.1 Performance | 426 | 1.37 | 1.17 | 1.06 |
| DLAA | 854 | 0.39 | 0.53 | 0.71 |
| DLSS Quality | 568 | 0.65 | 0.59 | 0.73 |
| DLSS Balanced | 494 | 0.79 | 0.62 | 0.76 |
| DLSS Performance | 428 | 0.87 | 0.59 | 0.67 |
| TAA and FSR 1 Quality | 568 | 1.75 | 1.48 | 1.68 |
| TAA and FSR 1 Balanced | 502 | 1.95 | 1.51 | 1.58 |
| TAA and FSR 1 Performance | 426 | 2.30 | 1.49 | 1.56 |

FSR 3.1 is about twice as close to the full-size image as TAA with FSR 1, and DLSS is closer still. In the screenshots, FSR leaves slightly rough edges where DLSS draws smooth ones. TAA makes the full-size image, which may favor TAA.

The signs were checked by reversing them. A reversed camera offset raised Quality from 0.90 to at least 1.41, and reversed motion raised walking from about 1.1 to 3.0. Automatic exposure changed the results by less than 0.03.

`fsr3time` measures GPU time with the motion pass, while nothing else uses the GPU. Each value is one reading in milliseconds.

| Mode | 1920×1080 | 3840×2160 |
| --- | --- | --- |
| FSR 3.1 native | 0.90 | 2.63 |
| FSR 3.1 Quality | 0.55 | 2.05 |
| FSR 3.1 Balanced | 0.52 | 1.89 |
| FSR 3.1 Performance | 0.48 | 1.76 |
| DLAA | 1.07 | 3.01 |
| DLSS Quality | 1.06 | 3.88 |
| DLSS Balanced | 1.13 | 4.08 |
| DLSS Performance | 1.31 | 5.12 |
| TAA, FSR 1 Quality and sharpening | 0.19 | 0.80 |

These are the costs of upscaling alone, not of the whole frame. FSR reported 75 MiB of GPU memory for Quality at 1920×1080 and 293 MiB at 3840×2160. Its first start took 85 ms in this run and later ones 7 to 15 ms. Before the driver had cached the programs, an earlier run took 1.3 seconds.

`fsr3effects` runs FSR 3.1 native and Quality with Sunlight, the Livermorium pack, RTX and Amber. It then passes six resizes, a resource reload, sharpening, split view, a pause and shutdown with FSR active. All of it passed.

With the Khronos validation layer and the [two synchronization variables](#blocks-overlaps-and-moved-instances), `fsr3effects` reported nothing. `fsr3` reported one hazard inside NVIDIA's own DLSS images, which is [already known](#dynamic-resolution). The storage format warnings of AMD's issue 220 did not appear. The DLSS, DLSS with ZIP packs, dynamic resolution and FSR 1 tests passed again after the shared code moved.

The included library was checked afterwards. The client unpacked it in 61 ms, outside the render thread, and started it from there. With two broken files named by `-Dlivermorium.fsr`, the log gave the reason and the world went on without FSR. `dynamic` raised FSR Performance from 426 to 502 and 568 pixels toward 30 FPS. Screenshots show the menu with Identity and Amber. `fsr3effects` and `dynamic` ran with the validation layer, which again reported only NVIDIA's own images.

Not tested: AMD and Intel GPUs, particles and moving mobs under FSR 3.1, packs other than Amber, minimize and fullscreen.

## NVIDIA DLSS

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, eight chunks, DLSS SDK 310.9.16. Set up the [SDK](../README.md#build-with-dlss-and-fsr-31) and run `-PgpuTest -PworldTest=dlss`. Differences are measured as for [TAA](#temporal-antialiasing), against the settled full-size TAA image of the same view with Identity.

| Identity | World width | No other mods | Sodium 0.9.4 |
| --- | ---: | ---: | ---: |
| DLAA | 854 | 0.40, 0.03% | 0.53, 0.04% |
| Quality | 568 | 0.66, 0.05% | 0.89, 0.09% |
| Balanced | 494 | 0.80, 0.07% | 1.09, 0.14% |
| Performance | 428 | 0.87, 0.15% | 1.38, 0.30% |
| Performance, turning by 0.7° a frame | 428 | 0.64, 0.10% | 0.87, 0.21% |
| Performance, walking 0.05 blocks a frame | 428 | 0.67, 0.15% | 0.81, 0.18% |

The last two rows compare with a still DLSS image instead. For scale, the same view was 0.99 away without antialiasing and 2.52 with FSR 1 Performance.

- DLSS took 0.42 to 0.69 ms of GPU time at this window size. What it saves was not measured.
- With the signs of the camera offset flipped, Performance was 1.73 to 2.60 away instead of 0.99, measured before the final mipmap bias.
- Starting NGX stopped the game for 1.05 s once.
- Sunlight, the Livermorium pack and RTX ran with DLAA and Quality. Six window sizes in a row, a resource reload, RCAS, split view, pausing and leaving while DLSS runs passed. One of these resizes used to turn DLSS off.
- A run under the [Khronos synchronization checks](#vulkan-ray-query) reported no errors. Minecraft 26.4 passed with the same results.
- The library came from the mod itself. The client unpacked it on the first start and reused it later. With a broken `nvngx_dlss.dll` from the player, and in a build without DLSS, the saved choice was ignored, the world kept its full size and the menu gave the reason.
- A test checks that the JAR has the library only together with its license and notices. Minecraft 26.4.1 also started twice with the finished JAR in its `mods` folder. Unpacking took 290 ms the first time.
- The Livermorium pack measures its exposure from a mipmap. That level now follows the image size, because smaller worlds came out darker.

Not checked: 1440p and 4K, other RTX cards, older drivers, AMD and Intel, HDR together with DLSS, view bobbing, long play and crowds. DLSS only runs on Windows.

### Heavy pack frame rates

Photon and Rethinking Voxels exercise compute shaders, volume textures and colored lighting. They are two demanding test cases, not a ranking of all packs. Use the [DLSS build environment](../README.md#build-with-dlss-and-fsr-31) and run `runClient -PgpuTest -PworldTest=heavy` with the Gradle wrapper. The client expects these local files under `.tmp/packs/`.

| Pack | ZIP | SHA-256 |
| --- | --- | --- |
| Photon 1.4 | `photon-shader.zip` | `da0929b38f5fd99befaaa8cd141cbf60e1fad05b92d916d0eeeee7c79f86c0fd` |
| Rethinking Voxels r0.1-beta9 | `rethinking-voxels.zip` | `a8cd9d4338c7d3d1fffecc4525348a31ea3d219ef31382c51d5ddc3b4b0114e1` |

Run with the code in `59fdca1` on Windows 11, Core i5-12400F, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, Java 25 and the bundled DLSS library. The hidden client used vanilla terrain, default pack settings, eight chunks and 376 loaded chunks. The frozen view used seed 42 at (1500.5, 130, −1500.5), yaw 0°, pitch 20°, clear weather and time 6000. Output was 1920×1080 with VSync, frame limiting, Frame timing and frame generation off.

After a warm-up, measure each configuration for five seconds following a GC request and 2.5 seconds to settle. Round two reverses the row order. FPS is 1000 divided by the mean interval in milliseconds between render frames. The p99 columns give the 99th percentile of those intervals.

| Pack | Mode | Input width | FPS 1 | FPS 2 | p99 ms 1 | p99 ms 2 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Photon | Native | 1920 | 302.06 | 316.31 | 3.982 | 3.437 |
| Photon | DLSS Quality | 1280 | 303.40 | 324.91 | 4.377 | 3.380 |
| Rethinking Voxels | Native | 1920 | 155.62 | 157.42 | 10.065 | 8.371 |
| Rethinking Voxels | DLSS Quality | 1280 | 187.91 | 188.00 | 6.128 | 6.216 |

Rethinking Voxels gained about 20% in mean FPS across the two rounds and reduced p99 in both. For Photon, the difference between rounds exceeded the gain within each round. Photon used 29 passes at native resolution and 28 with DLSS replacing pack antialiasing. Rethinking Voxels used 22 in both modes. These short runs measure the whole configuration and cannot isolate resolution alone.

Both packs reported partial support. Photon lacked several sky, terrain and shadow programs. Rethinking Voxels lacked Distant Horizons geometry, glowing entities and lines, and read zero for some camera and object uniforms. The checks confirm active passes and shadow casters. They do not establish visual parity with Iris, input latency or performance in motion.

### DLSS with ZIP packs

Windows 11, RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, eight chunks, DLSS SDK 310.9.16. Run `runClient -PgpuTest -PworldTest=dlsszip` with the Gradle wrapper. Amber is built locally. Optional inputs in `.tmp/packs/` were `bsl-shaders.zip` and `complementary-reimagined.zip` (SHA-256 prefixes `4a4d282e0adb` and `f40440916515`). Both external packs reported partial geometry support.

The camera faces trees, water and stained glass at low sun. Compare each mode with the same pack at native resolution with upscaling off. Both difference columns give the mean absolute green-channel change out of 255. The second compares two readbacks with the camera still. GPU time is one sample of the DLSS pass alone. These measurements do not establish a frame rate gain.

| Pack | Mode | Input width | Native difference | Still difference | DLSS ms |
| --- | --- | ---: | ---: | ---: | ---: |
| Amber | DLAA | 854 | 1.49 | 0.05 | 0.47 |
| Amber | Quality | 568 | 1.94 | 0.07 | 0.47 |
| Amber | Balanced | 494 | 2.18 | 0.07 | 0.47 |
| Amber | Performance | 428 | 2.37 | 0.20 | 0.34 |
| BSL | DLAA | 854 | 1.03 | 0.11 | 0.48 |
| BSL | Quality | 568 | 1.16 | 0.12 | 0.47 |
| Complementary Reimagined | DLAA | 854 | 1.72 | 0.08 | 0.47 |
| Complementary Reimagined | Quality | 568 | 2.36 | 0.19 | 0.47 |

Each pack returned to native resolution when switched off. Complementary Reimagined with Quality kept a 666-pixel input width after resizing to 1000×560 and reloading resources. In a separate build without the SDK (`-PrunSuffix=nosdk`), Amber stayed at native width for all four saved modes, including 1000 pixels after resize and reload. Both clients shut down with a ZIP selected. Moving-camera artifacts and custom pack antialiasing schemes were not assessed.

## Code review

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan. The first review of the whole project found faults that a pack could trigger. Each has a test that failed before the fix.

- A sum of 2000 terms in one shader expression ended the game process, because the shader compiler ran out of stack. A custom uniform of 200,000 terms did the same in the planner.
- A profile that included itself many times kept the planner busy for more than 40 seconds.
- A pack with a broken image left everything created before it on the GPU. Eight attempts with 4096×4096 shadow maps kept 1.5 GiB. Now they keep nothing.
- A repeated texture property created every image and used the first. The last one counts now.

BSL, both Complementary packs, Photon and Rethinking Voxels still load, and their scenes match the earlier run.

The large files were split afterwards. The planner wrote byte-identical output for 240 plans before and after: the built-in effects and the local packs in three dimensions and four quality levels. The only intended change is that compute programs can read the block atlas, the lightmap and flat normals like fullscreen programs do. They read black before. No test covers that. On 26.4 at 1920×1080, `packspeed` ran twice before and twice after. Median frame times of the Livermorium pack stayed within 1% in every profile, for example 2.41–2.46 ms before and after with Ultra.

World tests passed on 26.4.1, with `terrain`, `packs` and `features` repeated under Sodium 0.9.4. `rtx`, `features` and `taa` passed on 26.4. `rtx`, `features`, `taa` and `pack` ran under Khronos validation with synchronization checks and no messages. The local packs were not run on 26.4. The basic `-PgpuTest` run failed once while other clients were running, because an effect had not reloaded in time, and passed twice alone.

## XeGTAO

Windows 11, GeForce RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, eight chunks, texture filtering off, no Sodium. Run `-PgpuTest -PworldTest=gtao -PrunSuffix=val` with the [Khronos synchronization checks](#vulkan-ray-query). The loader confirmed the device layer. Compare `.tmp/shots/gtao-val-ao-false.png`, `gtao-val-ao-true.png` and `gtao-val-control.png` in that order.

With Identity, the mean brightness drop over 25 floor samples was 34.62 out of 255 at 0.12 blocks from the wall and 0.40 at 2.2 blocks. The initial two-frame comparison failed an exact sky match. With the effect off before and after the test, sky channels varied by up to three levels across the top 20 rows. Every intermediate value with XeGTAO on stayed within that pixel's control range.

The horizon pass took 0.0766 ms and filtering with blending took 0.0113 ms in one reading. The client resized to 1100×620, reloaded resources, skipped both passes for Amber even with the setting forced on, and shut down with XeGTAO active in Sunlight. No validation errors or synchronization hazards were reported. The test sets preferences directly. Motion, other GPUs and higher resolutions remain untested.

## SMAA 1x

Windows 11, RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, texture filtering off, no Sodium. Run `-PgpuTest -PworldTest=smaa`. Compare `.tmp/shots/smaa-world-false.png` and `smaa-world-true.png` for Identity at 854×480. The High preset took 0.0074 ms for edges, 0.0141 ms for weights and 0.0157 ms for blending including the copy back. These are single GPU readings with RCAS off.

At 1100×620 the black and white diagonal produced 458 intermediate blue-channel values (2–253) in the left third with SMAA and zero without it. See `smaa-diagonal-false.png` and `smaa-diagonal-true.png` in the same directory. The test also exercised 50% RCAS, resize, resource reload and bypassing SMAA with FSR 1 Quality. It sets preferences directly.

A second run with `-PrunSuffix=val` and the [Khronos synchronization checks](#vulkan-ray-query) repeated the diagonal counts and shut down with SMAA active. The loader confirmed the device layer. No validation errors or synchronization hazards were reported.

## Standalone RCAS

Windows 11, RTX 5060 Ti, NVIDIA 610.88, Minecraft 26.4.1 Vulkan, 854×480, texture filtering off, no Sodium. Run the GPU client with `-PgpuTest -PworldTest=fsr -PrunSuffix=rcas`. Compare `.tmp/shots/fsr-rcas-rcas-{0,50,100}.png` from the Identity effect.

| Strength | Mean green-channel step on distant grass | RCAS GPU time including the copy |
| --- | ---: | ---: |
| 0% | 1.57 | Skipped |
| 50% | 2.52 | 0.0171 ms |
| 100% | 6.46 | 0.0171 ms |

Each timing is a single reading. The larger step measures local contrast. At 100% the grass looks grainy. The test confirmed full world resolution without EASU, EASU alone with FSR 1 Performance at zero sharpness, and both passes at the default FSR 1 setting. Resize, resource reload and shutdown passed. The test sets preferences directly and does not exercise the slider.

## FSR 1 review

Windows 11, RTX 5060 Ti, driver 610.88, Vulkan, hidden client starting at 854×480 with texture filtering off.

- Distant grass lost detail in smaller worlds. The step between neighboring pixels there, relative to the full-size image, went from 0.69 to 1.07 with Performance, 0.92 to 1.21 with Balanced and 1.09 to 1.33 with Quality after the mipmap bias. Values above 1 come from the sharpening pass. The full bias gave 1.36, 1.45 and 1.53.
- `fsr` also draws bright dots on pure black through a small pack. AMD's sharpening pass divides zero by zero there. This GPU showed no damage before the fix either, so the test cannot prove the fix on others.
- The two FSR 1 passes took about 0.03 ms at 854×480, one reading per mode. They now count toward the effect's time.
- Compiling both shaders takes about 0.2 s and now happens once per game start.

On 26.4.1, `fsr`, `rtx`, `life`, `image` and `terrain` passed, and `fsr` also passed under Khronos validation with synchronization checks and no errors. On 26.4, `fsr` and `rtx` passed. With Sodium 0.9.4, `fsr` passed.

The bias applies to terrain only, not to entities or items. Sodium draws the world with its own sampler, so only pack terrain gets the bias there. Shimmer in motion was not judged.
