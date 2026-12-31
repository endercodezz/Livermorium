varying vec2 uv;
#ifdef VOXEL_RT
uniform vec3 cameraPosition;
uniform int renderStage;
attribute vec4 at_midBlock;
layout(r32ui) uniform uimage3D sunVoxels;
#endif

void main() {
    gl_Position = ftransform();
    uv = gl_MultiTexCoord0.xy;
#ifdef VOXEL_RT
    if (renderStage == MC_RENDER_STAGE_TERRAIN_SOLID) {
        vec3 center = gl_Vertex.xyz + at_midBlock.xyz / 64.0 + fract(cameraPosition);
        ivec3 cell = ivec3(floor(center)) + ivec3(48);
        if (all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, ivec3(96))))
        {
            // Every vertex of a full cube is 32/64 of a block from its center on each axis.
            // One vertex elsewhere marks a slab, stair or fence, which only the shadow map can shape.
            bool corner = all(greaterThan(abs(at_midBlock.xyz), vec3(31.5)));
            imageAtomicOr(sunVoxels, cell, corner ? 1u : 2u);
        }
    }
#endif
}
