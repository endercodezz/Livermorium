package dev.livermorium

import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

/** Compiled once by the effect preparation worker. */
internal object XeGtao {
    private fun shader(name: String): ByteArray {
        val source = checkNotNull(javaClass.getResourceAsStream("xegtao/$name.frag")).bufferedReader().use { it.readText() }
        return compileShader("$name.frag", shaderc_fragment_shader, source)
    }

    val horizon = shader("horizon")
    val filter = shader("filter")
}
