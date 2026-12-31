varying vec2 texcoord;
uniform sampler2D colortex0, depthtex0;
uniform sampler2DShadow shadowtex0;
uniform mat4 gbufferProjectionInverse, gbufferModelViewInverse, shadowModelView, shadowProjection;
uniform vec3 shadowLightPosition;
uniform float strength, rainStrength;
const int shadowMapResolution = 2048;
const float shadowDistance = 96.0;

#ifdef HARDWARE_RT
// The client's ray queries write light and ambient openness here before this program runs.
uniform sampler2D colortex7;
/* const int colortex7Format = RGBA16F; */
#endif

// Camera-relative world position.
vec3 worldAt(vec2 uv) {
    vec4 view = gbufferProjectionInverse * vec4(vec3(uv, texture2D(depthtex0, uv).r) * 2.0 - 1.0, 1.0);
    return (gbufferModelViewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

#ifdef VOXEL_RT
uniform usampler3D sunGrid;
uniform vec3 cameraPosition;

// Traverse the camera-centered grid one block boundary at a time.
// Only full cubes (exactly 1) block the ray. Skip the receiver cell and step all tied axes together at corners.
bool blocked(vec3 world, vec3 dir) {
    vec3 origin = world + fract(cameraPosition) + vec3(48.0);
    ivec3 cell = ivec3(floor(origin));
    vec3 delta = 1.0 / max(abs(dir), vec3(1e-6));
    vec3 edge = mix(fract(origin), 1.0 - fract(origin), step(vec3(0.0), dir)) * delta;
    for (int i = 0; i < 64; ++i) {
        float t = min(edge.x, min(edge.y, edge.z));
        if (t > 32.0) break;
        bvec3 advance = lessThanEqual(edge, vec3(t));
        cell += ivec3(sign(dir)) * ivec3(advance);
        edge += vec3(advance) * delta;
        if (any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, ivec3(96)))) break;
        if (texelFetch(sunGrid, cell, 0).r == 1u) return true;
    }
    return false;
}
#endif

void main() {
    vec4 base = texture2D(colortex0, texcoord);
    float depth = texture2D(depthtex0, texcoord).r;
    vec3 world = worldAt(texcoord);
    vec3 normal = cross(dFdx(world), dFdy(world));
    normal /= max(length(normal), 1e-6);
    if (dot(normal, world) > 0.0) normal = -normal;
    vec3 sun = normalize(mat3(gbufferModelViewInverse) * shadowLightPosition);
    float facing = dot(normal, sun);

    // Offset along the normal by about two shadow texels to avoid self-shadowing.
    vec4 position = shadowProjection * (shadowModelView * vec4(world + normal * 0.2, 1.0));
    vec3 p = position.xyz * 0.5 + 0.5;
    float visible = 0.0;
    for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) {
        visible += shadow2D(shadowtex0, vec3(p.xy + vec2(x, y) / 2048.0, p.z - 0.0002)).x;
    }
    visible = visible / 9.0 * smoothstep(0.0, 0.1, facing);
    float edge = max(abs(p.x - 0.5), abs(p.y - 0.5));
    visible = mix(visible, 1.0, smoothstep(0.42, 0.5, edge));
#ifdef VOXEL_RT
    if (depth < 1.0 && facing > 0.0 && sun.y > 0.02 && blocked(world + normal * 0.02, sun))
        visible = 0.0;
#endif
#ifdef HARDWARE_RT
    // The shadow map only holds entities here. Rays light the terrain at any distance.
    vec2 rays = texture2D(colortex7, texcoord).rg;
    visible = min(visible, rays.r);
#endif
    float light = mix(0.6, 1.05, visible);
    float weight = depth < 1.0 ? strength * smoothstep(0.02, 0.15, sun.y) * (1.0 - rainStrength) : 0.0;
    light = mix(1.0, light, weight);
#ifdef HARDWARE_RT
    if (depth < 1.0) light *= mix(1.0, mix(0.45, 1.0, rays.g), strength);
#endif
    gl_FragColor = vec4(base.rgb * light, base.a);
}
