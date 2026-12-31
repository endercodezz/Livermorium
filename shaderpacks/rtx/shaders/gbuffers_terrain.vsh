#version 330 compatibility
in vec4 mc_Entity;
in vec4 mc_midTexCoord;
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
    gl_Position = ftransform();
    uv = gl_MultiTexCoord0.xy;
    level = gl_MultiTexCoord1.xy;
    tint = gl_Color.rgb;
    normal = gl_Normal;
    tangent = at_tangent;
    place = gl_Vertex.xyz;
    tile = vec4(mc_midTexCoord.xy, abs(uv - mc_midTexCoord.xy));
    // The client packs the light level of a block above its material.
    float id = max(mc_Entity.x, 0.0);
    kind = vec2(mod(id, 256.0), floor(id / 256.0));
}
