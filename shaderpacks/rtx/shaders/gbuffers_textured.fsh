#version 330 compatibility
// Everything blended over the finished opaque image: particles, weather, slimes and held glass.
#include "/lib/common.glsl"
/* RENDERTARGETS: 0 */
in vec2 uv;
in vec2 level;
in vec4 tint;
uniform sampler2D gtexture;
layout(location = 0) out vec4 color;
void main() {
    vec4 texel = texture(gtexture, uv) * tint;
    color = vec4(toLinear(texel.rgb) * forwardLight(lightLevels(level)), texel.a);
}
