import groovy.json.JsonSlurper

plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7"
    kotlin("jvm") version "2.5.0"
}

group = "dev.livermorium"
version = "0.2.0"
repositories { mavenCentral() }
dependencies {
    testImplementation("junit:junit:4.13.2")
    minecraft("com.mojang:minecraft:" + providers.gradleProperty("minecraftVersion").getOrElse("26.4.1"))
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc:fabric-language-kotlin:1.14.4+kotlin.2.5.0")
}
kotlin { jvmToolchain(25) }
val gpuTest = providers.gradleProperty("gpuTest").isPresent
if (gpuTest) {
    kotlin.sourceSets.main { kotlin.srcDir("src/gpuTest") }
    tasks.jar { doFirst { error("GPU tests are only for runClient") } }
}
val windows = System.getProperty("os.name").startsWith("Windows")
require(windows || System.getProperty("os.name") == "Linux")
require(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
val platform = if (windows) "windows" else "linux"
val library = System.mapLibraryName("livermorium")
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

tasks.processResources {
    inputs.property("gpuTest", gpuTest)
    if (gpuTest) filesMatching("livermorium.mixins.json") {
        filter { line -> line.replace("\"WorldHooks\"", "\"WorldHooks\", \"TestHook\"") }
    }
    from(notices) { into("META-INF") }
    from("LICENSE") { into("META-INF") }
    dependsOn(nativeBuild)
    from(".tmp/target/release/$library") { into("natives/$platform") }
    filesMatching("fabric.mod.json") { expand("version" to project.version) }
}

tasks.jar { archiveClassifier.set("$platform-x86_64") }
val examplePack = tasks.register<Zip>("examplePack") {
    from("examples/amber")
    archiveFileName.set("Amber.zip")
    destinationDirectory.set(layout.buildDirectory.dir("packs"))
}
tasks.assemble { dependsOn(examplePack) }
if (gpuTest) tasks.named("runClient") {
    dependsOn(examplePack)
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
        if (gpuTest && providers.gradleProperty("worldTest").isPresent) jvmArguments.add("-Dlv.worldTest=true")
        runDirectory.set(layout.projectDirectory.dir(if (gpuTest) ".tmp/gpu-run" else ".tmp/run"))
        jvmArguments.add("--enable-native-access=ALL-UNNAMED")
        jvmArguments.add("-Djava.io.tmpdir=" + file(".tmp").absolutePath)
    }
}
