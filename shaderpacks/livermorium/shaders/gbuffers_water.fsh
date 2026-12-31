#version 330 compatibility
// Water only leaves its normal here. Glass and ice also tint what is behind them.
#define READ_GLOW
#include "/lib/common.glsl"
#include "/lib/lamps.glsl"
/* RENDERTARGETS: 0,4 */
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
void main() {
    int id = int(kind.x + 0.5);
    vec3 n = normalize(normal);
    if (id == 1) {
        if (abs(n.y) > 0.5) {
            vec3 world = place + cameraPosition;
            float calm = 1.0 / (1.0 + length(place) * 0.02);
            float wind = WAVE_HEIGHT * (0.45 + 0.55 * level.y) * (1.0 + 0.6 * rainStrength);
            n = waveNormal(world.xz, frameTimeCounter, (0.17 * calm + 0.05) * wind) * sign(n.y);
        }
        color = vec4(0.0);
    } else {
        vec4 texel = texture(gtexture, uv);
        color = vec4(toLinear(texel.rgb * tint) * forwardLight(place, level), texel.a);
        if (id == 0) id = 7;
    }
    surface = vec4(packNormal(n), float(id) / 255.0, 0.55 + 0.45 * level.y);
}
