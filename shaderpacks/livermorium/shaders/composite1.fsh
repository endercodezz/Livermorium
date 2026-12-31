#version 330 compatibility
// Water, reflections and air.
#include "/lib/common.glsl"
#include "/lib/shadow.glsl"
#include "/lib/clouds.glsl"
#include "/lib/reflect.glsl"
/* RENDERTARGETS: 0 */
in vec2 texcoord;
uniform sampler2D colortex0, colortex2, colortex3, colortex4, colortex6, depthtex0, depthtex1;
uniform sampler2DShadow shadowtex1;
layout(location = 0) out vec4 result;

float airLight(float reach) {
#if SHAFT_QUALITY == 0
    return 0.7;
#else
    ivec2 size = textureSize(colortex6, 0), at = ivec2(gl_FragCoord.xy * 0.5) - 2 + ivec2(gl_FragCoord.xy) % 2;
    float sum = 0.0, weight = 0.0;
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
        vec2 s = texelFetch(colortex6, clamp(at + ivec2(x, y), ivec2(0), size - 1), 0).rg;
        float w = 1.0 / (0.02 + abs(s.g - reach) / (1.0 + reach));
        sum += s.r * w;
        weight += w;
    }
    return sum / weight;
#endif
}

// Rays gathered by the waves draw bright lines on what lies below.
float caustics(vec3 at, vec3 sun, float path) {
    vec2 p = at.xz + sun.xz / max(sun.y, 0.25) * at.y;
    float a = 1.0 - abs(noise3(vec3(p * 0.9, frameTimeCounter * 0.6)) * 2.0 - 1.0);
    float b = 1.0 - abs(noise3(vec3(p * 1.7 + 9.0, frameTimeCounter * 0.8)) * 2.0 - 1.0);
    return (pow(a, 7.0) + pow(b, 6.0) + pow(a * b, 4.0) * 1.5) * exp(-path * 0.12);
}

vec3 skyBehind(vec3 dir, vec3 day, vec3 light, bool drawn) {
    vec3 color = skyAt(vec3(dir.x, abs(dir.y), dir.z), day);
#if !defined NETHER && !defined END && CLOUD_QUALITY > 0 && REFLECTION_QUALITY > 1
    if (drawn && dir.y > 0.02) {
        vec4 cloud = clouds(cameraPosition, dir, light, frameTimeCounter, WEATHER, 5000.0, dither(gl_FragCoord.xy), 7);
        color = color * cloud.a + cloud.rgb;
    }
#endif
    return color;
}

// Mirrored image of the surroundings.
vec3 mirrored(vec3 world, vec3 dir, vec3 n, float open, vec3 day, vec3 light, bool drawn) {
    vec3 way = reflect(dir, n);
    // Waves must not mirror what is below them.
    if (n.y > 0.5) way = normalize(vec3(way.x, max(way.y, 0.01), way.z));
    vec3 color = skyBehind(way, day, light, drawn && open > 0.3) * open;
#if REFLECTION_QUALITY > 0
    vec3 hit = follow(depthtex1, world + n * 0.02 * (1.0 + length(world) * 0.05), way, dither(gl_FragCoord.xy + 5.0));
    if (hit.z > 0.0) color = mix(color, textureLod(colortex0, hit.xy, 0.0).rgb, hit.z);
#endif
    return color;
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float front = texelFetch(depthtex0, pixel, 0).r, back = texelFetch(depthtex1, pixel, 0).r;
    vec4 glass = texelFetch(colortex4, pixel, 0);
    vec3 world = worldAt(texcoord, front), dir = normalize(world);
    vec3 sun = worldDirection(shadowLightPosition), day = worldDirection(sunPosition);
    vec3 color = texelFetch(colortex0, pixel, 0).rgb;
    float reach = length(world);
    int id = glass.a > 0.5 && front < back ? int(glass.b * 255.0 + 0.5) : 0;
    float level = saturate1((glass.a - 0.55) / 0.45);
    float open = saturate1(float(eyeBrightnessSmooth.y) / 200.0);
    float shafts = airLight(straight(front));
    vec3 tone = skyLight() * 0.5 + sunLight() * 0.10 + 0.002;
    float clear1 = saturate1(sun.y * 4.0) * (1.0 - rainStrength);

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
        vec3 bed = worldAt(uv, behind);
        float path = max(length(bed) - reach, 0.0);
        float cosine = saturate1(dot(-dir, n * (isEyeInWater == 1 ? -1.0 : 1.0) * sign(n.y) * (isEyeInWater == 1 ? 1.0 : sign(n.y))));
        if (isEyeInWater != 1) {
            float drop = max(world.y - bed.y, 0.0);
            color *= 1.0 + caustics(bed + cameraPosition, sun, drop) * 0.85 * clear1 * level;
            vec3 keep = exp(-path * vec3(0.40, 0.105, 0.070));
            color = color * keep + tone * level * vec3(0.012, 0.135, 0.175) * (1.0 - exp(-path * 0.15));
            // A bright line where the water meets the shore.
            float foam = smoothstep(0.35, 0.0, drop) * smoothstep(0.45, 0.75, noise2((world + cameraPosition).xz * 3.5 + frameTimeCounter * 0.4)
                + 0.25 * sin(frameTimeCounter * 1.3 + drop * 14.0)) * step(0.001, drop) * abs(n.y);
            color = mix(color, (skyLight() + sunLight() * 0.25) * 0.55 * level, foam * 0.35);
            float fresnel = 0.02 + 0.98 * pow(1.0 - cosine, 5.0);
            vec3 image = mirrored(world, dir, n, level, day, sun, true);
            color = mix(color, image, fresnel);
            // The sun itself, broken up by the waves.
            vec3 half1 = normalize(sun - dir);
            float nh = saturate1(dot(n, half1)), d = nh * nh * (0.0016 - 1.0) + 1.0;
            vec3 p = (shadowProjection * (shadowModelView * vec4(world + vec3(0.0, 0.1, 0.0), 1.0))).xyz;
            float lit = length(p.xy) < 1.0 ? shadow2D(shadowtex1, squeezed(p) * 0.5 + 0.5).x : 1.0;
            color += sunLight() * min(0.0016 / (PI * d * d), 60.0) * (0.02 + fresnel) * lit * level * step(0.0, sun.y);
        } else {
            // From below, everything beyond the critical angle mirrors the deep.
            float inside = smoothstep(0.60, 0.72, abs(dot(dir, n)));
            color = mix(tone * vec3(0.02, 0.15, 0.20), color, inside);
        }
    } else if (id > 0) {
        vec3 n = unpackNormal(glass.xy);
        if (dot(n, dir) > 0.0) n = -n;
        float fresnel = 0.04 + 0.96 * pow(1.0 - saturate1(dot(-dir, n)), 5.0);
        color = mix(color, mirrored(world, dir, n, level, day, sun, false), fresnel * 0.9);
    } else if (front < 1.0 && front > 0.56) {
        vec4 material = texelFetch(colortex3, pixel, 0);
        int solid = int(material.a * 255.0 + 0.5) - 1;
        vec4 packed1 = texelFetch(colortex2, pixel, 0);
        vec3 n = unpackNormal(packed1.xy);
        // Puddles gather where the noise is low.
        float puddle = 0.0;
        if (wetness > 0.01 && n.y > 0.9 && solid != 2 && solid != 3 && solid >= 0) {
            float spot = noise2((world.xz + cameraPosition.xz) * 0.32) * 0.7 + noise2((world.xz + cameraPosition.xz) * 1.1 + 5.0) * 0.3;
            // Lawns drink most of it.
            puddle = (solid == 11 ? 0.25 : 1.0) * smoothstep(0.42, 0.62, spot) * wetness * smoothstep(0.88, 0.96, material.g);
        }
        if (solid == 5 || solid == 6 || solid == 8 || puddle > 0.0) {
            vec3 relief = unpackNormal(packed1.zw);
            vec3 bent = normalize(mix(n, relief, puddle > 0.5 ? 0.02 : 0.25));
            // Rain drops shake the puddles.
            if (puddle > 0.0) {
                vec2 p = (world.xz + cameraPosition.xz) * 9.0;
                bent = normalize(bent + vec3(noise2(p + frameTimeCounter * 7.0) - 0.5, 0.0, noise2(p + 40.0 - frameTimeCounter * 6.0) - 0.5) * 0.06 * rainStrength);
            }
            vec3 base = solid == 5 ? clamp(color / max(luma(color), 0.001) * 0.75, 0.2, 1.0) : vec3(0.0);
            vec3 f0 = max(mirror(solid, base, 0.0), vec3(0.03) * puddle);
            vec3 share = f0 + (1.0 - f0) * pow(1.0 - saturate1(dot(-dir, bent)), 5.0) * (solid == 5 ? 0.6 : 0.8);
            if (solid != 5 && solid != 6 && solid != 8) share *= puddle;
            color = color * (1.0 - share) + mirrored(world, dir, bent, material.g * material.g, day, sun, true) * share;
        }
    }

    if (isEyeInWater == 1) {
        if (id != 1 && front < 1.0) color *= 1.0 + caustics(world + cameraPosition, sun, 3.0) * clear1 * open;
        vec3 keep = exp(-reach * vec3(0.24, 0.075, 0.05));
        color = color * keep + (tone * open * vec3(0.02, 0.17, 0.22) + sunLight() * vec3(0.01, 0.05, 0.06) * shafts
            * (0.4 + forward(dot(dir, sun), 0.6) * 4.0)) * (1.0 - exp(-reach * 0.05));
    } else if (isEyeInWater == 2) {
        color = mix(vec3(1.8, 0.45, 0.06), color, exp(-reach * 2.5));
    } else if (isEyeInWater == 3) {
        color = mix(skyLight(), color, exp(-reach * 1.2));
    } else {
        float length1 = front >= 1.0 ? 180.0 : reach;
        float density = hazeDensity();
#if !defined NETHER && !defined END
        // Mist lies low. High land and the sky above stay clear.
        float low = exp(-max(world.y * 0.5 + cameraPosition.y - 66.0, 0.0) / 38.0);
        density *= mix(0.45, 1.5, low);
        float keep = exp(-length1 * density);
        vec3 far1 = skyAt(vec3(dir.x, max(dir.y, 0.02), dir.z), day);
        vec3 beam = sunLight() * (forward(dot(dir, sun), 0.62) + 0.03) * shafts * 1.3;
        color = color * keep + (far1 * 0.55 * open + beam) * (1.0 - keep);
        // Let the last chunks dissolve into the sky.
        if (front < 1.0) color = mix(color, skyAt(vec3(dir.x, max(dir.y, 0.0), dir.z), day), smoothstep(0.82, 1.0, length(world.xz) / far) * open);
#ifdef RAINBOW
        // It stands opposite the sun while the ground is still wet after rain.
        float bow = acos(clamp(dot(dir, -sun), -1.0, 1.0)) * 180.0 / PI;
        float wetAir = wetness * (1.0 - rainStrength) * smoothstep(0.05, 0.2, day.y) * smoothstep(0.75, 0.55, day.y);
        float arc = (bow - 40.2) / 2.4;
        if (wetAir > 0.0 && arc > -0.6 && arc < 1.6) {
            vec3 hue = clamp(vec3(1.0 - abs(arc - 0.85) * 2.2, 1.0 - abs(arc - 0.5) * 2.6, 1.0 - abs(arc - 0.12) * 2.6), 0.0, 1.0);
            color += hue * skyLight() * 0.9 * wetAir * smoothstep(30.0, 180.0, length1) * smoothstep(-0.02, 0.08, dir.y);
        }
#endif
#else
        if (front < 1.0) color = mix(skyAt(dir, day), color, exp(-length1 * density));
#ifdef END
        color += sunLight() * forward(dot(dir, sun), 0.5) * shafts * 0.12 * (1.0 - exp(-length1 * density));
#endif
#endif
    }
    color *= 1.0 - max(blindness, darknessFactor * 0.7) * smoothstep(1.0, 6.0, reach);
    result = vec4(max(color, vec3(0.0)), 1.0);
}
