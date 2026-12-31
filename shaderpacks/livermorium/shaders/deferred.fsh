#version 330 compatibility
// Contact shading at half size: how much of the sky the nearby surfaces hide.
#include "/lib/common.glsl"
/* RENDERTARGETS: 5 */
in vec2 texcoord;
uniform sampler2D colortex2, depthtex0;
layout(location = 0) out vec4 result;

void main() {
    float depth = texture(depthtex0, texcoord).r;
    if (depth >= 1.0 || depth < 0.56) { result = vec4(1.0, 0.0, 0.0, 1.0); return; }
    vec3 world = worldAt(texcoord, depth);
    float reach = straight(depth);
    vec3 n = unpackNormal(texelFetch(colortex2, ivec2(texcoord * vec2(viewWidth, viewHeight)), 0).xy);
    world += n * reach * 0.002;
#if AO_QUALITY == 1
    const int COUNT = 6;
#elif AO_QUALITY == 2
    const int COUNT = 10;
#else
    const int COUNT = 20;
#endif
    // Samples lie on a spiral on the screen, up to a block and a half around the point.
    vec2 size = vec2(gbufferProjection[0][0], gbufferProjection[1][1]) * 0.5 * 1.5 / max(reach, 1.0);
    float turn = dither(gl_FragCoord.xy) * 2.0 * PI, start = fract(dither(gl_FragCoord.yx + 17.3));
    float hidden = 0.0;
    for (int i = 0; i < COUNT; i++) {
        float r = (float(i) + start) / float(COUNT), a = turn + float(i) * 2.399963;
        vec2 uv = texcoord + vec2(cos(a), sin(a)) * r * size;
        if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) continue;
        float there = texture(depthtex0, uv).r;
        if (there < 0.56) continue;
        vec3 to = worldAt(uv, there) - world;
        float far2 = dot(to, to);
        hidden += max(dot(to, n) / sqrt(far2 + 1e-4) - 0.08, 0.0) * smoothstep(3.0, 0.6, far2);
    }
    result = vec4(pow(saturate1(1.0 - hidden / float(COUNT) * 1.9), 1.35), reach, 0.0, 1.0);
}
