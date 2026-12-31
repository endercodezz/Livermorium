#version 330 compatibility
#include "/lib/common.glsl"
/* RENDERTARGETS: 0,1,2,3 */
in vec2 uv;
in vec2 level;
in vec4 tint;
in vec3 normal;
uniform sampler2D gtexture;
uniform vec4 entityColor;
layout(location = 0) out vec4 color;
layout(location = 1) out vec4 surface;
layout(location = 2) out vec4 shape;
layout(location = 3) out vec4 material;
void main() {
    vec4 texel = texture(gtexture, uv) * tint;
    vec3 albedo = toLinear(mix(texel.rgb, entityColor.rgb, entityColor.a));
    vec3 n = normalize(normal);
    color = vec4(albedo, texel.a);
    surface = vec4(sqrt(albedo), 1.0);
    shape = vec4(packNormal(n), packNormal(n));
    material = vec4(lightLevels(level), 0.0, 12.0 / 255.0);
}
