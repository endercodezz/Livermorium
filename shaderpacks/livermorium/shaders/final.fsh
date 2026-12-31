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
#if !defined NETHER && !defined END
    // The low sun turns the image darker and warmer, as film set for daylight would show it.
    float dusk = smoothstep(0.42, 0.05, abs(worldDirection(sunPosition).y)) * (1.0 - rainStrength);
    c *= mix(vec3(1.0), vec3(0.88, 0.60, 0.40), dusk * 0.75);
#endif
    // Very bright colors drift to white before the curve cuts them.
    c = mix(c, vec3(luma(c)), smoothstep(2.0, 20.0, luma(c)) * 0.45);
    c = film(c);
    c = max(mix(vec3(luma(c)), c, 1.08 * SATURATION), 0.0);
    return pow(c, vec3(1.0 / 2.2));
}

// Small copies of the image look blocky when enlarged. A cubic filter from four bilinear reads hides it.
vec3 wide(vec2 uv, float lod) {
    vec2 size = vec2(textureSize(colortex0, int(lod))), at = uv * size - 0.5, f = fract(at);
    at -= f;
    vec2 f2 = f * f, f3 = f2 * f;
    vec2 w0 = (1.0 - f) * (1.0 - f) * (1.0 - f) / 6.0, w1 = (4.0 - 6.0 * f2 + 3.0 * f3) / 6.0;
    vec2 w3 = f3 / 6.0, w2 = 1.0 - w0 - w1 - w3;
    vec2 a = w0 + w1, b = w2 + w3;
    vec4 x = vec4(at.x - 0.5 + w1.x / a.x, at.x + 1.5 + w3.x / b.x, 0.0, 0.0) / size.x;
    vec2 y = vec2(at.y - 0.5 + w1.y / a.y, at.y + 1.5 + w3.y / b.y) / size.y;
    return (textureLod(colortex0, vec2(x.x, y.x), lod).rgb * a.x + textureLod(colortex0, vec2(x.y, y.x), lod).rgb * b.x) * a.y
        + (textureLod(colortex0, vec2(x.x, y.y), lod).rgb * a.x + textureLod(colortex0, vec2(x.y, y.y), lod).rgb * b.x) * b.y;
}

void main() {
    float exposure = texelFetch(colortex10, ivec2(0), 0).r * EXPOSURE;
    vec2 texel = 1.0 / vec2(viewWidth, viewHeight);
    vec3 raw = textureLod(colortex0, texcoord, 0.0).rgb;
    float m = luma(grade(raw, exposure));
    float a = luma(grade(textureLod(colortex0, texcoord + texel * vec2(0.0, 1.0), 0.0).rgb, exposure));
    float b = luma(grade(textureLod(colortex0, texcoord - texel * vec2(0.0, 1.0), 0.0).rgb, exposure));
    float c = luma(grade(textureLod(colortex0, texcoord + texel * vec2(1.0, 0.0), 0.0).rgb, exposure));
    float d = luma(grade(textureLod(colortex0, texcoord - texel * vec2(1.0, 0.0), 0.0).rgb, exposure));
    float span = max(m, max(max(a, b), max(c, d))) - min(m, min(min(a, b), min(c, d)));
    // Blend along strong edges only, so textures stay sharp.
    if (span > 0.14) {
        vec2 way = vec2(a - b, d - c);
        way = way / max(max(abs(way.x), abs(way.y)), 1e-4) * texel;
        raw = 0.5 * raw + 0.25 * (textureLod(colortex0, texcoord + way * 0.6, 0.0).rgb + textureLod(colortex0, texcoord - way * 0.6, 0.0).rgb);
    }
    if (BLOOM > 0.0) {
        vec3 bloom = wide(texcoord, 2.0) * 0.28 + wide(texcoord, 3.0) * 0.24 + wide(texcoord, 4.0) * 0.20
            + wide(texcoord, 5.0) * 0.16 + wide(texcoord, 6.0) * 0.12;
        float share = isEyeInWater == 1 ? 0.18 : 0.055 + 0.05 * rainStrength;
#ifdef NETHER
        share = 0.12;
#endif
        raw = mix(raw, bloom, min(share * BLOOM, 0.5));
    }
    vec3 color = grade(raw, exposure);
    vec2 corner = texcoord - 0.5;
    color *= 1.0 - 0.35 * dot(corner, corner);
    color += (dither(gl_FragCoord.xy) - 0.5) / 255.0;
    result = vec4(color, 1.0);
}
