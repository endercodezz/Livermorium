#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_buffer_reference_uvec2 : require
#extension GL_EXT_nonuniform_qualifier : require
layout(set = 0, binding = 1) uniform accelerationStructureEXT scene;
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Mesh { uvec4 v[]; };
layout(set = 0, binding = 2, std430) readonly buffer Sections { uvec2 sections[]; };
struct Lamp { vec4 place; vec4 kind; }; // Position from the camera's block and material, then reach and size.
layout(set = 0, binding = 3, std430) readonly buffer Lights { Lamp lamps[512]; uint cells[]; };

// Textures of objects. Zero in a face means the block atlas, so the first one here is one.
layout(set = 0, binding = 17) uniform sampler2D skins[64];
const uint OBJECT = 0x100u, OWN = 0x200u;
// Skip the player behind the camera. For rays that start inside that body.
bool ghost = false;

vec4 paint(uint kind, vec2 uv, float lod) {
    uint skin = kind & 255u;
    return skin == 0u ? textureLod(atlas, uv, lod) : textureLod(skins[nonuniformEXT(min(skin, 64u) - 1u)], uv, lod);
}

// Two triangles per face: 0 1 2 and 2 3 0.
ivec3 corners(int triangle) { return (triangle >> 1) * 5 + ((triangle & 1) == 0 ? ivec3(0, 1, 2) : ivec3(2, 3, 0)); }

vec2 uvAt(Mesh mesh, ivec3 c, vec2 b) {
    return unpackUnorm2x16(mesh.v[c.x].w) * (1.0 - b.x - b.y) + unpackUnorm2x16(mesh.v[c.y].w) * b.x + unpackUnorm2x16(mesh.v[c.z].w) * b.y;
}

// Solid terrain is opaque to the hardware. Only cut-out faces and objects come back for an alpha test.
#define FOLLOW(ray) while (rayQueryProceedEXT(ray)) { \
    if (rayQueryGetIntersectionTypeEXT(ray, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue; \
    Mesh mesh = Mesh(sections[rayQueryGetIntersectionInstanceCustomIndexEXT(ray, false)]); \
    int triangle = rayQueryGetIntersectionPrimitiveIndexEXT(ray, false); \
    uint kind = mesh.v[(triangle >> 1) * 5 + 4].w; \
    if (ghost && (kind & OWN) != 0u) continue; \
    vec2 uv = uvAt(mesh, corners(triangle), rayQueryGetIntersectionBarycentricsEXT(ray, false)); \
    if (paint(kind, uv, 0.0).a >= 0.5) rayQueryConfirmIntersectionEXT(ray); }

bool blocked(vec3 origin, vec3 dir, float reach) {
    rayQueryEXT ray;
    rayQueryInitializeEXT(ray, scene, gl_RayFlagsTerminateOnFirstHitEXT, 0xFFu, origin, 0.0, dir, reach);
    FOLLOW(ray)
    return rayQueryGetIntersectionTypeEXT(ray, true) != gl_RayQueryCommittedIntersectionNoneEXT;
}

struct Hit { float t; vec3 albedo; vec3 normal; vec2 light; int id; float glow; bool object; };

// The nearest surface, or a negative distance.
Hit seek(vec3 origin, vec3 dir, float reach, float spread) {
    Hit hit;
    hit.t = -1.0;
    rayQueryEXT ray;
    rayQueryInitializeEXT(ray, scene, gl_RayFlagsNoneEXT, 0xFFu, origin, 0.0, dir, reach);
    FOLLOW(ray)
    if (rayQueryGetIntersectionTypeEXT(ray, true) == gl_RayQueryCommittedIntersectionNoneEXT) return hit;
    hit.t = rayQueryGetIntersectionTEXT(ray, true);
    Mesh mesh = Mesh(sections[rayQueryGetIntersectionInstanceCustomIndexEXT(ray, true)]);
    int triangle = rayQueryGetIntersectionPrimitiveIndexEXT(ray, true);
    ivec3 c = corners(triangle);
    uvec4 info = mesh.v[(triangle >> 1) * 5 + 4];
    vec3 a = uintBitsToFloat(mesh.v[c.x].xyz);
    vec3 n = cross(uintBitsToFloat(mesh.v[c.y].xyz) - a, uintBitsToFloat(mesh.v[c.z].xyz) - a);
    n /= max(length(n), 1e-9);
    hit.normal = dot(n, dir) > 0.0 ? -n : n;
    float lod = clamp(log2(max(hit.t * spread * 16.0, 1.0)), 0.0, 4.0);
    vec3 texel = paint(info.w, uvAt(mesh, c, rayQueryGetIntersectionBarycentricsEXT(ray, true)), lod).rgb;
    hit.albedo = toLinear(texel * unpackUnorm4x8(info.x).rgb);
    hit.light = unpackUnorm2x16(info.y);
    hit.id = int(info.z & 255u);
    hit.object = (info.w & OBJECT) != 0u;
    hit.glow = float(info.z >> 8) / 15.0;
    if (hit.glow > 0.0 && hit.id != 4) hit.glow *= smoothstep(0.5, 0.92, max(texel.r, max(texel.g, texel.b)));
    return hit;
}

// Light leaving a surface that a ray found. The game's own light levels stand in for further bounces.
// Lamps count only where they are looked at, because every surface also samples them directly.
vec3 radiance(Hit hit, vec3 p, float lampShare) {
    vec3 q = p + hit.normal * 0.003;
    float facing = dot(hit.normal, sun.xyz);
    if (hit.id == 2 || hit.id == 3) facing = max(facing, 0.35);
    vec3 light = skyLight() * hit.light.y * hit.light.y * (0.72 + 0.28 * hit.normal.y) + lamp(20) * pow(hit.light.x, 4.0) * 1.3 + 0.0012;
    vec3 beam = sunLight();
    if (facing > 0.0 && hit.light.y > 0.01 && beam.r + beam.b > 1e-4 && !blocked(q, sun.xyz, 256.0)) light += beam * facing;
    float shine = hit.id == 4 ? 5.0 : 5.0 * lampShare;
    return hit.albedo * light + hit.albedo * mix(vec3(1.0), lamp(hit.id), 0.35) * hit.glow * hit.glow * shine;
}

uint seed;
float random() {
    // PCG by Melissa O'Neill, one 32-bit step.
    seed = seed * 747796405u + 2891336453u;
    uint word = ((seed >> ((seed >> 28u) + 4u)) ^ seed) * 277803737u;
    return float((word >> 22u) ^ word) / 4294967296.0;
}

mat3 basis(vec3 n) {
    vec3 t = normalize(cross(abs(n.y) < 0.9 ? vec3(0, 1, 0) : vec3(1, 0, 0), n));
    return mat3(t, cross(n, t), n);
}

// One of the lamps near this point, chosen by how much it adds, with its shadow.
vec3 lampLight(vec3 p, vec3 n) {
    if (cell.w == 0.0) return vec3(0.0);
    vec3 q = p - cell.xyz;
    ivec3 c = ivec3(floor((q + 64.0) / 8.0));
    if (any(lessThan(c, ivec3(0))) || any(greaterThan(c, ivec3(15)))) return vec3(0.0);
    int base = ((c.z * 16 + c.y) * 16 + c.x) * 16;
    int count = min(int(cells[base]), 15);
    float total = 0.0;
    vec3 chosen = vec3(0.0), target = vec3(0.0);
    float weight = 0.0, size = 0.0;
    for (int i = 1; i <= count; i++) {
        Lamp l = lamps[min(cells[base + i], 511u)];
        vec3 d = l.place.xyz - q;
        float d2 = dot(d, d), reach = l.kind.x;
        float edge = max(1.0 - pow(d2 / (reach * reach), 2.0), 0.0);
        // Wrapped a little, because lamps are not points.
        float facing = max((dot(n, d) / sqrt(max(d2, 1e-6)) + 0.12) / 1.12, 0.0);
        vec3 add = lamp(int(l.place.w)) * facing * edge * edge * reach * 0.42 / (d2 + 0.6);
        float w = luma(add);
        if (w <= 0.0) continue;
        total += w;
        if (random() * total <= w) { chosen = add; weight = w; target = l.place.xyz; size = l.kind.y; }
    }
    if (weight <= 0.0) return vec3(0.0);
    vec3 way = target + (vec3(random(), random(), random()) - 0.5) * 0.36 - q;
    float far1 = length(way);
    // Stop in front of the lamp's own model.
    if (far1 > size && blocked(p, way / far1, far1 - size)) return vec3(0.0);
    return chosen * total / weight;
}
