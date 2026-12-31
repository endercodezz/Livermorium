#version 330 compatibility
out vec2 uv;
out vec2 level;
out vec4 tint;
out vec3 place;
uniform mat4 gbufferModelViewInverse;
void main() {
    gl_Position = ftransform();
    uv = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
    level = gl_MultiTexCoord1.xy;
    tint = gl_Color;
    place = (gbufferModelViewInverse * (gl_ModelViewMatrix * gl_Vertex)).xyz;
}
