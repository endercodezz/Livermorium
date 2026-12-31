// What a clear night and the End show in the sky.

vec3 milkyWay(vec3 dir, vec3 sun) {
    // The band turns with the sun.
    vec3 axis = normalize(vec3(sun.y * 0.6 + 0.3, 0.55, -sun.x * 0.6 - 0.2));
    float side = dot(dir, axis);
    float band = exp(-side * side * 14.0);
    if (band < 0.02) return vec3(0.0);
    float dust = noise3(dir * 5.0) * 0.5 + noise3(dir * 11.0 + 3.0) * 0.3 + noise3(dir * 24.0 + 7.0) * 0.2;
    float lane = smoothstep(0.35, 0.6, noise3(dir * 7.0 + 19.0) + abs(side) * 1.6);
    vec3 tone = mix(vec3(0.35, 0.42, 0.75), vec3(0.85, 0.62, 0.55), smoothstep(0.35, 0.65, dust));
    return tone * band * dust * dust * lane * 0.02;
}

// One streak every few seconds somewhere above.
vec3 shootingStar(vec3 dir, float time) {
    float slot = floor(time / 7.0), t = fract(time / 7.0) * 7.0;
    vec4 r = textureLod(NOISE, (vec2(mod(slot, 251.0), 13.0) + 0.5) / 256.0, 0.0);
    if (t > 0.7 || r.w > 0.6) return vec3(0.0);
    float turn = r.x * 2.0 * PI;
    vec3 from = normalize(vec3(cos(turn), 0.6 + r.y * 0.8, sin(turn)));
    vec3 way = normalize(cross(from, vec3(r.z - 0.5, 0.4, r.y - 0.5)));
    way = way.y > 0.0 ? -way : way;
    vec3 head = normalize(from + way * t * 0.55);
    float along = dot(dir - head, -way);
    float away = length(dir - head + way * clamp(along, 0.0, 0.16));
    float tail = 1.0 - clamp(along / 0.16, 0.0, 1.0);
    return vec3(0.8, 0.9, 1.0) * smoothstep(0.0022, 0.0004, away) * tail * tail * smoothstep(0.7, 0.35, t) * 0.8;
}

// Curtains of light: thin winding bands, smeared upward.
float curtain(vec2 p, float time) {
    float bend = noise2(p * 0.7 + time * 0.012) * 3.2 + noise2(p * 1.9 - time * 0.02) * 0.9;
    float band = 1.0 - abs(sin(p.x * 0.9 + p.y * 0.35 + bend * 1.7));
    float rays = 0.55 + 0.45 * noise2(vec2(p.x * 9.0 + bend * 5.0, p.y * 9.0 + time * 0.25));
    return pow(band, 7.0) * rays * smoothstep(0.42, 0.75, noise2(p * 0.45 + 31.0 + time * 0.008));
}

vec3 aurora(vec3 dir, float time, float jitter) {
    if (dir.y < 0.03) return vec3(0.0);
    vec3 sum = vec3(0.0);
    const int STEPS = 14;
    for (int i = 0; i < STEPS; i++) {
        float h = (float(i) + jitter) / float(STEPS);
        vec2 p = dir.xz / (dir.y + 0.12) * (1.0 + h * 0.55) * 1.6;
        // Green below, violet above.
        vec3 tone = mix(vec3(0.10, 1.0, 0.42), vec3(0.55, 0.18, 0.95), smoothstep(0.1, 0.85, h));
        sum += tone * curtain(p, time) * exp(-h * 2.6) * smoothstep(0.0, 0.12, h);
    }
    return sum / float(STEPS) * 0.55 * smoothstep(0.03, 0.28, dir.y);
}

vec3 nebula(vec3 dir, float time) {
    vec3 p = dir * 2.4 + vec3(0.0, time * 0.004, 0.0);
    vec3 bend = vec3(noise3(p + 3.0), noise3(p + 11.0), noise3(p + 23.0)) * 1.8;
    float a = noise3(p + bend) * 0.6 + noise3(p * 2.3 + bend * 1.7) * 0.4;
    float b = noise3(p * 1.4 - bend + 40.0);
    float veil = smoothstep(0.42, 0.85, a);
    return (mix(vec3(0.42, 0.10, 0.75), vec3(0.10, 0.35, 0.80), smoothstep(0.35, 0.7, b)) * veil * veil
        + vec3(1.0, 0.45, 0.85) * pow(veil, 6.0) * 0.5) * 0.17;
}
