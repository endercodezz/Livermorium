#version 330 compatibility
// How much of the air between the eye and each surface the sun reaches, at half size.
#include "/lib/common.glsl"
#include "/lib/shadow.glsl"
/* RENDERTARGETS: 6 */
in vec2 texcoord;
uniform sampler2D depthtex0;
uniform sampler2DShadow shadowtex1;
layout(location = 0) out vec4 result;
#if SHAFT_QUALITY == 1
#define SHAFT_STEPS 6
#elif SHAFT_QUALITY == 2
#define SHAFT_STEPS 10
#else
#define SHAFT_STEPS 20
#endif

void main() {
#ifdef NETHER
    result = vec4(0.0);
#else
    float depth = texture(depthtex0, texcoord).r;
    vec3 world = worldAt(texcoord, depth);
    float reach = length(world), stop = min(reach, min(shadowDistance, 110.0));
    vec3 dir = world / reach;
    vec3 from = (shadowProjection * (shadowModelView * vec4(0.0, 0.0, 0.0, 1.0))).xyz;
    vec3 to = (shadowProjection * (shadowModelView * vec4(dir * stop, 1.0))).xyz;
    float sum = 0.0, jitter = dither(gl_FragCoord.xy);
    for (int i = 0; i < SHAFT_STEPS; i++) {
        // Shorter steps near the eye.
        float t = (float(i) + jitter) / float(SHAFT_STEPS);
        vec3 p = mix(from, to, t * t);
        sum += shadow2D(shadowtex1, squeezed(p) * 0.5 + 0.5).x * 2.0 * t;
    }
    result = vec4(sum / float(SHAFT_STEPS), straight(depth), 0.0, 1.0);
#endif
}
