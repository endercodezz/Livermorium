#version 330 compatibility
// Clouds at half size, smoothed over time.
#include "/lib/common.glsl"
#include "/lib/clouds.glsl"
/* RENDERTARGETS: 11 */
in vec2 texcoord;
uniform sampler2D colortex11;
layout(location = 0) out vec4 result;

void main() {
#if defined NETHER || defined END || CLOUD_QUALITY == 0
    result = vec4(0.0, 0.0, 0.0, 1.0);
#else
    vec4 far1 = gbufferProjectionInverse * vec4(texcoord * 2.0 - 1.0, 1.0, 1.0);
    vec3 dir = worldDirection(far1.xyz / far1.w);
    vec3 light = worldDirection(shadowLightPosition);
    float jitter = fract(dither(gl_FragCoord.xy) + float(frameCounter % 64) * 0.618034);
    vec4 now = clouds(cameraPosition, dir, light, frameTimeCounter, WEATHER, 6000.0, jitter, CLOUD_STEPS);
    vec4 clip = gbufferPreviousProjection * vec4(mat3(gbufferPreviousModelView) * dir, 1.0);
    vec2 old = clip.xy / clip.w * 0.5 + 0.5;
    float keep = clip.w > 0.0 && all(greaterThan(old, vec2(0.0))) && all(lessThan(old, vec2(1.0))) ? 0.93 : 0.0;
    vec4 past = texture(colortex11, old);
    // A cleared history has neither light nor transparency.
    if (past.a + past.r + past.g <= 0.0) keep = 0.0;
    result = mix(now, past, keep);
#endif
}
