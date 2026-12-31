#version 330 compatibility
// Bloom, edge smoothing and the film curve.
#include "/lib/common.glsl"
in vec2 texcoord;
uniform sampler2D colortex0, colortex10;
const bool colortex0MipmapEnabled = true;
layout(location = 0) out vec4 result;

vec3 film(vec3 x) {
    // Krzysztof Narkowicz's fit of the ACES curve.
    return clamp(x * (2.51 * x + 0.03) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}

vec3 grade(vec3 c, float exposure) {
    c *= exposure * 0.8;
    // Very bright colors drift to white before the curve cuts them.
    c = mix(c, vec3(luma(c)), smoothstep(1.0, 14.0, luma(c)) * 0.55);
    c = film(c);
    c = mix(vec3(luma(c)), c, 1.05);
    return pow(max(c, 0.0), vec3(1.0 / 2.2));
}

vec3 smooth4(vec2 uv, float lod) {
    vec2 o = exp2(lod) * 0.5 / vec2(viewWidth, viewHeight);
    return 0.25 * (textureLod(colortex0, uv + o, lod).rgb + textureLod(colortex0, uv - o, lod).rgb
        + textureLod(colortex0, uv + vec2(o.x, -o.y), lod).rgb + textureLod(colortex0, uv + vec2(-o.x, o.y), lod).rgb);
}

void main() {
    float exposure = texelFetch(colortex10, ivec2(0), 0).r;
    vec2 texel = 1.0 / vec2(viewWidth, viewHeight);
    vec3 color = grade(textureLod(colortex0, texcoord, 0.0).rgb, exposure);
    // Blend along strong edges only, so textures stay sharp.
    float m = luma(color);
    float a = luma(grade(textureLod(colortex0, texcoord + texel * vec2(0.0, 1.0), 0.0).rgb, exposure));
    float b = luma(grade(textureLod(colortex0, texcoord - texel * vec2(0.0, 1.0), 0.0).rgb, exposure));
    float c = luma(grade(textureLod(colortex0, texcoord + texel * vec2(1.0, 0.0), 0.0).rgb, exposure));
    float d = luma(grade(textureLod(colortex0, texcoord - texel * vec2(1.0, 0.0), 0.0).rgb, exposure));
    float span = max(m, max(max(a, b), max(c, d))) - min(m, min(min(a, b), min(c, d)));
    vec3 raw = textureLod(colortex0, texcoord, 0.0).rgb;
    if (span > 0.14) {
        vec2 way = vec2(a - b, d - c);
        way = way / max(max(abs(way.x), abs(way.y)), 1e-4) * texel;
        raw = 0.5 * raw + 0.25 * (textureLod(colortex0, texcoord + way * 0.6, 0.0).rgb + textureLod(colortex0, texcoord - way * 0.6, 0.0).rgb);
    }
    vec3 bloom = smooth4(texcoord, 2.0) * 0.30 + smooth4(texcoord, 3.0) * 0.25 + smooth4(texcoord, 4.0) * 0.20
        + smooth4(texcoord, 5.0) * 0.15 + smooth4(texcoord, 6.0) * 0.10;
    color = grade(mix(raw, bloom, isEyeInWater == 1 ? 0.2 : 0.06), exposure);
    color += (dither(gl_FragCoord.xy) - 0.5) / 255.0;
    result = vec4(mix(color, color * (1.0 - 0.35 * dot(texcoord - 0.5, texcoord - 0.5)), 1.0), 1.0);
}
