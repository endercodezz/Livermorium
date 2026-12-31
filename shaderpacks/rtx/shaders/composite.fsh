#version 330 compatibility
// Water, reflections and air.
#include "/lib/common.glsl"
/* RENDERTARGETS: 0 */
in vec2 texcoord;
uniform sampler2D colortex0, colortex4, colortex6, colortex8, depthtex0, depthtex1;
layout(location = 0) out vec4 result;

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float front = texelFetch(depthtex0, pixel, 0).r, back = texelFetch(depthtex1, pixel, 0).r;
    vec4 glass = texelFetch(colortex4, pixel, 0);
    vec3 world = worldAt(texcoord, front), dir = normalize(world);
    vec3 sun = worldDirection(shadowLightPosition), day = worldDirection(sunPosition);
    vec3 color = texelFetch(colortex0, pixel, 0).rgb;
    float reach = length(world);
    int id = glass.a > 0.5 && front < back ? int(glass.b * 255.0 + 0.5) : 0;
    float open = saturate1(float(eyeBrightnessSmooth.y) / 200.0);
    float shafts = texelFetch(colortex6, pixel, 0).r;
    vec3 tone = skyLight() * 0.5 + sunLight() * 0.10 + 0.002;

    if (id == 1) {
        vec3 n = unpackNormal(glass.xy);
        // Bend the view through the surface, unless something in front of the water would leak in.
        float gap = length(worldAt(texcoord, back)) - reach;
        vec2 shift = (mat3(gbufferModelView) * (n - vec3(0.0, sign(n.y), 0.0))).xy;
        vec2 uv = clamp(texcoord + shift * 0.35 * min(gap, 1.5) / (1.0 + reach * 0.25), 0.001, 0.999);
        float behind = texture(depthtex1, uv).r;
        // The smaller copies of the image are only filled for the final program.
        if (behind > front) color = textureLod(colortex0, uv, 0.0).rgb;
        else { uv = texcoord; behind = back; }
        if (isEyeInWater != 1) {
            vec3 bed = worldAt(uv, behind);
            float path = max(length(bed) - reach, 0.0);
            // Rays gathered by the waves draw bright lines on the bottom.
            vec3 floor1 = bed + cameraPosition;
            float line = pow(1.0 - abs(noise3(vec3(floor1.xz * 1.1, frameTimeCounter * 0.7)) * 2.0 - 1.0), 6.0);
            line += pow(1.0 - abs(noise3(vec3(floor1.xz * 1.9 + 9.0, frameTimeCounter * 0.9)) * 2.0 - 1.0), 6.0);
            color *= 1.0 + line * 0.9 * exp(-path * 0.15) * saturate1(sun.y * 4.0) * (1.0 - rainStrength);
            vec3 keep = exp(-path * vec3(0.42, 0.10, 0.065));
            color = color * keep + tone * vec3(0.02, 0.17, 0.20) * (1.0 - exp(-path * 0.16));
        }
    }
    vec4 mirrored = texelFetch(colortex8, pixel, 0);
    color = color * (1.0 - mirrored.a) + mirrored.rgb;

    if (isEyeInWater == 1) {
        vec3 keep = exp(-reach * vec3(0.26, 0.075, 0.05));
        color = color * keep + (tone * vec3(0.02, 0.17, 0.22) + sunLight() * vec3(0.01, 0.05, 0.06) * shafts
            * (0.4 + forward(dot(dir, sun), 0.6) * 4.0)) * (1.0 - exp(-reach * 0.07));
    } else if (isEyeInWater == 2) {
        color = mix(vec3(1.8, 0.45, 0.06), color, exp(-reach * 2.5));
    } else if (isEyeInWater == 3) {
        color = mix(skyLight(), color, exp(-reach * 1.2));
    } else {
        float length1 = front >= 1.0 ? 180.0 : reach;
        float density = hazeDensity();
#if !defined NETHER && !defined END
        color = haze(color, dir, day, length1, density, shafts, open);
        // Let the last chunks dissolve into the sky.
        if (front < 1.0) color = mix(color, skyAt(vec3(dir.x, max(dir.y, 0.0), dir.z), day), smoothstep(0.82, 1.0, length(world.xz) / far) * open);
#else
        if (front < 1.0) color = mix(skyAt(dir, day), color, exp(-length1 * density));
#endif
    }
    color *= 1.0 - max(blindness, darknessFactor * 0.7) * smoothstep(1.0, 6.0, reach);
    result = vec4(max(color, vec3(0.0)), 1.0);
}
