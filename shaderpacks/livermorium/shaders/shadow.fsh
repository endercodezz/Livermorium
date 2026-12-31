#version 330 compatibility
in vec2 uv;
in vec3 tint;
flat in int kind;
uniform sampler2D tex;
layout(location = 0) out vec4 color;
void main() {
    // Water is lit through, and the composite program draws its caustics.
    if (kind == 1) discard;
    vec4 c = texture(tex, uv);
    color = vec4(c.rgb * tint, c.a);
}
