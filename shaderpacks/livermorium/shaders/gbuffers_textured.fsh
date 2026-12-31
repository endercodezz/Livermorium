#version 330 compatibility
// Everything blended over the finished opaque image: particles, weather, slimes and held glass.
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
    color = vec4(toLinear(texel.rgb) * forwardLight(place, lightLevels(level)), texel.a);
}
