// Reconstruct camera-relative world coordinates from the reversed-Z buffer.
vec3 lvWorld(vec2 uv, float depth) {
    vec4 p = frame.inverseViewProjection * vec4(uv * 2.0 - 1.0, depth, 1.0);
    return p.xyz / max(p.w, 1e-6);
}

// Orthographic sunlight volume, 48 blocks across and 96 blocks deep.
vec3 lvLight(vec3 p) {
    vec3 right = vec3(frame.sun.y, -frame.sun.x, 0.0);
    return vec3(dot(p,right), p.z, -dot(p,frame.sun.xyz)) / vec3(48,48,96) + 0.5;
}
