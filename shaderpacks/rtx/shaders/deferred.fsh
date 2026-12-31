#version 330 compatibility
// Joins the traced light with the surfaces, and draws the sky behind them.
#include "/lib/common.glsl"
/* RENDERTARGETS: 0 */
in vec2 texcoord;
uniform sampler2D colortex0, colortex2, colortex3, colortex7, colortex11, depthtex0;
uniform sampler2DShadow shadowtex0;
const int shadowMapResolution = 2048;
const float shadowDistance = 96.0;
layout(location = 0) out vec4 result;

vec3 background(vec3 dir) {
    vec3 sun = worldDirection(sunPosition), color = skyAt(dir, sun);
#if !defined NETHER && !defined END
    float up = smoothstep(-0.02, 0.06, dir.y) * (1.0 - rainStrength);
    vec3 bright = sunLight();
    float mu = dot(dir, sun);
    color += bright * smoothstep(0.99945, 0.9997, mu) * 26.0 * up * step(0.0, sun.y + 0.05);
    float night = smoothstep(0.08, -0.12, sun.y);
    float moon = smoothstep(0.99935, 0.9995, -mu);
    float marks = 0.65 + 0.5 * noise3(dir * 90.0);
    color += (stars(dir) * (1.0 - moon) + vec3(0.8, 0.88, 1.0) * moon * marks * 1.1) * night * up;
#elif defined END
    color += stars(dir) * vec3(1.1, 0.7, 1.5) * 1.5;
#endif
    vec4 cloud = texture(colortex11, texcoord);
    return color * cloud.a + cloud.rgb;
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
    vec4 traced = texelFetch(colortex7, ivec2(gl_FragCoord.xy), 0);

    // The shadow map only holds entities.
    vec4 position = shadowProjection * (shadowModelView * vec4(world + n * 0.12, 1.0));
    vec3 p = position.xyz * 0.5 + 0.5;
    float visible = 0.0;
    float turn = dither(gl_FragCoord.xy) * 2.0 * PI;
    for (int i = 0; i < 6; i++) {
        float a = turn + float(i) * 2.399963;
        visible += shadow2D(shadowtex0, vec3(p.xy + vec2(cos(a), sin(a)) * sqrt(float(i) + 0.5) * 0.00045, p.z - 0.0003)).x;
    }
    visible /= 6.0;
    float border = max(abs(p.x - 0.5), abs(p.y - 0.5));
    visible = min(mix(visible, 1.0, smoothstep(0.42, 0.5, border)), traced.a);

    float facing = max(dot(bent, sun), 0.0) * smoothstep(0.0, 0.08, dot(n, sun));
    float through = pow(saturate1(dot(dir, sun)), 6.0);
    if (id == 2) facing = 0.6 + 1.6 * through;
    if (id == 3) facing = facing * 0.75 + 0.18 + 0.7 * through;
    // Relief also turns away from the open side of the surface.
    vec3 light = traced.rgb * (0.72 + 0.28 * dot(bent, n)) + sunLight() * facing * visible;
    light += nightVision * 0.4 + 0.0012;
    // The hand is close and flat. Full sun would make it the brightest thing on the screen.
    if (depth < 0.56) light *= 0.65;
    vec3 albedo = base.rgb;
    float metal = id == 5 ? 0.35 : 1.0;
    vec3 color = albedo * light * metal;
    color += albedo * mix(vec3(1.0), lamp(id), 0.35) * material.b * material.b * (id == 4 ? 5.0 : 5.0);
    result = vec4(color, 1.0);
}
