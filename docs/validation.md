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

## Not verified

- Vulkan validation layers were not installed, so no run used them.
- Linux, AMD, Intel and non-Vulkan backends.
- Pack images were inspected by eye. They were not compared with Iris, and `gbuffers` programs do not run.
- Settings screens were not tested by hand. Other mods, long sessions and memory growth were not tested.
- A pack loop that never ends can still hang the GPU.
