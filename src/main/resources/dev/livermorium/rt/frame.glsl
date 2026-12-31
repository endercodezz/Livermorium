// Camera-relative space, like the pack uniforms. Matches RayScene.kt.
layout(set = 0, binding = 0, std140) uniform Frame {
    mat4 projectionInverse;
    mat4 viewInverse;
    mat4 previousView;
    mat4 previousProjection;
    vec4 sun;     // Direction to the light, then the tangent of its angular radius.
    vec4 moved;   // Camera movement since the last frame, then one when history is invalid.
    vec4 options; // Frame number, occlusion radius, shadow rays, occlusion rays.
};
layout(set = 0, binding = 1) uniform sampler2D depths;

vec3 worldAt(ivec2 p, float depth) {
    vec2 uv = (vec2(p) + 0.5) / vec2(textureSize(depths, 0));
    vec4 view = projectionInverse * vec4(vec3(uv, depth) * 2.0 - 1.0, 1.0);
    return (viewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

vec3 at(ivec2 p) {
    p = clamp(p, ivec2(0), textureSize(depths, 0) - 1);
    return worldAt(p, texelFetch(depths, p, 0).r);
}

// The nearer neighbor on each axis keeps normals clean along silhouettes.
vec3 normalAt(ivec2 p, vec3 world) {
    vec3 l = world - at(p - ivec2(1, 0)), r = at(p + ivec2(1, 0)) - world;
    vec3 d = world - at(p - ivec2(0, 1)), u = at(p + ivec2(0, 1)) - world;
    // A neighbor beyond the border is the pixel itself.
    ivec2 last = textureSize(depths, 0) - 1;
    bool left = p.x == last.x || p.x > 0 && dot(l, l) < dot(r, r);
    bool down = p.y == last.y || p.y > 0 && dot(d, d) < dot(u, u);
    vec3 n = cross(left ? l : r, down ? d : u);
    n /= max(length(n), 1e-9);
    return dot(n, world) > 0.0 ? -n : n;
}
