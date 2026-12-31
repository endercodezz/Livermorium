// Colored lamp light. A grid around the camera carries the color of nearby lamps through open air.
// The game's own light level sets how bright it is, so light keeps its shape everywhere.
const ivec3 GRID = ivec3(128, 64, 128);

// Position in cells for a camera-relative point.
vec3 cellAt(vec3 place) { return place + fract(cameraPosition) + vec3(GRID / 2); }

#if defined COLORED_LIGHT && defined READ_GLOW
uniform sampler3D glowFieldEven, glowFieldOdd;
vec3 lampColor(vec3 place, vec3 n) {
    vec3 at = cellAt(place + n * 0.55);
    vec3 uv = at / vec3(GRID);
    vec3 c = frameCounter % 2 == 0 ? textureLod(glowFieldOdd, uv, 0.0).rgb : textureLod(glowFieldEven, uv, 0.0).rgb;
    float most = max(c.r, max(c.g, c.b));
    vec3 edge = abs(uv - 0.5) * 2.0;
    float known = smoothstep(0.00002, 0.0006, most) * smoothstep(1.0, 0.85, max(edge.x, max(edge.y, edge.z)));
    return mix(lamp(20), c / max(most, 1e-6), known);
}
#else
vec3 lampColor(vec3 place, vec3 n) { return lamp(20); }
#endif

// For surfaces drawn after the opaque image is lit: glass, particles and slimes.
vec3 forwardLight(vec3 place, vec2 level) {
    return (skyLight() * 0.9 + sunLight() * 0.35) * skyShare(level.y) + lampColor(place, vec3(0.0)) * lampShare(level.x) + 0.01 + nightVision * 0.4;
}
