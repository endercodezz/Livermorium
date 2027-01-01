package dev.livermorium

import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader
import kotlin.math.log2

/** AMD FSR 1, full precision. Both passes run after pack composition and before the native HUD. */
internal class Fsr(val ratio: Double, val strength: Int) {
    // AMD expresses attenuation in stops. Preserve the old half-stop default at 75%.
    val stops = if (strength < 50) -log2(strength.coerceAtLeast(1) / 100f) else (100 - strength) / 50f
    /** Keeps distant textures sharp. Half of what AMD recommends, because the full value makes pixel art noisy. */
    val lodBias = bias(ratio)
    // Compiled here, on the worker thread that prepares the effect.
    val easu = Shaders.easu
    val rcas = Shaders.rcas

    companion object {
        fun bias(ratio: Double) = -0.5f * log2(ratio).toFloat()
        fun key(upscale: Boolean) = if (upscale) "@fsrSharpness" else "@sharpness"
        fun strength(upscale: Boolean): Int = Preferences.read(key(upscale), "").toIntOrNull()
            ?.takeIf { it in 0..100 } ?: if (upscale) 75 else 0
        val modes = linkedMapOf("Off" to 1.0, "quality" to 1.5, "balanced" to 1.7, "performance" to 2.0)
    }
}

/** Compiled on first use and kept, because the result never changes. */
private object Shaders {

    private fun header(file: String) = checkNotNull(javaClass.getResourceAsStream("fsr1/$file"))
        .bufferedReader().use { it.readText() }

    private fun compile(name: String, entry: String): ByteArray {
        val source = """#version 450
#define A_GPU 1
#define A_GLSL 1
#define FSR_${name}_F 1
${header("ffx_a.h")}
${header("ffx_fsr1.h")}
layout(set=0,binding=0) uniform sampler2D source;
layout(push_constant) uniform Sizes { vec2 inputSize; vec2 outputSize; };
layout(location=0) out vec4 color;
$entry
"""
        return compileShader("$name.frag", shaderc_fragment_shader, source)
    }

    val easu = compile("EASU", """
vec4 FsrEasuRF(vec2 p) { return textureGather(source,p,0); }
vec4 FsrEasuGF(vec2 p) { return textureGather(source,p,1); }
vec4 FsrEasuBF(vec2 p) { return textureGather(source,p,2); }
void main() {
    uvec4 a,b,c,d;
    FsrEasuCon(a,b,c,d,inputSize.x,inputSize.y,inputSize.x,inputSize.y,outputSize.x,outputSize.y);
    vec3 rgb;
    FsrEasuF(rgb,uvec2(gl_FragCoord.xy),a,b,c,d);
    color = vec4(rgb,1.0);
}
""")
    val rcas = compile("RCAS", """
vec4 FsrRcasLoadF(ivec2 p) { return texelFetch(source,clamp(p,ivec2(0),textureSize(source,0)-1),0); }
// The pass divides by the brightest neighbor. Pure black would give 0/0, and what follows depends on the GPU.
void FsrRcasInputF(inout float r,inout float g,inout float b) { r=max(r,1.0/65536.0); g=max(g,1.0/65536.0); b=max(b,1.0/65536.0); }
void main() {
    uvec4 con;
    FsrRcasCon(con,inputSize.x); // RCAS uses the first push constant for attenuation.
    vec3 rgb;
    FsrRcasF(rgb.r,rgb.g,rgb.b,uvec2(gl_FragCoord.xy),con);
    color = vec4(rgb,1.0);
}
""")
}
