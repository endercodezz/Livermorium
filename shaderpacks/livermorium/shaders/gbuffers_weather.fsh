#version 330 compatibility
// Rain and snow. The game paints rain blue, but falling water only shows the light around it.
#define READ_GLOW
#include "/lib/common.glsl"
#include "/lib/lamps.glsl"
/* RENDERTARGETS: 0 */
in vec2 uv;
in vec2 level;
in vec4 tint;
in vec3 place;
uniform sampler2D gtexture;
layout(location = 0) out vec4 color;
void main() {
    vec4 texel = texture(gtexture, uv) * tint;
    vec3 tone = mix(vec3(luma(texel.rgb)), texel.rgb, 0.2);
    color = vec4(toLinear(tone) * forwardLight(place, lightLevels(level)) * 1.5, texel.a * 0.45);
}
