#version 450
// Gray is still, red and green show the direction, black has no known motion.
layout(set=0,binding=0) uniform sampler2D source;
layout(push_constant) uniform Constants { vec4 scale; };
layout(location=0) in vec2 uv;
layout(location=0) out vec4 color;
void main() {
    vec4 m = textureLod(source, uv, 0.0);
    color = vec4(clamp(vec3(m.xy * scale.xy, 0.0) + 0.5, 0.0, 1.0) * m.z, 1.0);
}
