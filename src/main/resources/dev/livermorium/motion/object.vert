#version 450
// Each vertex of an object where it is and where it was one frame ago, relative to the camera of that frame.
layout(location=0) in vec3 position;
layout(location=1) in vec3 lastPosition;
layout(push_constant) uniform Cameras { mat4 current; mat4 last; };
layout(location=0) out vec4 now;
layout(location=1) out vec4 before;
void main() {
    now = current * vec4(position, 1.0);
    before = last * vec4(lastPosition, 1.0);
    gl_Position = now;
}
