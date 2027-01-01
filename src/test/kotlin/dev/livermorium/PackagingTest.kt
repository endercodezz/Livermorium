package dev.livermorium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The JAR must never hold NVIDIA's library without the texts its license asks for. */
class PackagingTest {
    private fun read(name: String) = javaClass.getResourceAsStream(name)?.use { it.readBytes() }

    @Test fun dlssComesWithItsLicense() {
        val library = read("/natives/windows/nvngx_dlss.dll")
        val mod = String(checkNotNull(read("/fabric.mod.json")))
        assertEquals(library != null, "LicenseRef-NVIDIA-RTX-SDKs" in mod)
        assertTrue("Apache-2.0" in mod)
        val texts = listOf("LICENSE", "NOTICE", "THIRD-PARTY").map { read("/META-INF/nvidia-dlss/$it.txt") }
        if (library == null) return assertTrue(texts.all { it == null })
        assertTrue(texts.all { it != null && it.size > 500 })
        val hash = MessageDigest.getInstance("SHA-256").digest(library).joinToString("") { "%02x".format(it) }
        assertEquals(hash, String(checkNotNull(read("/natives/windows/nvngx_dlss.sha256"))))
    }
}
