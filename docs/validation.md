# Validation

These results describe the 0.2.0 development build. No version has been released.

System: Windows 11 x86-64, GeForce RTX 5060 Ti, driver 610.88, Vulkan backend. Java 25.0.1, Rust 1.98.0, Gradle 9.8.0, Loom 1.19.7, Fabric Loader 0.20.1, Fabric Language Kotlin 1.14.4+kotlin.2.5.0. Run the tests with the commands in the [README](../README.md#build).

| Check | Result |
| --- | --- |
| Cargo format, Clippy with warnings denied, 31 Rust tests | Passed |
| Gradle clean build and two JVM tests, 26.4 and 26.4.1 | Passed. The tests load the packaged library with JNI checking and compile every built-in effect, Amber, a small terrain pack and the local packs |
| Pack import, JVM | Verified byte-for-byte installation, duplicate protection, invalid ZIP rejection and cleanup in a temporary directory |
| Menu, 26.4.1 GPU client | Verified both key mappings, English and Russian resources, and settings and compatibility screen initialization at 320 × 240 with title and pause parents. Physical key presses, OS file drops and opening the file manager were not tested manually. |
| GPU readback, 26.4.1 | Passed. 15 readbacks of five effects match calculated colors within one step of 255, before and after resize and reload |
| `image` world test, 26.4 and 26.4.1 | Passed. See below |
| `life` world test, 26.4.1 | Passed. Three resizes, three reloads, Nether and back, exit with an effect running. Minimize and fullscreen passed in one run with a visible window |
| `terrain` world test, 26.4.1 | Passed. BSL and Complementary Reimagined survive two resizes, a reload, Nether and back, both transparency modes and exit |
| `packs` world test, 26.4 and 26.4.1 | BSL and both Complementary packs stay active for the test. Photon is refused with a reason |

## Vulkan ray query

Windows 11, GeForce RTX 5060 Ti, driver 610.88, Vulkan 1.4.341, hidden 854×480 client. The smoke tests used Khronos validation layer 1.4.370 from a local SDK directory. To reproduce in the README build environment, point `VK_LAYER_PATH` at the directory containing its manifest and DLL. Set `VK_INSTANCE_LAYERS=VK_LAYER_KHRONOS_validation`, `VK_LAYER_ENABLES=VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT` and `VK_LOADER_DEBUG=layer`. Confirm that the loader inserted the device layer.

| Gradle runClient arguments | Observed |
| --- | --- |
| `-PgpuTest` on 26.4.1 and with `-PminecraftVersion=26.4` | Ray Query enabled. The GPU returned `[1, 0, 0, 1]` on each version. All 15 raster readbacks passed per run. |
| `-PgpuTest -PdisableRayQuery` on 26.4.1 | Physical support true, device feature disabled. Only the module probe ran. All 15 raster readbacks passed. |
| `-PgpuTest -PworldTest=life` on 26.4.1 | All four rays matched after each resize (640×480, 1100×620, 854×480) and each of three resource reloads. Dimension changes and shutdown passed. |

No Vulkan validation errors or synchronization hazards appeared in these runs. The loader reported a missing third-party overlay manifest. The opt-out run uses the same capable GPU. Hardware without ray query support and manual menu interaction remain untested. These probes trace only built-in test geometry.

### Ray diagnostics screen

One 26.4.1 run with `-PgpuTest` and the validation settings above logged 2,304 bytes for one BLAS, 4,096 bytes for both TLAS and 5,888 bytes of scratch space (12,288 bytes combined). The measured build intervals were 48,256 ns and 47,232 ns respectively. These single measurements include synchronization and are specific to the tiny probe. They do not predict chunk costs.

The smoke client captures the screen under `.tmp/shots/ray-query.png` or `.tmp/shots/ray-fallback.png`. Check that the enabled view shows both allocations and build times. The opt-out view must show the disabled state with no stale numbers. Rust tests cover fractional timestamp periods, counter wrap and missing timing support.

## Held items and ZIP reload

The `items` world test passed on Windows 11, GeForce RTX 5070 Ti, NVIDIA 617.42, Vulkan, 854×480, Minecraft 26.4.1, JDK 25.0.5.1 and Rust 1.100.1 (Windows GNU). The generated pack reported 17 for a torch in the main hand and 42 for a stick in the off hand (red). Editing the ZIP gave -1 for an unmapped torch and an empty off hand (green). An invalid ZIP disabled the effect. Saving a valid ZIP without `item.properties` at the same path restored it with both IDs zero (blue). No manual reload was used.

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

Single readings at 854x480 with render distance 8 while another test client was running. They are not benchmarks.

| Effect | GPU time |
| --- | --- |
| Identity | 0.04 ms |
| Sunlight | 0.16-0.47 ms |
| BSL, Complementary | 0.84-0.91 ms |

## Comparison with Sodium and Iris

Sodium 0.9.4 and Iris 1.12.5 on Minecraft 26.4.1. Iris requires Sodium, so its rows include it. All ran on the Vulkan backend.

With Sodium, the `image`, `life` and `packs` tests pass. The status shows "no shadows", and the game draws the terrain instead of the pack.

### Image

In the pack scene, lit and shadowed grass, leaves, stone, water reflections and stained glass look close to Iris with BSL and Complementary Reimagined. This was judged by eye. Trees grow differently in each run, so no pixel comparison was made. The sky near the horizon and the hand differ, because the game still draws them.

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

BSL is about 14% slower than in Iris. Complementary has a similar mean, but its rounds range from 2.88 to 3.92 ms and the slow ones have long frames. The cause is unknown. The frame rate is unlimited here, so GPU load is high by design. Load at a normal frame limit was not measured.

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

Longer render distances, moving cameras and chunk loading were not measured.

## Not verified

- Validation layers have only been exercised for the runs listed under Vulkan ray query.
- Linux, AMD, Intel and non-Vulkan backends.
- Pack images were inspected by eye. Sky, entity, hand, particle and weather programs do not run.
- Settings screens were not tested by hand. Mods other than Sodium and Iris, running Livermorium effects together with an active Iris pack, long sessions and memory growth were not tested.
- A pack loop that never ends can still hang the GPU.
