#version 330 compatibility
// Only entities come here. Rays shade the terrain.
in vec2 uv;
uniform sampler2D tex;
layout(location = 0) out vec4 color;
void main() {
    vec4 c = texture(tex, uv);
    color = vec4(c.rgb, step(0.5, c.a));
}
