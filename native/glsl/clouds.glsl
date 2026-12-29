// Clouds the game packs into cells, see core/clouds.vsh in 26.4 and 26.4.1.
layout(set=0, binding=1) uniform isamplerBuffer lvTags;
layout(std140, set=0, binding=2) uniform LvTransform { vec4 lvCloudColor; vec3 lvCloudOffset; vec3 lvCellSize; };

vec4 lvVertex; vec4 lvTexCoord; vec4 lvLightCoord; vec3 lvNormal; vec4 lvColor;
vec4 lv_mc_midTexCoord; vec4 lv_at_tangent;
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_at_midBlock = vec4(0.0);

ivec4 lvFindIds() { return ivec4(-1, -1, 0, 0); }
vec4 lvFindOverlay() { return vec4(0.0); }
// Down, up, north, south, west, east.
void lvLoad() {
    int first = gl_VertexIndex / 4 * 3, corner = gl_VertexIndex % 4;
    int flags = texelFetch(lvTags, first + 2).r, side = flags & 7;
    vec3 cell = vec3(texelFetch(lvTags, first).r << 1 | flags >> 7 & 1, 0, texelFetch(lvTags, first + 1).r << 1 | flags >> 6 & 1);
    bool inside = (flags & 16) != 0;
    if (inside) corner = 3 - corner;
    int axis = side < 2 ? 1 : side < 4 ? 2 : 0;
    bool high = side == 1 || side == 3 || side == 5;
    // Bit masks of the corners, packed the way the game orders them.
    int bit = side * 4 + corner;
    vec3 point = vec3(0xF03CC3 >> bit & 1, 0x6666F0 >> bit & 1, 0xC3F066 >> bit & 1);
    lvVertex = vec4((point + cell) * lvCellSize + lvCloudOffset, 1.0);
    lvNormal = vec3(0.0);
    lvNormal[axis] = high != inside ? 1.0 : -1.0;
    float shade = (flags & 32) != 0 || side == 1 ? 1.0 : side == 0 ? 0.7 : side < 4 ? 0.8 : 0.9;
    lvColor = vec4(lvCloudColor.rgb * shade, lvCloudColor.a);
    // The client binds a white image, because the game's cloud image only says where clouds are.
    lvTexCoord = vec4(0.5, 0.5, 0.0, 1.0);
    lvLightCoord = vec4(0.0, 240.0, 0.0, 1.0);
    lv_mc_midTexCoord = lvTexCoord;
    lv_at_tangent = vec4(axis == 0 ? vec3(0.0, 0.0, 1.0) : vec3(1.0, 0.0, 0.0), 1.0);
}
