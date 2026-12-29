# Validation

These results describe the 0.2.0 development build. No version has been released.

System: Windows 11 x86-64, GeForce RTX 5060 Ti, driver 610.88, Vulkan backend. Java 25.0.1, Rust 1.98.0, Gradle 9.8.0, Loom 1.19.7, Fabric Loader 0.20.1, Fabric Language Kotlin 1.14.4+kotlin.2.5.0. Run the tests with the commands in the [README](../README.md#build).

| Check | Result |
| --- | --- |
| Cargo format, Clippy with warnings denied, 20 Rust tests | Passed |
| Gradle clean build and two JVM tests, 26.4 and 26.4.1 | Passed. The tests load the packaged library with JNI checking and compile every built-in effect, Amber and the local packs |
| GPU readback, 26.4.1 | Passed. 15 readbacks of five effects match calculated colors within one step of 255, before and after resize and reload |
| `image` world test, 26.4 and 26.4.1 | Passed. See below |
| `life` world test, 26.4.1 | Passed. Three resizes, three reloads, Nether and back, exit with an effect running. Minimize and fullscreen passed in one run with a visible window |
| `packs` world test, 26.4 and 26.4.1 | BSL and both Complementary packs stay active for the test. Photon is refused with a reason |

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
| BSL, Complementary | 0.64-0.90 ms |

## Comparison with Sodium and Iris

Sodium 0.9.4 and Iris 1.12.5 on Minecraft 26.4.1. Iris requires Sodium, so its rows include it. All ran on the Vulkan backend.

With Sodium, the `image` and `life` tests pass and the status shows "no shadows".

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

The pack rows are not a like-for-like race. Livermorium is faster there because it skips `gbuffers` programs and draws a plainer image. In the pack scene Iris shows tree shadows, water reflections and pack lighting that Livermorium lacks. Rounds of one setup differ by up to 8%. RAM depends on JVM heap growth.

Longer render distances, moving cameras and chunk loading were not measured.

## Not verified

- Vulkan validation layers were not installed, so no run used them.
- Linux, AMD, Intel and non-Vulkan backends.
- Pack images were inspected by eye. `gbuffers` programs do not run.
- Settings screens were not tested by hand. Mods other than Sodium and Iris, running Livermorium effects together with an active Iris pack, long sessions and memory growth were not tested.
- A pack loop that never ends can still hang the GPU.
