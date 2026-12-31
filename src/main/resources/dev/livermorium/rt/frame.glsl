// Camera-relative space, like the pack uniforms. Matches FrameState.rays and scene.rs.
layout(set = 0, binding = 0, std140) uniform Frame {
    mat4 projectionInverse;
    mat4 viewInverse;
    mat4 previousView;
    mat4 previousProjection;
    mat4 projection;
    mat4 view;
    vec4 sun;     // Direction to the light, then the tangent of its angular radius.
    vec4 moved;   // Camera movement since the last frame, then one when history is invalid.
    vec4 options; // Frame number, reach of bounced light, seconds, rain.
    vec4 day;     // Direction to the sun even at night, then the fog density.
    vec4 eye;     // World position of the camera, then what it is in: 1 water, 2 lava, 3 snow.
    vec4 cell;    // The camera's block minus the camera, then one when the light grid holds lights.
};
layout(set = 0, binding = 4) uniform sampler2D depths;
layout(set = 0, binding = 5) uniform sampler2D fronts;
layout(set = 0, binding = 6) uniform sampler2D atlas;
layout(set = 0, binding = 7) uniform sampler2D shapes;
layout(set = 0, binding = 8) uniform sampler2D materials;
layout(set = 0, binding = 9) uniform sampler2D colors;
layout(set = 0, binding = 10) uniform sampler2D glass;
layout(set = 0, binding = 11) uniform sampler2D inputA;
layout(set = 0, binding = 12) uniform sampler2D inputB;
layout(set = 0, binding = 13) uniform sampler2D skyImage;
layout(set = 0, binding = 14) uniform sampler2D noiseImage;
#define LUT skyImage
#define NOISE noiseImage
//SKY

vec3 worldAt(vec2 uv, float depth) {
    float z = depth * 2.0 - 1.0;
    if (depth < 0.56) z /= 0.125; // The hand, see MC_HAND_DEPTH.
    vec4 v = projectionInverse * vec4(uv * 2.0 - 1.0, z, 1.0);
    return (viewInverse * vec4(v.xyz / v.w, 1.0)).xyz;
}

vec3 at(ivec2 p) { return worldAt((vec2(p) + 0.5) / vec2(textureSize(depths, 0)), texelFetch(depths, p, 0).r); }

vec3 unpackNormal(vec2 e) {
    e = e * 2.0 - 1.0;
    vec3 n = vec3(e.x, 1.0 - abs(e.x) - abs(e.y), e.y);
    float t = max(-n.y, 0.0);
    n.x += n.x >= 0.0 ? -t : t;
    n.z += n.z >= 0.0 ? -t : t;
    return normalize(n);
}

int materialAt(ivec2 p) { return int(texelFetch(materials, p, 0).a * 255.0 + 0.5) - 1; }
