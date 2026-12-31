package dev.livermorium

import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

/** Fixed SMAA 1x programs, first loaded on the effect preparation worker. */
internal object Smaa {
    private fun bytes(name: String) = checkNotNull(javaClass.getResourceAsStream("smaa/$name")).use { it.readBytes() }
    val area = bytes("AreaTex.bin").also { require(it.size == 160 * 560 * 2) }
    val search = bytes("SearchTex.bin").also { require(it.size == 64 * 16) }

    // Every pixel must overwrite last frame's edges, including pixels the original shader discards.
    private val library = bytes("SMAA.hlsl").decodeToString().replace("discard;", "return vec2(0.0);")

    private fun shader(name: String, inputs: String, body: String) = compileShader("smaa-$name.frag",
        shaderc_fragment_shader, """#version 450
#define SMAA_GLSL_4 1
#define SMAA_PRESET_HIGH 1
layout(push_constant) uniform Frame { vec4 metrics; };
#define SMAA_RT_METRICS metrics
$library
layout(set=0,binding=0) uniform sampler2D source;
$inputs
layout(location=0) out vec4 color;
void main() {
    vec2 uv = gl_FragCoord.xy * metrics.xy;
    $body
}
""")

    val edges = shader("edges", "", """
        vec4 offsets[3];
        SMAAEdgeDetectionVS(uv, offsets);
        color = vec4(SMAALumaEdgeDetectionPS(uv, offsets, source), 0.0, 1.0);
    """)

    val weights = shader("weights", """
        layout(set=0,binding=1) uniform sampler2D area;
        layout(set=0,binding=2) uniform sampler2D search;
    """, """
        vec2 pixel;
        vec4 offsets[3];
        SMAABlendingWeightCalculationVS(uv, pixel, offsets);
        color = SMAABlendingWeightCalculationPS(uv, pixel, offsets, source, area, search, vec4(0.0));
    """)

    val blend = shader("blend", "layout(set=0,binding=1) uniform sampler2D weights;", """
        vec4 offset;
        SMAANeighborhoodBlendingVS(uv, offset);
        color = SMAANeighborhoodBlendingPS(uv, offset, source, weights);
    """)
}
