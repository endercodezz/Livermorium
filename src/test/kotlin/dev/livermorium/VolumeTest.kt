package dev.livermorium

class VolumeTest {
    @org.junit.Test
    fun checksSizeAndExpandsRgbHalfFloats() {
        val volume = TexturePlan("colortex5", "composite", "test.dat", 1, 1, 2, "RGB16_FLOAT", false, true)
        val bytes = ByteArray(12) { it.toByte() }
        check(volume.decode(bytes).contentEquals(byteArrayOf(
            0, 1, 2, 3, 4, 5, 0, 60, 6, 7, 8, 9, 10, 11, 0, 60)))
        for (size in listOf(0, 11, 13)) {
            check(runCatching { volume.decode(ByteArray(size)) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
