package dev.livermorium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The JAR must never hold a vendor's library without the texts its license asks for. */
class PackagingTest {
    private fun read(name: String) = javaClass.getResourceAsStream(name)?.use { it.readBytes() }

    private fun hash(vararg files: ByteArray) =
        MessageDigest.getInstance("SHA-256").apply { files.forEach(::update) }.digest().joinToString("") { "%02x".format(it) }

    @Test fun dlssComesWithItsLicense() {
        val library = read("/natives/windows/nvngx_dlss.dll")
        val mod = String(checkNotNull(read("/fabric.mod.json")))
        assertEquals(library != null, "LicenseRef-NVIDIA-RTX-SDKs" in mod)
        assertTrue("Apache-2.0" in mod)
        val texts = listOf("LICENSE", "NOTICE", "THIRD-PARTY").map { read("/META-INF/nvidia-dlss/$it.txt") }
        if (library == null) return assertTrue(texts.all { it == null })
        assertTrue(texts.all { it != null && it.size > 500 })
        assertEquals(hash(library), String(checkNotNull(read("/natives/windows/dlss.sha256"))))
    }

    @Test fun fsrComesWithItsLicense() {
        val libraries = listOf("loader", "upscaler").map { read("/natives/windows/amd_fidelityfx_${it}_vk.dll") }
        val mod = String(checkNotNull(read("/fabric.mod.json")))
        val license = read("/META-INF/amd-fsr/license.md")
        assertEquals(libraries[0] != null, "\"MIT\"" in mod)
        if (libraries[0] == null) return assertTrue(libraries[1] == null && license == null)
        val text = String(checkNotNull(license))
        assertTrue("amd_fidelityfx_upscaler_vk.dll" in text && "Permission is hereby granted" in text)
        assertEquals(hash(*libraries.map { checkNotNull(it) }.toTypedArray()), String(checkNotNull(read("/natives/windows/fsr.sha256"))))
    }
}
