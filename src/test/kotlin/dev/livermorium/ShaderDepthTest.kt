package dev.livermorium

import org.junit.Test
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

class ShaderDepthTest {
    /** Overflowing the native stack would end the whole process. The planner refuses longer expressions. */
    @Test
    fun compilesTheDeepestExpressionThePlannerAccepts() {
        for (chain in listOf("+a".repeat(2048), "+ " + "- ".repeat(4096) + "a")) {
            val source = "#version 450\nlayout(location=0) out vec4 c; void main() { float a = 1.0; c = vec4(a$chain); }"
            check(compileShader("deep.frag", shaderc_fragment_shader, source).isNotEmpty())
        }
    }
}
