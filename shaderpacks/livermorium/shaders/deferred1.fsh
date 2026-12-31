#version 330 compatibility
// Lights the opaque surfaces and draws the sky behind them.
#define READ_GLOW
#include "/lib/common.glsl"
#include "/lib/shadow.glsl"
#include "/lib/lamps.glsl"
#include "/lib/clouds.glsl"
#include "/lib/night.glsl"
/* RENDERTARGETS: 0 */
in vec2 texcoord;
uniform sampler2D colortex0, colortex2, colortex3, colortex5, colortex11, depthtex0, shadowtex0, shadowcolor0;
uniform sampler2DShadow shadowtex1;
layout(location = 0) out vec4 result;

vec3 background(vec3 dir) {
    vec3 sun = worldDirection(sunPosition), color = skyAt(dir, sun);
#if !defined NETHER && !defined END
    float up = smoothstep(-0.02, 0.06, dir.y) * (1.0 - rainStrength);
    float mu = dot(dir, sun);
    color += sunLight() * smoothstep(0.99945, 0.9997, mu) * 26.0 * up * step(0.0, sun.y + 0.05);
    float night = smoothstep(0.08, -0.12, sun.y);
    if (night > 0.0) {
        float moon = smoothstep(0.99935, 0.9995, -mu);
        float marks = 0.65 + 0.5 * noise3(dir * 90.0);
        color += (stars(dir) * (1.0 - moon) + milkyWay(dir, sun) + vec3(0.8, 0.88, 1.0) * moon * marks * 1.1) * night * up;
        // A soft ring around the moon.
        color += vec3(0.5, 0.62, 0.9) * pow(saturate1(-mu), 600.0) * 0.02 * night * up;
        color += shootingStar(dir, frameTimeCounter) * night * up;
#ifdef AURORA
        color += aurora(dir, frameTimeCounter, dither(gl_FragCoord.xy)) * night * (1.0 - rainStrength);
#endif
    }
#elif defined END
    color += stars(dir) * vec3(1.1, 0.7, 1.5) * 1.5 + nebula(dir, frameTimeCounter);
#endif
    vec4 cloud = texture(colortex11, texcoord);
    return color * cloud.a + cloud.rgb;
}

#if SHADOW_QUALITY == 1
#define TAPS 5
#elif SHADOW_QUALITY == 2
#define TAPS 9
#else
#define TAPS 20
#endif

// Color of the sunlight that reaches a point through the shadow map.
vec3 sunlit(vec3 world, vec3 n, float facing, bool plant) {
    vec4 raw = shadowProjection * (shadowModelView * vec4(world, 1.0));
    float s = squeeze(raw.xy);
    float texel = 2.0 * shadowDistance / float(shadowMapResolution) * s * s / (1.0 - SQUEEZE);
    // Step away from the surface by the size of a texel, more at grazing light.
    vec3 off = world + n * (0.02 + texel * (0.6 + 1.6 * (1.0 - facing)));
    vec3 p = (shadowProjection * (shadowModelView * vec4(off, 1.0))).xyz;
    float border = length(p.xy);
    if (border >= 1.0) return vec3(1.0);
    float bias = plant ? 0.0006 : 0.0002;
    float turn = dither(gl_FragCoord.xy) * 2.0 * PI;
    float unit = 1.0 / shadowDistance;
    float width = 0.03;
#ifdef SOFT_SHADOWS
    // The farther the object that casts it, the softer the shadow.
    float near1 = 0.0, count = 0.0, z = p.z * 0.5 + 0.5;
    for (int i = 0; i < 6; i++) {
        float a = turn + float(i) * 2.399963;
        vec2 q = p.xy + vec2(cos(a), sin(a)) * sqrt((float(i) + 0.5) / 6.0) * 0.6 * unit;
        float d = texture(shadowtex0, q / squeeze(q) * 0.5 + 0.5).r;
        if (d < z - bias) { near1 += d; count += 1.0; }
    }
    if (count > 0.0) {
        float gap = (z - near1 / count) * 2.0 / abs(shadowProjection[2][2]);
        width = clamp(gap * 0.022, 0.02, 0.6);
    }
#endif
    width = max(width, texel * 0.8) * unit;
    float open = 0.0;
    for (int i = 0; i < TAPS; i++) {
        float a = turn + float(i) * 2.399963;
        vec2 q = p.xy + vec2(cos(a), sin(a)) * sqrt((float(i) + 0.5) / float(TAPS)) * width;
        open += shadow2D(shadowtex1, vec3(q / squeeze(q) * 0.5 + 0.5, p.z * 0.5 + 0.5 - bias)).x;
    }
    open /= float(TAPS);
    vec3 light = vec3(open);
    // Glass between the sun and the point colors the light.
    vec2 q = p.xy / squeeze(p.xy) * 0.5 + 0.5;
    if (open > 0.0 && texture(shadowtex0, q).r < p.z * 0.5 + 0.5 - bias) {
        vec4 glass = texture(shadowcolor0, q);
        if (glass.a < 0.99) {
            vec3 tone = toLinear(glass.rgb);
            tone /= max(max(tone.r, max(tone.g, tone.b)), 0.05);
            light *= mix(vec3(1.0), tone * 0.85, saturate1(glass.a * 1.6));
        }
    }
    return mix(light, vec3(1.0), smoothstep(0.85, 1.0, border));
}

float contact(float reach) {
#if AO_QUALITY == 0
    return 1.0;
#else
    // Average the noise away over four by four pixels at the same distance.
    ivec2 size = textureSize(colortex5, 0), at = ivec2(gl_FragCoord.xy * 0.5) - 1;
    float sum = 0.0, weight = 0.0;
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
        vec2 s = texelFetch(colortex5, clamp(at + ivec2(x, y) - 1 + ivec2(gl_FragCoord.xy) % 2, ivec2(0), size - 1), 0).rg;
        float w = exp(-abs(s.g - reach) / (0.08 + reach * 0.02)) + 1e-4;
        sum += s.r * w;
        weight += w;
    }
    return sum / weight;
#endif
}

void main() {
    float depth = texture(depthtex0, texcoord).r;
    vec4 base = texture(colortex0, texcoord);
    vec3 world = worldAt(texcoord, depth);
    if (depth >= 1.0) {
        result = vec4(background(normalize(world)), 1.0);
        return;
    }
    vec4 material = texelFetch(colortex3, ivec2(gl_FragCoord.xy), 0);
    int id = int(material.a * 255.0 + 0.5) - 1;
    if (id < 0) {
        // The game drew this itself.
        result = vec4(toLinear(clamp(base.rgb, 0.0, 1.0)) * 2.0, base.a);
        return;
    }
    vec4 packed1 = texelFetch(colortex2, ivec2(gl_FragCoord.xy), 0);
    vec3 n = unpackNormal(packed1.xy), bent = unpackNormal(packed1.zw);
    vec3 sun = worldDirection(shadowLightPosition), dir = normalize(world);
    bool hand = depth < 0.56, plant = id == 2;
    vec3 albedo = base.rgb;

    float ao = hand || plant ? 1.0 : contact(straight(depth));
    float sky = skyShare(material.g);

    float face = dot(n, sun), facing = max(dot(bent, sun), 0.0) * smoothstep(0.0, 0.08, face);
    float through = pow(saturate1(dot(dir, sun)), 6.0);
    if (plant) facing = 0.55 + 1.7 * through;
    if (id == 3) facing = facing * 0.75 + 0.16 + 0.8 * through;
    vec3 direct = vec3(0.0);
#ifndef NETHER
    if (facing > 0.0) direct = sunLight() * facing * sunlit(world, plant ? vec3(0.0, 1.0, 0.0) : n, max(face, 0.0), plant || id == 3)
        * cloudShade(world + cameraPosition, sun);
    // Far beyond the shadow map the game's light level still knows caves from open land.
    direct *= mix(1.0, smoothstep(0.2, 0.75, material.g), smoothstep(0.6, 1.0, length(world) / shadowDistance));
#endif

    // Light from the sky comes from above. Sunlit ground gives a warm part of it back.
    float up = bent.y * 0.5 + 0.5;
    vec3 above = mix(skyLight(), vec3(luma(skyLight())), 0.5);
    vec3 light = above * mix(0.34, 1.0, up) * sky * 1.15;
    float noon = saturate1(sun.y * 2.0) * (1.0 - rainStrength);
    light += sunLight() * vec3(1.0, 0.88, 0.7) * (0.075 - 0.04 * bent.y) * noon * sky;
    light += lampColor(world, n) * lampShare(material.r) * (0.75 + 0.25 * up) * (hand ? 0.8 : 1.0);
#ifdef NETHER
    light += (toLinear(fogColor) * 0.9 + vec3(0.10, 0.045, 0.028)) * (0.7 + 0.5 * (1.0 - up));
#elif defined END
    light += vec3(0.16, 0.12, 0.25) * (0.5 + 0.5 * up);
#endif
    light += nightVision * 0.4 + vec3(0.0020, 0.0022, 0.0030) * (0.6 + 0.4 * up);
    // Bright surfaces pass light on in corners.
    light *= mix(vec3(ao), vec3(1.0), albedo * (1.0 - ao) * 0.6);
    light += direct * mix(1.0, ao, 0.35);
    // The hand is close and flat. Full sun would make it the brightest thing on the screen.
    if (hand) light *= 0.65;

    // Rain soaks what lies under the open sky.
    float wet = wetness * smoothstep(0.85, 0.95, material.g) * (plant ? 0.3 : 1.0);
    albedo *= mix(1.0, 0.62, wet * smoothstep(0.0, 0.7, n.y));
    vec3 color = albedo * light * (id == 5 ? 0.45 : 1.0);
    // The sun on polished stone and metal.
    if (id == 5 || id == 6 || id == 8) {
        vec3 half1 = normalize(sun - dir);
        float r2 = id == 5 ? 0.05 : 0.02, nh = saturate1(dot(bent, half1)), d = nh * nh * (r2 - 1.0) + 1.0;
        color += mirror(id, albedo, 0.0) * direct * min(r2 / (PI * d * d), 8.0);
    }
    color += base.rgb * mix(vec3(1.0), lamp(id), 0.35) * material.b * material.b * 5.0;
    result = vec4(color, 1.0);
}
