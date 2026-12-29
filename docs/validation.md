# Alpha validation

The local Windows x86-64 build used Java 25.0.1, Rust 1.98.0, Gradle 9.8.0, Loom 1.19.7, Fabric Loader 0.20.1 and Fabric Language Kotlin 1.14.4+kotlin.2.5.0. See [Fabric's 26.4 notes](https://fabricmc.net/2026/12/08/264.html), [Fabric metadata](https://meta.fabricmc.net/v2/versions/loader/26.4.1) and [Mojang version metadata](https://piston-meta.mojang.com/mc/game/version_manifest_v2.json).

| Check | Observation |
| --- | --- |
| Cargo format, Clippy with warnings denied, locked tests | Passed, six Rust tests |
| Gradle clean build on 26.4 and 26.4.1 | Passed, two JVM tests on each version |
| Packaged DLL | Loaded from the JAR with JNI checking enabled. Exercised ABI, timing, resize reset, invalid probe arguments, synthetic ZIP and teardown |
| GLSL | Compiled the diagnostic fragment shader and checked the SPIR-V magic word |
| Development clients on Windows | Both versions initialized Fabric and Vulkan on GeForce RTX 5060 Ti, driver 610.88. Native module creation and destruction completed. Both clients exited normally |
| Additional 26.4 exercise | Opened the settings screen, toggled timing, received a batch, scanned one synthetic ZIP and observed a fresh generation after resource reload |

Client exercises used temporary development instrumentation to invoke the operations and exit automatically. The instrumentation was removed before both final clean builds. The tests skipped the asset download. Missing asset index, online service authentication and a missing third-party Vulkan overlay manifest produced log errors. No game account or overlay configuration was changed. No world was benchmarked. The settings shortcut and buttons still need manual interaction testing. The final builds emitted Gradle deprecation and LWJGL Unsafe warnings.

## Remaining matrix

1. Install the platform JAR in a clean, fully provisioned game profile. Test F9 from the title screen, world and pause menu. Confirm the previous screen returns and the timing preference survives restart.
2. Use Vulkan validation layers on NVIDIA, AMD and Intel where available. Repeat the probe, resize, switch display modes, minimize, reload resources and close during a scan. Verify that native allocations and module counts remain bounded.
3. Test Linux x86-64 and a non-Vulkan backend if available. Confirm graceful handling of missing or mismatched libraries. Run the CI matrix once a remote exists.
4. Exercise malformed, oversized, conditional and dimension-specific shader packs. Compare inspection reports against fixtures. No third-party shader pack or mod combination is certified.
