uniform mat4 gbufferProjection, gbufferProjectionInverse, gbufferModelView, gbufferModelViewInverse;
uniform mat4 gbufferPreviousModelView, gbufferPreviousProjection, shadowModelView, shadowProjection;
uniform vec3 cameraPosition, previousCameraPosition, sunPosition, shadowLightPosition, fogColor;
uniform float viewWidth, viewHeight, frameTimeCounter, frameTime, rainStrength, wetness, far, near, sunAngle, strength;
uniform float nightVision, blindness, darknessFactor;
uniform ivec2 eyeBrightnessSmooth, atlasSize;
uniform int isEyeInWater, frameCounter;
uniform sampler2D noisetex, colortex9;
#define CLOUD_QUALITY 2
#define WEATHER rainStrength
#define EVENING vec3(1.3, 0.74, 0.62)
#define MOONLIGHT 0.05
#define LUT colortex9
#define NOISE noisetex
#include "/lib/sky.glsl"

/*
const int colortex0Format = RGBA16F;
const int colortex1Format = RGBA8;
const int colortex2Format = RGBA16;
const int colortex3Format = RGBA8;
const int colortex4Format = RGBA16;
const int colortex6Format = RGBA16F;
const int colortex7Format = RGBA16F;
const int colortex8Format = RGBA16F;
const int colortex9Format = RGBA16F;
const int colortex10Format = RGBA16F;
const int colortex11Format = RGBA16F;
const bool colortex10Clear = false;
const bool colortex11Clear = false;
const int noiseTextureResolution = 256;
const float sunPathRotation = -28.0;
*/

vec3 worldDirection(vec3 view) { return normalize(mat3(gbufferModelViewInverse) * view); }

// Camera-relative position. The hand's depth is squeezed toward the camera.
vec3 worldAt(vec2 uv, float depth) {
    float z = depth * 2.0 - 1.0;
    if (depth < 0.56) z /= 0.125;
    vec4 view = gbufferProjectionInverse * vec4(uv * 2.0 - 1.0, z, 1.0);
    return (gbufferModelViewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

vec2 packNormal(vec3 n) {
    n /= abs(n.x) + abs(n.y) + abs(n.z);
    vec2 p = n.y >= 0.0 ? n.xz : (1.0 - abs(n.zx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.z >= 0.0 ? 1.0 : -1.0);
    return p * 0.5 + 0.5;
}

vec3 unpackNormal(vec2 e) {
    e = e * 2.0 - 1.0;
    vec3 n = vec3(e.x, 1.0 - abs(e.x) - abs(e.y), e.y);
    float t = max(-n.y, 0.0);
    n.x += n.x >= 0.0 ? -t : t;
    n.z += n.z >= 0.0 ? -t : t;
    return normalize(n);
}

float dither(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }

vec2 lightLevels(vec2 uv2) { return clamp(uv2 / 240.0, 0.0, 1.0); }

// For surfaces drawn after the traced light has been applied: glass, particles and slimes.
vec3 forwardLight(vec2 level) {
    float sky = level.y * level.y;
    return (skyLight() * 0.9 + sunLight() * 0.35) * sky + lamp(20) * pow(level.x, 4.0) * 1.6 + 0.01 + nightVision * 0.4;
}

float hazeDensity() {
#ifdef NETHER
    return 0.011;
#elif defined END
    return 0.004;
#else
    return mix(0.0006, 0.006, rainStrength) + 0.0012 * smoothstep(0.35, 0.05, abs(worldDirection(sunPosition).y));
#endif
}
