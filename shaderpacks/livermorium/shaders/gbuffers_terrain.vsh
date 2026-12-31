#version 330 compatibility
#include "/lib/common.glsl"
#include "/lib/wind.glsl"
in vec4 mc_Entity;
in vec4 mc_midTexCoord;
in vec4 at_midBlock;
in vec4 at_tangent;
out vec2 uv;
out vec2 level;
out vec3 tint;
out vec3 normal;
out vec4 tangent;
out vec3 place;
flat out vec4 tile;
flat out vec2 kind;
void main() {
    uv = gl_MultiTexCoord0.xy;
    level = lightLevels(gl_MultiTexCoord1.xy);
    tint = gl_Color.rgb;
    normal = gl_Normal;
    tangent = at_tangent;
    int id = max(int(mc_Entity.x), 0);
    vec3 world = gl_Vertex.xyz + cameraPosition;
    place = gl_Vertex.xyz + sway(world, world + at_midBlock.xyz / 64.0, id, uv.y < mc_midTexCoord.y, level.y, frameTimeCounter, rainStrength);
    gl_Position = gl_ProjectionMatrix * (gl_ModelViewMatrix * vec4(place, 1.0));
    // Corners between blocks get less light. The contact shading adds the finer part.
    level *= mix(1.0, sqrt(gl_Color.a), id == 2 || id == 9 || id == 10 ? 0.0 : 0.75);
    tile = vec4(mc_midTexCoord.xy, abs(uv - mc_midTexCoord.xy));
    kind = vec2(id, at_midBlock.w);
}
