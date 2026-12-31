#version 450
layout(set=0,binding=0) uniform sampler2D source; // Depth with every opaque object.
layout(location=0) in vec4 now;
layout(location=1) in vec4 before;
layout(location=0) out vec4 motion;
void main() {
    float z = gl_FragCoord.z;
    // Keeps the surface that is really in front. It also drops the holes of cut-out textures, which have something else
    // behind them. The game pulls some layers toward the camera by 1/4096, so allow twice that.
    float slack = z / 2048.0 + fwidth(z) * 0.1;
    if (before.w <= 0.0 || abs(texelFetch(source, ivec2(gl_FragCoord.xy), 0).r - z) > slack) discard;
    // Two equal quotients can still differ by rounding once the driver fuses them. Still objects must give exactly zero.
    vec2 offset = before == now ? vec2(0.0) : before.xy / before.w - now.xy / now.w;
    motion = vec4(offset * 0.5 * vec2(textureSize(source, 0)), 1.0, 1.0);
}
