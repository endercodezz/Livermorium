#version 450
// The motion image in the two channels that DLSS and FSR 3.1 read, see motion.frag.
layout(set=0,binding=0) uniform sampler2D source;
layout(push_constant) uniform Constants { vec4 options; }; // Depth of the nearest world surface.
layout(location=0) out vec2 motion;

void main() {
    vec4 moved = texelFetch(source, ivec2(gl_FragCoord.xy), 0);
    // A pack draws the hand closer than any block can be. It hangs on the camera.
    motion = moved.a > options.x ? vec2(0.0) : moved.xy;
}
