package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Smoke {
    @org.junit.Test
    fun shader() {
        check(compileDiagnosticShader().take(4) == listOf<Byte>(3, 2, 35, 7))
    }

    @org.junit.Test
    fun nativeBridge() {
        val temp = Path.of(".tmp").toAbsolutePath()
        Native.load(temp)
        try {
            check("p95 1.00" in Native.submit(800, 600, true, LongArray(60) { 1_000_000 }))
            check("gen 2 | 0 frames" in Native.submit(801, 600, false, longArrayOf()))
            check(Native.probe(LongArray(5), byteArrayOf()).startsWith("Error:"))
            val pack = Files.createTempFile(temp, "fixture-", ".zip")
            try {
                ZipOutputStream(Files.newOutputStream(pack)).use {
                    it.putNextEntry(ZipEntry("shaders/final.fsh"))
                    it.write("uniform float time;".toByteArray())
                }
                check("1 uniform lines" in Native.inspect(pack.toString()))
            } finally { Files.deleteIfExists(pack) }
            println("JNI smoke passed")
            val amber = "zip:build/packs/Amber.zip"
            prepare(amber).use {
                check(it.names == listOf("composite", "final"))
                check(it.plan.gain == 1f && it.plan.notes.isEmpty())
            }
            check("RED 0.8 0.6 0.8 1.0" in Native.plan("options:build/packs/Amber.zip").lines())
            for ((setting, expected) in listOf("RED=0.6" to "0.6", "RED=bad" to "0.8")) {
                val plan = Native.plan("$amber\u001fminecraft:overworld\u001f$setting")
                check("vec3 ( $expected" in plan)
            }
            prepare("Sunlight").use { check(it.names == listOf("shadow", "deferred")) }
            for (name in listOf("Identity", "Depth", "Monochrome")) prepare(name).use { check(it.names == listOf("final")) }
            check(Native.validate(ByteArray(64), 0).startsWith("Error:"))
            check(runCatching { Native.uniforms(-1, FloatArray(1)) }.exceptionOrNull() is IllegalStateException)
            check(runCatching { Native.asset("build/packs/Amber.zip", "../missing") }.isFailure)
            localPacks(temp.resolve("packs"))
        } finally { Native.stop() }
    }

    /** Packs are not redistributed, so this part only runs where a developer placed them. */
    private fun localPacks(folder: Path) {
        if (!Files.isDirectory(folder)) return
        val packs = Files.list(folder).use { paths -> paths.filter { it.toString().endsWith(".zip") }.sorted().toList() }
        for (pack in packs) for (dimension in listOf("overworld", "the_nether", "the_end")) {
            val report = runCatching {
                prepare("zip:$pack\u001fminecraft:$dimension").use { "${it.names} | ${it.plan.notes}" }
            }.getOrElse { "FAILED ${it.message.orEmpty().take(600)}" }
            println("PACK ${pack.fileName} $dimension | $report")
        }
    }
}
