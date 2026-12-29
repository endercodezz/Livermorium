// Splat visible depth samples into a light-space depth attachment.
const vec2 corners[6] = vec2[6](vec2(-1,-1),vec2(1,-1),vec2(1,1),
                              vec2(-1,-1),vec2(1,1),vec2(-1,1));
void main() {
    int i = gl_VertexIndex / 6;
    vec2 uv = (vec2(i % 256, i / 256) + 0.5) / vec2(256,144);
    float depth = textureLod(depthtex0, uv, 0.0).r;
    vec3 p = lvLight(lvWorld(uv, depth));
    vec2 offset = corners[gl_VertexIndex % 6] * (2.4 / 512.0);
    gl_Position = depth <= 0.0 ? vec4(2.0,2.0,2.0,1.0) : vec4(p.xy * 2.0 - 1.0 + offset, p.z, 1.0);
}
