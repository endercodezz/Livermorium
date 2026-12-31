#include "/lib/settings.glsl"
uniform mat4 gbufferProjection, gbufferProjectionInverse, gbufferModelView, gbufferModelViewInverse;
uniform mat4 gbufferPreviousModelView, gbufferPreviousProjection, shadowModelView, shadowProjection;
uniform vec3 cameraPosition, previousCameraPosition, sunPosition, shadowLightPosition, fogColor;
uniform float viewWidth, viewHeight, frameTimeCounter, frameTime, rainStrength, wetness, far, near;
uniform float nightVision, blindness, darknessFactor;
uniform ivec2 eyeBrightnessSmooth, atlasSize;
uniform int isEyeInWater, frameCounter, worldDay;
uniform sampler2D noisetex, colortex9;
#define LUT colortex9
#define NOISE noisetex
// Nights are clearer than days, so the stars get their share.
#define WEATHER (rainStrength - 0.7 * smoothstep(0.1, -0.15, worldDirection(sunPosition).y) * (1.0 - rainStrength))
#define EVENING vec3(1.0, 0.36, 0.25)
#define MOONLIGHT 0.11
vec3 worldDirection(vec3 view) { return normalize(mat3(gbufferModelViewInverse) * view); }
#include "/lib/sky.glsl"

/*
colortex0 linear color of the image
colortex2 octahedral normals: the face, then the relief
colortex3 lamp light, sky light, glow, material number + 1
colortex4 normal and material number of water and glass, sky light above 0.5
colortex5 contact shading and its distance, half size
colortex6 lit share of the air, half size
colortex9 the sky by direction, light colors in its bottom row
colortex10 exposure, kept between frames
colortex11 clouds, half size, kept between frames
const int colortex0Format = RGBA16F;
const int colortex2Format = RGBA16;
const int colortex3Format = RGBA8;
const int colortex4Format = RGBA16;
const int colortex5Format = RG16F;
const int colortex6Format = RG16F;
const int colortex9Format = RGBA16F;
const int colortex10Format = RGBA16F;
const int colortex11Format = RGBA16F;
const bool colortex10Clear = false;
const bool colortex11Clear = false;
const int noiseTextureResolution = 256;
const float sunPathRotation = -28.0;
*/

// Camera-relative position. The hand's depth is squeezed toward the camera.
vec3 worldAt(vec2 uv, float depth) {
    float z = depth * 2.0 - 1.0;
    if (depth < 0.56) z /= 0.125;
    vec4 view = gbufferProjectionInverse * vec4(uv * 2.0 - 1.0, z, 1.0);
    return (gbufferModelViewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

// Distance along the view axis.
float straight(float depth) { return gbufferProjection[3][2] / (depth * 2.0 - 1.0 + gbufferProjection[2][2]); }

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

float skyShare(float level) { return level * level * level; }
float lampShare(float level) { return pow(level, 4.0) * 1.7 + level * level * 0.12; }

float hazeDensity() {
#ifdef NETHER
    return 0.010;
#elif defined END
    return 0.004;
#else
    // Mornings are misty.
    vec3 sun = worldDirection(sunPosition);
    float dawn = smoothstep(0.35, 0.02, abs(sun.y)) * (sun.x > 0.0 ? 1.0 : 0.5);
    return mix(0.0007, 0.006, rainStrength) + 0.0022 * dawn;
#endif
}
