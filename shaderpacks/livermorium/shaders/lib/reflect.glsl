// Looks up what a mirrored ray meets on the screen. The caller provides the depth image.
#if REFLECTION_QUALITY == 1
#define RAY_STEPS 12
#elif REFLECTION_QUALITY == 2
#define RAY_STEPS 20
#else
#define RAY_STEPS 40
#endif

vec3 onScreen(vec3 view) {
    vec4 clip = gbufferProjection * vec4(view, 1.0);
    return clip.xyz / clip.w * 0.5 + 0.5;
}

// Position on the screen and how certain the hit is.
vec3 follow(sampler2D depths, vec3 world, vec3 dir, float jitter) {
    vec3 from = (gbufferModelView * vec4(world, 1.0)).xyz, way = mat3(gbufferModelView) * dir;
    float reach = 220.0;
    if (way.z > 0.0) reach = min(reach, (-0.1 - from.z) / way.z * 0.95);
    if (reach <= 0.0) return vec3(0.0);
    vec3 a = onScreen(from), step1 = onScreen(from + way * reach) - a;
    // Stop at the edge of the screen.
    vec3 room = (mix(vec3(0.0), vec3(1.0), step(0.0, step1)) - a) / (abs(step1) + 1e-9) * sign(step1 + 1e-9);
    step1 *= min(1.0, min(room.x, room.y));
    float last = 0.0;
    for (int i = 0; i < RAY_STEPS; i++) {
        float t = pow((float(i) + 0.3 + 0.7 * jitter) / float(RAY_STEPS), 1.7);
        vec3 p = a + step1 * t;
        float there = textureLod(depths, p.xy, 0.0).r;
        if (there < p.z && there > 0.56) {
            float gap = straight(p.z) - straight(there);
            float room1 = straight(p.z) - straight(a.z + step1.z * last);
            if (gap < abs(room1) * 1.5 + 0.6) {
                float low = last, high = t;
                for (int j = 0; j < 5; j++) {
                    float middle = (low + high) * 0.5;
                    vec3 q = a + step1 * middle;
                    if (textureLod(depths, q.xy, 0.0).r < q.z) high = middle; else low = middle;
                }
                p = a + step1 * high;
                if (straight(p.z) - straight(textureLod(depths, p.xy, 0.0).r) > 1.5 + straight(p.z) * 0.02) { last = t; continue; }
                vec2 edge = smoothstep(vec2(0.0), vec2(0.08), p.xy) * smoothstep(vec2(1.0), vec2(0.92), p.xy);
                return vec3(p.xy, edge.x * edge.y);
            }
        }
        last = t;
    }
    return vec3(0.0);
}
