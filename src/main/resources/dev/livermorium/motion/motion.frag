#version 450
// Motion from the current pixel to the previous one, in render pixels along the target's own columns and rows.
// The game stores rows from the bottom up, so positive Y points up on screen.
layout(set=0,binding=0) uniform sampler2D source;  // Depth of the finished world.
layout(set=0,binding=1) uniform sampler2D terrain; // Depth right after the terrain was drawn.
layout(set=0,binding=2) uniform sampler2D before;  // Depth right before it.
layout(set=0,binding=3) uniform sampler2D opaque;  // Depth before water and everything else that is see-through.
layout(push_constant) uniform Camera {
    mat4 previous;  // Current clip space to the previous one.
    vec4 options;   // Depth of a point at infinity.
};
layout(location=0) in vec2 uv;
layout(location=0) out vec4 motion;

void main() {
    float d = textureLod(source, uv, 0.0).r;
    // Alpha keeps the depth for readers that need the nearest of several pixels.
    float ground = textureLod(terrain, uv, 0.0).r;
    bool sky = d <= 0.0;
    vec2 here = uv * 2.0 - 1.0;
    vec4 there = previous * vec4(here, sky ? options.x : d, 1.0);
    if (there.w <= 0.0) {
        motion = vec4(0.0, 0.0, 0.0, d);
        return;
    }
    // Everything else gets the camera's motion too. Known objects replace it later, see object.vert.
    // Water and glass stand still like terrain. The few moving things among them that are no objects are slow.
    bool known = sky || ground == d && ground != textureLod(before, uv, 0.0).r || d != textureLod(opaque, uv, 0.0).r;
    // One division keeps the small difference of two nearly equal positions exact.
    vec2 offset = (there.xy - here * there.w) / there.w;
    motion = vec4(offset * 0.5 * vec2(textureSize(source, 0)), known ? 1.0 : 0.0, d);
}
