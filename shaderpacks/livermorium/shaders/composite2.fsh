#version 330 compatibility
// Follows the brightness of the image, like an eye.
#include "/lib/common.glsl"
/* RENDERTARGETS: 10 */
uniform sampler2D colortex0, colortex10;
const bool colortex0MipmapEnabled = true;
layout(location = 0) out vec4 result;
void main() {
    float sum = 0.0;
    for (int y = 0; y < 5; y++) for (int x = 0; x < 5; x++) {
        vec3 c = textureLod(colortex0, (vec2(x, y) + 0.5) / 5.0, 6.0).rgb;
        sum += log(clamp(luma(c), 0.002, 30.0));
    }
    float wanted = clamp(0.20 / exp(sum / 25.0), 0.09, 4.0);
    // Dark places stay darker than bright ones.
    wanted = pow(wanted, 0.82);
    float old = texelFetch(colortex10, ivec2(0), 0).r;
    result = vec4(old > 0.0 ? mix(wanted, old, exp(-frameTime * 1.8)) : wanted, 0.0, 0.0, 1.0);
}
