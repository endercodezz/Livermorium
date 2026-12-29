# Livermorium 0.1.0-alpha.1

Livermorium is a client-side Fabric mod for Minecraft Java 26.4 and 26.4.1. This first alpha checks the live graphics backend, measures frame intervals and inspects shader archives. Minecraft continues to draw the world. There is no shader pack rendering, terrain replacement, upscaling, frame generation or ray tracing yet.

## Install and use

Use Java 25, Fabric Loader 0.20.1 and Fabric Language Kotlin 1.14.4+kotlin.2.5.0. Copy the JAR built for your x86-64 operating system to the instance's `mods` directory. Fabric API, Sodium and Iris are not required. Start with a clean profile. Third-party mod compatibility is unverified.

Press **F9** on the title screen, in game or in the pause menu after loading finishes.

- **Frame timing** saves a preference in `config/livermorium.properties`. The displayed p95 covers the last 240 CPU frame intervals, updated every 60 samples. Menu frames and stalls count. This is not GPU execution time.
- **Test Vulkan** compiles a small built-in fragment shader, creates and destroys a shader module on the existing device and reports total device-local heap size. Heap size does not measure available VRAM. A successful probe says nothing about pack compatibility.
- **Scan ZIPs** reads up to 32 ZIP files in the instance's `shaderpacks/` directory. Check `logs/latest.log` for per-file results. No archive is extracted or activated.
- **Done** returns to the previous screen. If native loading fails, check the log and platform suffix. Native tests and timing require a working library.

## Build

Use a JDK 25, Rust stable with Cargo, rustfmt and Clippy (tested with 1.98.0), plus the platform linker. Windows builds use MSVC x64. Linux builds target x86-64 GNU. The wrapper pins Gradle 9.8.0. The default Minecraft version is 26.4.1. Pass `"-PminecraftVersion=26.4"` to test the base release.

PowerShell from the project root

```powershell
$tmp = (New-Item -Force -ItemType Directory .tmp).FullName
$env:TEMP = $env:TMP = $env:TMPDIR = $tmp
$env:CARGO_HOME = "$tmp/cargo"
$env:CARGO_TARGET_DIR = "$tmp/target"
$env:GRADLE_USER_HOME = "$tmp/gradle"
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
.\gradlew.bat --project-cache-dir .tmp/project clean build
```

Linux

```sh
mkdir -p .tmp
export TMPDIR="$PWD/.tmp" CARGO_HOME="$PWD/.tmp/cargo"
export CARGO_TARGET_DIR="$PWD/.tmp/target" GRADLE_USER_HOME="$PWD/.tmp/gradle"
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
bash gradlew --project-cache-dir .tmp/project clean build
```

Find the platform JAR in `build/libs/`. Gradle runs Cargo in release mode, packages the native library and includes dependency notices in `META-INF/native-licenses.txt`. The JVM tests load that JAR and compile the diagnostic shader. For development, replace `clean build` with `runClient`. Loom uses `.tmp/run/` as the game directory. Keep local test packs in `.tmp/run/shaderpacks/`.

See [architecture](docs/architecture.md), [validation](docs/validation.md), [roadmap](ROADMAP.md) and [contributor instructions](AGENTS.md).

## License

Copyright 2026 endercodezz. Licensed under the [Apache License 2.0](LICENSE). Third-party dependencies keep their own licenses.
