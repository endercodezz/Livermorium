// Decode the game's packed terrain faces, matching core/terrain.vsh in 26.4 and 26.4.1.
layout(set=0, binding=1) uniform usamplerBuffer lvFaces;
// Pack block id for every block state, or -1, with the block's light level in the top byte.
// The client writes the state into a spare face word.
layout(set=0, binding=2) uniform isamplerBuffer lvBlocks;
layout(push_constant) uniform LvDraw { ivec4 block; vec4 offset; } lvDraw;
layout(location=0) in ivec3 lvChunk;
layout(location=2) in ivec2 lvStart;

struct LvTerrain {
    vec3 position; vec3 normal; vec4 tangent; vec4 color; vec2 uv; vec2 center; vec2 light; vec3 middle; int block; int glow;
};

vec4 lvCorner(int face, int corner, out float v) {
    int at = lvStart.y + face * 8 + corner * 2;
    v = uintBitsToFloat(texelFetch(lvFaces, at + 1).r);
    return uintBitsToFloat(texelFetch(lvFaces, at));
}

LvTerrain lvTerrain() {
    int corner = gl_VertexIndex & 3;
    vec4 data[4];
    vec4 v;
    vec3 tint;
    float shade;
    uint light;
    int state;
    vec3 origin;
    if (lvStart.y < 0) {
        // Arenas may start a 20-byte vertex on any word boundary.
        int base = lvStart.x + (gl_VertexIndex & ~3) * 5;
        uint tag = 0u;
        for (int i = 0; i < 4; i++) {
            int at = base + i * 5;
            uvec3 shifts = uvec3(0, 10, 20);
            uint highWord = texelFetch(lvFaces, at).r;
            uint lowWord = texelFetch(lvFaces, at + 1).r;
            tag |= ((highWord >> 30) | ((lowWord >> 30) << 2)) << (4 * i);
            uvec3 hi = (uvec3(highWord) >> shifts) & 1023u;
            uvec3 lo = (uvec3(lowWord) >> shifts) & 1023u;
            data[i].xyz = vec3(hi * 1024u + lo) / 32768.0 - 8.0;
            uint uv = texelFetch(lvFaces, at + 3).r;
            data[i].w = float(uv & 32767u) / 32768.0;
            v[i] = float((uv >> 16) & 32767u) / 32768.0;
        }
        // Occlusion is baked into RGB. Untagged geometry decodes to an unknown state.
        tint = unpackUnorm4x8(texelFetch(lvFaces, base + corner * 5 + 2).r).rgb;
        shade = 1.0;
        light = texelFetch(lvFaces, base + corner * 5 + 4).r;
        state = int(tag) - 1;
        origin = vec3(0);
    } else {
        int start = lvStart.x + (gl_VertexIndex >> 2) * 2;
        uvec4 first = texelFetch(lvFaces, start);
        uvec4 second = texelFetch(lvFaces, start + 1);
        for (int i = 0; i < 4; i++) data[i] = lvCorner(int(second.y), i, v[i]);
        origin = (vec3(ivec3(first.x, first.x >> 8, first.x >> 16) & 0xFF) - 7.0) / 15.0;
        shade = float((first.z >> (8 * corner)) & 0xFFu) / 255.0;
        tint = unpackUnorm4x8(first.y).yzw;
        light = ((corner >> 1) == 1 ? second.x : first.w) >> (16 * (corner & 1));
        state = int(second.z);
    }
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

#ifndef LV_KEEP_SHADE
    // The game multiplies occlusion by a fixed brightness per direction. Packs light faces themselves.
    vec3 axis = abs(t.normal);
    if (axis.y > 0.99) shade /= t.normal.y > 0.0 ? 1.0 : 0.5;
    else if (axis.z > 0.99) shade /= 0.8;
    else if (axis.x > 0.99) shade /= 0.6;
    shade = min(shade, 1.0);
#endif
#ifdef LV_SEPARATE_AO
    t.color = vec4(tint, shade);
#else
    t.color = vec4(tint * shade, 1.0);
#endif
    t.uv = vec2(data[corner].w, v[corner]);
    t.center = 0.25 * vec2(data[0].w + data[1].w + data[2].w + data[3].w, dot(v, vec4(1.0)));
    t.light = vec2(light & 0xFFu, (light >> 8) & 0xFFu);
    // Models can be shifted inside their block by less than half a block.
    t.middle = floor(origin + 0.5) + 0.5 - origin - data[corner].xyz;
    int entry = state >= 0 && state < textureSize(lvBlocks) ? texelFetch(lvBlocks, state).r : 0xFFFFFF;
    t.block = (entry << 8) >> 8;
    t.glow = (entry >> 24) & 15;
    if (lvStart.y < 0) {
        vec3 center = 0.25 * (data[0].xyz + data[1].xyz + data[2].xyz + data[3].xyz);
        t.middle = floor(center - t.normal * 0.001) + 0.5 - data[corner].xyz;
    }
    return t;
}
