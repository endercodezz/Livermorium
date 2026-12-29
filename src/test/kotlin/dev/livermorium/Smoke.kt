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
        } finally { Native.stop() }
    }
}
