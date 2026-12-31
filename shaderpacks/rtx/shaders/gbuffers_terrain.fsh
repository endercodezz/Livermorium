#version 330 compatibility
#include "/lib/common.glsl"
/* RENDERTARGETS: 0,1,2,3 */
in vec2 uv;
in vec2 level;
in vec3 tint;
in vec3 normal;
in vec4 tangent;
in vec3 place;
flat in vec4 tile;
flat in vec2 kind;
uniform sampler2D gtexture;
layout(location = 0) out vec4 color;
layout(location = 1) out vec4 surface;
layout(location = 2) out vec4 shape;
layout(location = 3) out vec4 material;

float height(vec2 at) {
    vec2 edge = max(tile.zw - 0.5 / vec2(atlasSize), vec2(0.0));
    return luma(textureLod(gtexture, tile.xy + clamp(at - tile.xy, -edge, edge), 0.0).rgb);
}

void main() {
    vec4 texel = texture(gtexture, uv);
    int id = int(kind.x + 0.5);
    vec3 albedo = toLinear(texel.rgb * tint);
    // Biome tints are strong for a screen without any other light.
    bool grown = tint.g > tint.b + 0.02;
    if (grown) {
        albedo = mix(vec3(luma(albedo)), albedo, 0.86) * vec3(1.08, 1.0, 0.96);
        // Grass textures are plain noise. Pull each texel toward the average of its tile, more so far away.
        vec3 mean = toLinear(textureLod(gtexture, tile.xy, 4.0).rgb * tint);
        mean = mix(vec3(luma(mean)), mean, 0.86) * vec3(1.08, 1.0, 0.96);
        if (id == 0) albedo = mix(albedo, mean, 0.35 + 0.35 * smoothstep(4.0, 32.0, length(place)));
    }
    vec3 n = normalize(normal), bent = n;
    float distance1 = length(place);
    if (distance1 < 48.0 && id != 2 && id != 3 && id != 4) {
        // Relief guessed from the brightness of the texture.
        vec2 texel1 = 1.0 / vec2(atlasSize);
        float c = height(uv);
        vec2 slope = vec2(height(uv + vec2(texel1.x, 0.0)) - c, height(uv + vec2(0.0, texel1.y)) - c);
        vec3 t = normalize(tangent.xyz), b = cross(t, n) * tangent.w;
        float depth1 = (id == 5 || id == 6 ? 0.25 : grown ? 0.3 : 1.3) * smoothstep(48.0, 16.0, distance1);
        bent = normalize(n - (t * slope.x + b * slope.y) * depth1);
    }
    float glow = kind.y / 15.0;
    // Only the bright parts of a lamp's texture shine.
    if (glow > 0.0) glow *= id == 4 ? 1.0 : smoothstep(0.5, 0.92, max(texel.r, max(texel.g, texel.b)));
    vec2 lit = lightLevels(level);
    color = vec4(albedo, texel.a);
    surface = vec4(sqrt(albedo), 1.0);
    shape = vec4(packNormal(n), packNormal(bent));
    material = vec4(lit, glow, float(id + 1) / 255.0);
}
