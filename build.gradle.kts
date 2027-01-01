import groovy.json.JsonSlurper
import java.security.MessageDigest

plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7"
    kotlin("jvm") version "2.5.0"
}

group = "dev.livermorium"
version = "0.2.0"
repositories {
    mavenCentral()
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") }
        filter { includeModule("maven.modrinth", "sodium") }
    }
}
dependencies {
    compileOnly("maven.modrinth:sodium:Q5eO2uNw") // 0.9.4 for 26.4.x, never packaged
    testImplementation("junit:junit:4.13.2")
    minecraft("com.mojang:minecraft:" + providers.gradleProperty("minecraftVersion").getOrElse("26.4.1"))
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc:fabric-language-kotlin:1.14.4+kotlin.2.5.0")
}
kotlin { jvmToolchain(25) }
val gpuTest = providers.gradleProperty("gpuTest").isPresent
val worldTest = providers.gradleProperty("worldTest").orNull
val packetBudget = gpuTest && worldTest == "bench" && providers.gradleProperty("packetBudget").isPresent
if (gpuTest) {
    kotlin.sourceSets.main { kotlin.srcDir("src/gpuTest") }
    tasks.jar { doFirst { error("GPU tests are only for runClient") } }
}
val windows = System.getProperty("os.name").startsWith("Windows")
require(windows || System.getProperty("os.name") == "Linux")
require(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
val platform = if (windows) "windows" else "linux"
val library = System.mapLibraryName("livermorium")
// A local copy of NVIDIA's DLSS SDK, see scripts/dlss-sdk.ps1. It never enters the repository.
val dlssSdk = providers.environmentVariable("LIVERMORIUM_DLSS_SDK").orNull?.takeIf { it.isNotEmpty() }?.let(::file)
// A local copy of AMD's FSR SDK, see scripts/fsr-sdk.ps1.
val fsrSdk = providers.environmentVariable("LIVERMORIUM_FSR_SDK").orNull?.takeIf { it.isNotEmpty() }?.let { file(it).resolve("Kits/FidelityFX") }
require(fsrSdk == null || windows) { "LIVERMORIUM_FSR_SDK is only supported on Windows" }
val nativeBuild = tasks.register<Exec>("nativeBuild") {
    commandLine("cargo", "build", "--locked", "--release", "--target-dir", ".tmp/target")
}
val cargoMetadata = providers.exec {
    val host = if (windows) "x86_64-pc-windows-msvc" else "x86_64-unknown-linux-gnu"
    commandLine("cargo", "metadata", "--format-version", "1", "--locked", "--filter-platform", host)
}.standardOutput.asText

val noticesFile = layout.buildDirectory.file("notices/native-licenses.txt")
val notices = tasks.register("nativeNotices") {
    dependsOn(nativeBuild)
    inputs.file("Cargo.lock")
    outputs.file(noticesFile)
    doLast {
        val metadata = JsonSlurper().parseText(cargoMetadata.get()) as Map<*, *>
        val packages = metadata["packages"] as List<*>
        val output = noticesFile.get().asFile
        output.parentFile.mkdirs()
        output.bufferedWriter().use { writer ->
            for (pkg in packages.filterIsInstance<Map<*, *>>()) {
                if (pkg["source"] == null) continue
                val root = file(pkg["manifest_path"] as String).parentFile
                writer.appendLine("=== ${pkg["name"]} ${pkg["version"]} | ${pkg["license"]} ===")
                if (pkg["name"] == "cesu8") {
                    writer.appendLine("Copyright 2012-2014 The Rust Project Developers and Eric Kidd.")
                }
                root.listFiles().orEmpty().sortedBy { it.name }.filter {
                    it.isFile && it.name.matches(Regex("(?i)(LICENSE|COPYING|NOTICE|COPYRIGHT).*"))
                }.forEach { writer.appendLine(it.readText()) }
            }
        }
    }
}

/** Libraries of a vendor and their common hash, which names the folder the client unpacks them to. */
fun vendorLibrary(name: String, folder: File?, vararg libraries: String) = tasks.register<Sync>("${name}Library") {
    into(layout.buildDirectory.dir(name))
    if (folder != null) from(folder) { include(*libraries) }
    doLast {
        val target = outputs.files.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        libraries.forEach { digest.update(target.resolve(it).readBytes()) }
        target.resolve("$name.sha256").writeText(digest.digest().joinToString("") { "%02x".format(it) })
    }
}
val dlssLibrary = vendorLibrary("dlss", dlssSdk?.resolve("lib/Windows_x86_64/rel"), "nvngx_dlss.dll")
val fsrLibrary = vendorLibrary("fsr", fsrSdk?.resolve("signedbin"), "amd_fidelityfx_loader_vk.dll", "amd_fidelityfx_upscaler_vk.dll")

tasks.processResources {
    // The ray programs share the sky and the water of the Livermorium pack.
    from("shaderpacks/livermorium/shaders/lib/sky.glsl") { into("dev/livermorium/rt") }
    val probes = when (worldTest) {
        "batches" -> ", \"ParticleProbe\", \"DrawProbe\", \"ObjectProbe\", \"FeatureProbe\""
        "bench", "grid" -> ", \"GridProbe\", \"TrackerProbe\""
        "stalls" -> ", \"SubmitProbe\", \"BufferProbe\", \"ReleaseProbe\""
        else -> ""
    }
    val irisProbe = if (worldTest == "speed" && providers.gradleProperty("runSuffix").orNull?.startsWith("iris-") == true)
        ", \"TerrainProbe\", \"CompositeProbe\", \"FinalProbe\"" else ""
    val pacing = if (packetBudget)
        ", \"QueuedPacketAccess\", \"PacketHooks\"" else ""
    val testMixins = if (gpuTest) ", \"TestHook\", \"HiddenWindow\", \"FreeMouse\", \"ChunkProbe\"$probes$pacing$irisProbe" else ""
    inputs.property("testMixins", testMixins)
    if (gpuTest) filesMatching("livermorium.mixins.json") {
        filter { line -> line.replace("\"WorldHooks\"", "\"WorldHooks\"$testMixins") }
    }
    from(notices) { into("META-INF") }
    from("LICENSE") { into("META-INF") }
    dependsOn(nativeBuild)
    from(".tmp/target/release/$library") { into("natives/$platform") }
    if (dlssSdk != null) {
        // NVIDIA allows its library only inside the mod and under its own license.
        from(dlssLibrary) { into("natives/windows") }
        from(dlssSdk.resolve("LICENSE.txt")) { into("META-INF/nvidia-dlss") }
        from("licenses") {
            into("META-INF/nvidia-dlss")
            rename { it.removePrefix("NVIDIA-DLSS-") }
        }
    }
    if (fsrSdk != null) {
        // AMD's license file puts both libraries under the MIT terms at its end and has to come with them.
        from(fsrLibrary) { into("natives/windows") }
        from(fsrSdk.resolve("docs/license.md")) { into("META-INF/amd-fsr") }
    }
    val licenses = listOfNotNull("Apache-2.0", "LicenseRef-NVIDIA-RTX-SDKs".takeIf { dlssSdk != null }, "MIT".takeIf { fsrSdk != null })
    val fields = mapOf("version" to project.version, "licenses" to licenses.joinToString { "\"$it\"" })
    inputs.properties(fields)
    filesMatching("fabric.mod.json") { expand(fields) }
}

// Windows builds without DLSS or FSR 3.1 say so in their name, so that nobody publishes one by mistake.
tasks.jar {
    val missing = if (windows) listOfNotNull("-no-dlss".takeIf { dlssSdk == null }, "-no-fsr3".takeIf { fsrSdk == null }) else emptyList()
    archiveClassifier.set("$platform-x86_64" + missing.joinToString(""))
}
val examplePack = tasks.register<Zip>("examplePack") {
    from("examples/amber")
    archiveFileName.set("Amber.zip")
    destinationDirectory.set(layout.buildDirectory.dir("packs"))
}
tasks.assemble { dependsOn(examplePack) }
// Each world test uses its own directory, so independent parts can run side by side.
val runFolder = when {
    !gpuTest -> ".tmp/run"
    worldTest == null -> ".tmp/gpu-run"
    else -> ".tmp/gpu-run-$worldTest" + providers.gradleProperty("runSuffix").map { "-$it" }.getOrElse("")
}
if (gpuTest) tasks.named("runClient") {
    dependsOn(examplePack)
    val options = file("$runFolder/options.txt")
    doFirst {
        // Test clients stay silent and skip the first-run accessibility screen.
        val quiet = mutableMapOf("onboardAccessibility" to "false", "narrator" to "0", "soundCategory_master" to "0.0",
            "pauseOnLostFocus" to "false")
        if (worldTest == "hdr" || worldTest == "life" && providers.gradleProperty("reflex").isPresent) {
            val output = providers.gradleProperty("runSuffix").orNull
            require(output == "vulkan" || output == "dxgi") { "Choose -PrunSuffix=vulkan or -PrunSuffix=dxgi" }
            quiet["preferDXGIPresent"] = (output == "dxgi").toString()
        }
        val kept = if (options.exists()) options.readLines().filter { it.substringBefore(':') !in quiet } else emptyList()
        options.parentFile.mkdirs()
        options.writeText((kept + quiet.map { (key, value) -> "$key:$value" }).joinToString("\n", postfix = "\n"))
    }
}

tasks.test {
    dependsOn(examplePack)
    dependsOn(tasks.jar)
    classpath = files(tasks.jar, sourceSets.test.get().output, configurations.testRuntimeClasspath)
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xcheck:jni")
    systemProperty("java.io.tmpdir", file(".tmp").absolutePath)
}

loom {
    runs.named("client") {
        if (providers.gradleProperty("reflex").isPresent) jvmArguments.add("-Dlivermorium.reflex=true")
        providers.gradleProperty("fsr").orNull?.let { jvmArguments.add("-Dlivermorium.fsr=" + file(it).absolutePath) }
        if (providers.gradleProperty("disableRayQuery").isPresent) jvmArguments.add("-Dlivermorium.disableRayQuery=true")
        if (gpuTest && worldTest == "life" && providers.gradleProperty("runSuffix").orNull in listOf("base", "sodium")) {
            jvmArguments.addAll("-Dlivermorium.poses=true", "-Dlivermorium.walls=true",
                "-Dlivermorium.chunkBudget=true", "-Dlivermorium.localChunks=true", "-Dlivermorium.sectionGrid=true",
                "-Dlivermorium.quietWorkers=true")
        }
        if (packetBudget) {
            val mode = providers.gradleProperty("packetBudget").get().ifEmpty { "two" }
            require(mode in listOf("two", "timed"))
            jvmArguments.add("-Dlv.packetBudget=$mode")
        }
        if (gpuTest && providers.gradleProperty("testZgc").isPresent) jvmArguments.add("-XX:+UseZGC")
        if (gpuTest && providers.gradleProperty("stallProfile").isPresent) jvmArguments.add("-Dlv.stallProfile=true")
        if (gpuTest && providers.gradleProperty("chunkBudget").isPresent) jvmArguments.add("-Dlivermorium.chunkBudget=true")
        if (gpuTest && providers.gradleProperty("localChunks").isPresent) jvmArguments.add("-Dlivermorium.localChunks=true")
        if (gpuTest && providers.gradleProperty("sectionGrid").isPresent) jvmArguments.add("-Dlivermorium.sectionGrid=true")
        if (gpuTest && providers.gradleProperty("quietWorkers").isPresent) jvmArguments.add("-Dlivermorium.quietWorkers=true")
        if (gpuTest && worldTest == "poses") jvmArguments.add("-Dlivermorium.poses=true")
        if (gpuTest && worldTest == "walls") jvmArguments.add("-Dlivermorium.walls=true")
        if (gpuTest && worldTest != null) jvmArguments.add("-Dlv.worldTest=$worldTest")
        providers.gradleProperty("runSuffix").orNull?.let { jvmArguments.add("-Dlv.runSuffix=-$it") }
        if (gpuTest && providers.gradleProperty("showWindow").isPresent) jvmArguments.add("-Dlv.showWindow=true")
        runDirectory.set(layout.projectDirectory.dir(runFolder))
        jvmArguments.add("--enable-native-access=ALL-UNNAMED")
        jvmArguments.add("-Djava.io.tmpdir=" + file(".tmp").absolutePath)
    }
}
