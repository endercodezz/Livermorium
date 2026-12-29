#version 120
uniform sampler2D colortex0;
varying vec2 texcoord;
#include "/lib/grade.glsl"
void main() {
    vec4 c = texture2D(colortex0, texcoord);
    gl_FragColor = vec4(c.rgb * vec3(RED, 1.0, 1.0), c.a);
}
