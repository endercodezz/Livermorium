#version 330 compatibility
// Draws the sky once per frame into a small image that every later program and ray reads.
#include "/lib/common.glsl"
/* RENDERTARGETS: 9 */
layout(location = 0) out vec4 result;

const float GROUND = 6360000.0, TOP = 6440000.0;
const vec3 RAYLEIGH = vec3(5.8e-6, 13.5e-6, 33.1e-6), OZONE = vec3(0.65e-6, 1.88e-6, 0.09e-6);
const float MIE = 2.6e-6;

float leave(vec3 p, vec3 d, float radius) {
    float b = dot(p, d);
    return -b + sqrt(max(b * b - dot(p, p) + radius * radius, 0.0));
}

// Rayleigh, Mie and ozone amounts at a height.
vec3 air(vec3 p) {
    float h = max(length(p) - GROUND, 0.0);
    return vec3(exp(-h / 8000.0), exp(-h / 1200.0), max(1.0 - abs(h - 25000.0) / 15000.0, 0.0));
}

vec3 extinction(vec3 depth) {
    return exp(-(RAYLEIGH * depth.x + vec3(MIE * 1.1 * (1.0 + 6.0 * rainStrength)) * depth.y + OZONE * depth.z));
}

vec3 depthTo(vec3 p, vec3 d) {
    float pace = leave(p, d, TOP) / 8.0;
    vec3 sum = vec3(0.0);
    for (int i = 0; i < 8; i++) sum += air(p + d * pace * (float(i) + 0.5));
    return sum * pace;
}

vec3 reaching(vec3 d) {
    vec3 p = vec3(0.0, GROUND + 300.0, 0.0);
    return extinction(depthTo(p, normalize(vec3(d.x, max(d.y, 0.0), d.z)))) * smoothstep(-0.03, 0.06, d.y);
}

vec3 scatter(vec3 dir, vec3 sun) {
    vec3 p = vec3(0.0, GROUND + 300.0, 0.0);
    // The world ends in haze, not in a planet, so looking down shows the horizon again.
    float below = smoothstep(0.0, -0.5, dir.y);
    dir = normalize(vec3(dir.x, max(dir.y, 0.004), dir.z));
    float pace = min(leave(p, dir, TOP), 400000.0) / 24.0;
    float mu = dot(dir, sun);
    float rayleigh = 3.0 / (16.0 * PI) * (1.0 + mu * mu), mie = forward(mu, 0.76);
    vec3 depth = vec3(0.0), sum = vec3(0.0);
    for (int i = 0; i < 24; i++) {
        vec3 q = p + dir * pace * (float(i) + 0.5);
        vec3 here = air(q) * pace;
        depth += here;
        // The planet's own shadow after sunset.
        float lit = smoothstep(-0.12, 0.02, dot(normalize(q), sun) + 0.1 * length(q) / GROUND - 0.1);
        vec3 pass1 = extinction(depth + depthTo(q, normalize(sun + vec3(0.0, max(-sun.y, 0.0), 0.0)))) * lit;
        // The last terms stand in for light scattered more than once.
        sum += pass1 * (RAYLEIGH * here.x * (rayleigh + 0.045) + vec3(MIE) * here.y * (mie + 0.05));
    }
    return sum * mix(1.0, 0.35, below);
}

vec3 sky(vec3 dir, vec3 sun) {
#ifdef NETHER
    return toLinear(fogColor) * 1.6 + vec3(0.035, 0.016, 0.012);
#elif defined END
    return mix(vec3(0.05, 0.025, 0.09), vec3(0.012, 0.006, 0.03), saturate1(dir.y * 1.5 + 0.2));
#else
    vec3 day = scatter(dir, sun) * 20.0 * 5.0;
    // Blue noon and a warm evening, a little stronger than the plain model.
    day *= mix(vec3(1.3, 0.74, 0.62), vec3(0.86, 0.97, 1.12), smoothstep(0.02, 0.35, sun.y));
    // Keep the noon horizon blue instead of white.
    float low = (1.0 - smoothstep(0.0, 0.4, abs(dir.y))) * smoothstep(0.1, 0.45, sun.y);
    day *= mix(vec3(1.0), vec3(0.42, 0.54, 0.70), low);
    vec3 night = scatter(dir, -sun) * vec3(0.55, 0.75, 1.1) * 0.55 + vec3(0.0011, 0.0016, 0.0030);
    vec3 clear1 = day + night;
    return mix(clear1, vec3(luma(clear1)) * vec3(0.42, 0.46, 0.52), rainStrength * 0.9);
#endif
}

void main() {
    vec3 sun = worldDirection(sunPosition);
    result = vec4(0.0, 0.0, 0.0, 1.0);
    if (gl_FragCoord.y > 1.0) {
        result.rgb = sky(skyDirection(gl_FragCoord.xy - 0.0, sun), sun);
        return;
    }
    if (gl_FragCoord.x < 1.0) {
#ifdef NETHER
        result.rgb = vec3(0.0);
#elif defined END
        result.rgb = vec3(0.42, 0.30, 0.62) * 0.7;
#else
        result.rgb = (reaching(sun) * mix(vec3(1.2, 0.62, 0.34), vec3(1.0, 0.91, 0.78), smoothstep(0.0, 0.35, sun.y)) * 10.0 + reaching(-sun) * vec3(0.55, 0.75, 1.1) * 0.05)
            * mix(1.0, 0.08, rainStrength);
#endif
    } else if (gl_FragCoord.x < 2.0) {
        vec3 sum = vec3(0.0);
        for (int i = 0; i < 24; i++) {
            float y = sqrt((float(i) + 0.5) / 24.0), a = float(i) * 2.399963;
            sum += sky(vec3(sqrt(1.0 - y * y) * vec2(cos(a), sin(a)), y).xzy, sun);
        }
        result.rgb = sum / 24.0;
    }
}
