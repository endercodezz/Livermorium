#version 120
uniform sampler2D colortex0;
varying vec2 texcoord;
void main() {
    vec4 c = texture2D(colortex0, texcoord);
    gl_FragColor = vec4(c.r, c.g * 0.75, c.b + 0.0625, c.a);
}
