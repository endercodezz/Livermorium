// Decode the game's packed terrain faces, matching core/terrain.vsh in 26.4 and 26.4.1.
layout(set=0, binding=1) uniform usamplerBuffer lvFaces;
// Pack block id for every block state, or -1. The client writes the state into a spare face word.
layout(set=0, binding=2) uniform isamplerBuffer lvBlocks;
layout(push_constant) uniform LvDraw { ivec4 block; vec4 offset; } lvDraw;
layout(location=0) in ivec3 lvChunk;
layout(location=2) in ivec2 lvStart;

struct LvTerrain {
    vec3 position; vec3 normal; vec4 tangent; vec4 color; vec2 uv; vec2 center; vec2 light; vec3 middle; int block;
};

vec4 lvCorner(int face, int corner, out float v) {
    int at = lvStart.y + face * 8 + corner * 2;
    v = uintBitsToFloat(texelFetch(lvFaces, at + 1).r);
    return uintBitsToFloat(texelFetch(lvFaces, at));
}

LvTerrain lvTerrain() {
    int corner = gl_VertexIndex & 3;
    int start = lvStart.x + (gl_VertexIndex >> 2) * 2;
    uvec4 first = texelFetch(lvFaces, start);
    uvec4 second = texelFetch(lvFaces, start + 1);
    vec4 data[4];
    vec4 v;
    for (int i = 0; i < 4; i++) data[i] = lvCorner(int(second.y), i, v[i]);
    vec3 origin = (vec3(ivec3(first.x, first.x >> 8, first.x >> 16) & 0xFF) - 7.0) / 15.0;
    LvTerrain t;
    t.position = origin + data[corner].xyz + vec3(lvChunk - lvDraw.block.xyz) + lvDraw.offset.xyz;
    vec3 e1 = data[1].xyz - data[0].xyz, e2 = data[2].xyz - data[0].xyz;
    vec3 n = cross(e1, e2);
    t.normal = n / max(length(n), 1e-6);

    vec2 d1 = vec2(data[1].w - data[0].w, v[1] - v[0]), d2 = vec2(data[2].w - data[0].w, v[2] - v[0]);
    float s = d1.x * d2.y - d2.x * d1.y < 0.0 ? -1.0 : 1.0;
    vec3 along = (e1 * d2.y - e2 * d1.y) * s, up = (e2 * d1.x - e1 * d2.x) * s;
    along = dot(along, along) > 0.0 ? normalize(along) : vec3(1.0, 0.0, 0.0);
    t.tangent = vec4(along, dot(cross(along, t.normal), up) < 0.0 ? -1.0 : 1.0);

    float shade = float((first.z >> (8 * corner)) & 0xFFu) / 255.0;
#ifndef LV_KEEP_SHADE
    // The game multiplies occlusion by a fixed brightness per direction. Packs light faces themselves.
    vec3 axis = abs(t.normal);
    if (axis.y > 0.99) shade /= t.normal.y > 0.0 ? 1.0 : 0.5;
    else if (axis.z > 0.99) shade /= 0.8;
    else if (axis.x > 0.99) shade /= 0.6;
    shade = min(shade, 1.0);
#endif
    vec3 tint = unpackUnorm4x8(first.y).yzw;
#ifdef LV_SEPARATE_AO
    t.color = vec4(tint, shade);
#else
    t.color = vec4(tint * shade, 1.0);
#endif
    t.uv = vec2(data[corner].w, v[corner]);
    t.center = 0.25 * vec2(data[0].w + data[1].w + data[2].w + data[3].w, dot(v, vec4(1.0)));
    uint light = ((corner >> 1) == 1 ? second.x : first.w) >> (16 * (corner & 1));
    t.light = vec2(light & 0xFFu, (light >> 8) & 0xFFu);
    // Models can be shifted inside their block by less than half a block.
    t.middle = floor(origin + 0.5) + 0.5 - origin - data[corner].xyz;
    int state = int(second.z);
    t.block = state >= 0 && state < textureSize(lvBlocks) ? texelFetch(lvBlocks, state).r : -1;
    return t;
}
