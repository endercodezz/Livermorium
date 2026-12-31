#version 430 compatibility
// Spreads lamp colors one cell per frame. Two images take turns as source and target.
#include "/lib/common.glsl"
#include "/lib/lamps.glsl"
layout(local_size_x = 8, local_size_y = 8, local_size_z = 8) in;
const ivec3 workGroups = ivec3(16, 8, 16);
uniform usampler3D lampGrid;
uniform sampler3D glowFieldEven, glowFieldOdd;
layout(rgba16f) writeonly uniform image3D glowEven;
layout(rgba16f) writeonly uniform image3D glowOdd;

vec3 before(ivec3 cell) {
    if (any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, GRID))) return vec3(0.0);
    return frameCounter % 2 == 0 ? texelFetch(glowFieldEven, cell, 0).rgb : texelFetch(glowFieldOdd, cell, 0).rgb;
}

void main() {
    ivec3 cell = ivec3(gl_GlobalInvocationID);
    uint found = texelFetch(lampGrid, cell, 0).r;
    vec3 light = vec3(0.0);
    if (found > 15u) {
        float level = float(found & 15u) / 15.0;
        light = lamp(int(found >> 4u)) * level * level;
    } else if (found == 0u) {
        // The grid moves with the camera in whole blocks.
        ivec3 old = cell + ivec3(floor(cameraPosition) - floor(previousCameraPosition));
        light = before(old + ivec3(1, 0, 0)) + before(old - ivec3(1, 0, 0)) + before(old + ivec3(0, 1, 0))
            + before(old - ivec3(0, 1, 0)) + before(old + ivec3(0, 0, 1)) + before(old - ivec3(0, 0, 1));
        light /= 6.15;
    }
    if (frameCounter % 2 == 0) imageStore(glowOdd, cell, vec4(light, 1.0));
    else imageStore(glowEven, cell, vec4(light, 1.0));
}
