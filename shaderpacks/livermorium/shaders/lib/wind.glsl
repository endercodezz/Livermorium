// Plants bend with their top, leaves tremble as a whole. The shadow program moves them the same way.
vec3 sway(vec3 world, vec3 center, int id, bool top, float open, float time, float rain) {
#ifdef WAVING_PLANTS
    float force = open * open * (1.0 + 1.2 * rain);
    float gust = 0.55 + 0.45 * sin(time * 0.55 + dot(world.xz, vec2(0.045, 0.031)));
    if (id == 2 || id == 9) {
        // Both halves of a tall plant share the phase of their column.
        float phase = dot(center.xz, vec2(0.61, 0.43));
        vec2 lean = vec2(sin(time * 1.9 + phase) + 0.35 * sin(time * 4.3 + phase * 2.1), cos(time * 1.5 + phase * 1.3));
        float reach = id == 9 ? (top ? 1.8 : 1.0) : (top ? 1.0 : 0.0);
        return vec3(lean.x, 0.0, lean.y * 0.6) * 0.075 * reach * gust * force;
    }
    if (id == 3) {
        vec3 p = world * vec3(1.1, 0.9, 1.3);
        return vec3(sin(time * 2.1 + p.x + p.y), sin(time * 1.7 + p.z + p.x) * 0.6, cos(time * 2.3 + p.z - p.y)) * 0.022 * gust * force;
    }
#endif
    return vec3(0.0);
}
