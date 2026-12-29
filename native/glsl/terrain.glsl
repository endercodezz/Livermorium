// Decode the game's packed terrain faces, matching core/terrain.vsh in 26.4 and 26.4.1.
layout(set=0, binding=1) uniform usamplerBuffer lvFaces;
layout(push_constant) uniform LvDraw { ivec4 block; vec4 offset; } lvDraw;
layout(location=0) in ivec3 lvChunk;
layout(location=2) in ivec2 lvStart;

struct LvTerrain { vec3 position; vec3 normal; vec4 color; vec2 uv; vec2 center; };

vec4 lvCorner(int face, int corner, out float v) {
    int at = lvStart.y + face * 8 + corner * 2;
    v = uintBitsToFloat(texelFetch(lvFaces, at + 1).r);
    return uintBitsToFloat(texelFetch(lvFaces, at));
}

LvTerrain lvTerrain() {
    int corner = gl_VertexIndex & 3;
    int start = lvStart.x + (gl_VertexIndex >> 2) * 2;
    uvec4 first = texelFetch(lvFaces, start);
    int baked = int(texelFetch(lvFaces, start + 1).y);
    vec4 data[4];
    vec4 v;
    for (int i = 0; i < 4; i++) data[i] = lvCorner(baked, i, v[i]);
    vec3 origin = vec3(ivec3(first.x, first.x >> 8, first.x >> 16) & 0xFF) - 7.0;
    LvTerrain t;
    t.position = origin / 15.0 + data[corner].xyz + vec3(lvChunk - lvDraw.block.xyz) + lvDraw.offset.xyz;
    vec3 n = cross(data[1].xyz - data[0].xyz, data[2].xyz - data[0].xyz);
    t.normal = n / max(length(n), 1e-6);
    float shade = float((first.z >> (8 * corner)) & 0xFFu) / 255.0;
    t.color = vec4(unpackUnorm4x8(first.y).yzw * shade, 1.0);
    t.uv = vec2(data[corner].w, v[corner]);
    t.center = 0.25 * vec2(data[0].w + data[1].w + data[2].w + data[3].w, dot(v, vec4(1.0)));
    return t;
}
