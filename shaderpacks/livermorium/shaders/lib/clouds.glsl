#if CLOUD_QUALITY == 1
#define CLOUD_STEPS 10
#elif CLOUD_QUALITY == 2
#define CLOUD_STEPS 18
#else
#define CLOUD_STEPS 32
#endif

// Share of the sunlight that passes the clouds above a point.
float cloudShade(vec3 world, vec3 sun) {
#if defined CLOUD_SHADOWS && CLOUD_QUALITY > 0 && !defined NETHER && !defined END
    float slope = max(sun.y, 0.08), thick = 0.0;
    for (int i = 0; i < 2; i++) {
        float h = mix(CLOUD_LOW, CLOUD_HIGH, 0.15 + 0.2 * float(i));
        if (world.y < h) thick += cloudDensity(world + sun * ((h - world.y) / slope), frameTimeCounter, WEATHER, false);
    }
    return mix(1.0, exp(-thick * 45.0), 0.75 * smoothstep(0.05, 0.2, sun.y));
#else
    return 1.0;
#endif
}
