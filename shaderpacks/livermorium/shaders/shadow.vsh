#version 430 compatibility
#include "/lib/common.glsl"
#include "/lib/shadow.glsl"
#include "/lib/wind.glsl"
#include "/lib/lamps.glsl"
in vec4 mc_Entity;
in vec4 mc_midTexCoord;
in vec4 at_midBlock;
out vec2 uv;
out vec3 tint;
flat out int kind;
#ifdef COLORED_LIGHT
uniform int renderStage;
layout(r32ui) uniform uimage3D lampCells;
#endif

void main() {
    uv = gl_MultiTexCoord0.xy;
    tint = gl_Color.rgb;
    kind = int(mc_Entity.x);
    vec4 place = gl_Vertex;
    if (kind == 2 || kind == 9 || kind == 3) {
        vec3 world = place.xyz + cameraPosition;
        place.xyz += sway(world, world + at_midBlock.xyz / 64.0, kind, uv.y < mc_midTexCoord.y, lightLevels(gl_MultiTexCoord1.xy).y,
            frameTimeCounter, rainStrength);
    }
    gl_Position = gl_ProjectionMatrix * (gl_ModelViewMatrix * place);
    gl_Position.xyz = squeezed(gl_Position.xyz);
#ifdef COLORED_LIGHT
    int glow = int(at_midBlock.w + 0.5);
    // Every corner of a full cube is half a block from its center. Lamps of any shape count.
    bool cube = all(greaterThan(abs(at_midBlock.xyz), vec3(31.5)));
    if (glow > 0 || (cube && renderStage == MC_RENDER_STAGE_TERRAIN_SOLID)) {
        ivec3 cell = ivec3(floor(cellAt(gl_Vertex.xyz + at_midBlock.xyz / 64.0)));
        if (all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, GRID)))
            imageAtomicMax(lampCells, cell, glow > 0 ? uint(16 * max(kind, 1) + glow) : 1u);
    }
#endif
}
