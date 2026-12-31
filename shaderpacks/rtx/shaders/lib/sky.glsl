// Atmosphere, clouds and water shared by the pack programs and the ray programs.
// The includer defines LUT and NOISE, the sky image and the repeating noise image.
#define PI 3.14159265
#define LUT_SIZE 128.0

float saturate1(float x) { return clamp(x, 0.0, 1.0); }
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 toLinear(vec3 c) { return c * (c * (c * 0.305306 + 0.682171) + 0.012523); }

// The bottom row of the sky image holds light colors instead of directions.
vec3 sunLight() { return texelFetch(LUT, ivec2(0, 0), 0).rgb; }
vec3 skyLight() { return texelFetch(LUT, ivec2(1, 0), 0).rgb; }

vec2 skyUv(vec3 dir, vec3 sun) {
    vec2 flat1 = dir.xz / max(length(dir.xz), 1e-5), east = sun.xz / max(length(sun.xz), 1e-5);
    float turn = acos(clamp(dot(flat1, east), -1.0, 1.0)) / PI;
    float rise = asin(clamp(dir.y, -1.0, 1.0)) / (0.5 * PI);
    float v = 0.5 + 0.5 * sign(rise) * sqrt(abs(rise));
    return vec2(mix(0.5, LUT_SIZE - 0.5, turn), mix(1.5, LUT_SIZE - 0.5, v)) / LUT_SIZE;
}

vec3 skyDirection(vec2 pixel, vec3 sun) {
    float turn = (pixel.x - 0.5) / (LUT_SIZE - 1.0) * PI;
    float v = (pixel.y - 1.5) / (LUT_SIZE - 2.0) * 2.0 - 1.0;
    float rise = sign(v) * v * v * 0.5 * PI;
    vec2 east = sun.xz / max(length(sun.xz), 1e-5);
    vec2 side = vec2(-east.y, east.x);
    return vec3((east * cos(turn) + side * sin(turn)) * cos(rise), sin(rise)).xzy;
}

vec3 skyAt(vec3 dir, vec3 sun) { return textureLod(LUT, skyUv(dir, sun), 0.0).rgb; }

float forward(float mu, float g) {
    float k = 1.0 + g * g - 2.0 * g * mu;
    return (1.0 - g * g) / (4.0 * PI * k * sqrt(k));
}

float noise3(vec3 p) {
    vec3 cell = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    vec2 uv = cell.xy + f.xy + 0.5 + vec2(37.0, 17.0) * cell.z;
    return mix(textureLod(NOISE, uv / 256.0, 0.0).x, textureLod(NOISE, (uv + vec2(37.0, 17.0)) / 256.0, 0.0).x, f.z);
}

float noise2(vec2 p) {
    vec2 cell = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return textureLod(NOISE, (cell + f + 0.5) / 256.0, 0.0).y;
}

#define CLOUD_LOW 260.0
#define CLOUD_HIGH 400.0

float cloudDensity(vec3 p, float time, float rain, bool fine) {
    float h = (p.y - CLOUD_LOW) / (CLOUD_HIGH - CLOUD_LOW);
    if (h <= 0.0 || h >= 1.0) return 0.0;
    p.x += time * 5.0;
    vec2 q = p.xz / 420.0;
    float cover = noise2(q) * 0.55 + noise2(q * 2.3 + 7.1) * 0.3 + noise2(q * 5.1 + 3.7) * 0.15;
    cover = smoothstep(mix(0.5, 0.28, rain), mix(0.8, 0.62, rain), cover);
    // Flat bases and round tops.
    float shape = cover * smoothstep(0.0, 0.12, h) * (1.0 - smoothstep(0.25 + 0.55 * cover, 0.45 + 0.6 * cover, h));
    if (shape <= 0.01) return 0.0;
    float puff = noise3(p / 38.0) * 0.6 + noise3(p / 17.0 + 11.0) * 0.4;
    if (fine) puff = puff * 0.75 + noise3(p / 7.3 + 5.0) * 0.25;
    return max(shape - puff * 0.62 * (1.0 - 0.35 * shape), 0.0) * 0.12;
}

// Light scattered toward the viewer, then the share of the background that remains.
vec4 clouds(vec3 eye, vec3 dir, vec3 sun, float time, float rain, float reach, float jitter, int steps) {
    float low = (CLOUD_LOW - eye.y) / dir.y, high = (CLOUD_HIGH - eye.y) / dir.y;
    float from = max(min(low, high), 0.0), to = min(max(low, high), reach);
    if (abs(dir.y) < 0.004 || to <= from || from > 5000.0) return vec4(0.0, 0.0, 0.0, 1.0);
    to = min(to, from + 900.0);
    vec3 light = sunLight(), fill = skyLight();
    float mu = dot(dir, sun);
    float phase = mix(forward(mu, 0.75), forward(mu, -0.15), 0.55) * 4.0 * PI;
    float pace = (to - from) / float(steps);
    vec3 sum = vec3(0.0);
    float left = 1.0;
    for (int i = 0; i < steps; i++) {
        vec3 p = eye + dir * (from + pace * (float(i) + jitter));
        float density = cloudDensity(p, time, rain, true);
        if (density <= 0.0) continue;
        float shade = 0.0, reachUp = 9.0;
        for (int j = 0; j < 4; j++) {
            shade += cloudDensity(p + sun * reachUp, time, rain, false) * reachUp;
            reachUp *= 1.9;
        }
        float h = saturate1((p.y - CLOUD_LOW) / (CLOUD_HIGH - CLOUD_LOW));
        float beam = exp(-shade * 1.1) + 0.35 * exp(-shade * 0.28);
        vec3 glow = light * beam * phase * 0.24 + fill * (0.45 + 0.75 * h);
        float pass1 = exp(-density * pace);
        sum += left * (1.0 - pass1) * glow;
        left *= pass1;
        if (left < 0.02) { left = 0.0; break; }
    }
    // Far clouds melt into the horizon.
    float near1 = exp(-from / 2600.0);
    return vec4(sum * near1, mix(1.0, left, near1));
}

vec3 stars(vec3 dir) {
    vec3 p = dir * 170.0, cell = floor(p);
    vec4 r = textureLod(NOISE, (cell.xy + cell.z * vec2(41.0, 23.0) + 0.5) / 256.0, 0.0);
    float spot = smoothstep(0.45, 0.0, length(fract(p) - 0.5));
    return mix(vec3(0.7, 0.8, 1.0), vec3(1.0, 0.85, 0.7), r.y) * step(0.985, r.x) * spot * r.z * 0.22;
}

// Sharp crests from a few turned waves, each dragged along by the one before.
float waveHeight(vec2 p, float time) {
    float angle = 0.7, scale = 0.85, speed = 1.3, weight = 1.0, sum = 0.0, total = 0.0;
    for (int i = 0; i < 7; i++) {
        vec2 d = vec2(sin(angle), cos(angle));
        float x = dot(d, p) * scale + time * speed;
        float wave = exp(sin(x) - 1.0);
        p -= d * wave * cos(x) * weight * 0.24;
        sum += wave * weight;
        total += weight;
        weight *= 0.78;
        scale *= 1.37;
        speed *= 1.09;
        angle += 2.399;
    }
    return sum / total;
}

vec3 waveNormal(vec2 p, float time, float strength1) {
    const float e = 0.06;
    float c = waveHeight(p, time);
    vec2 slope = vec2(waveHeight(p + vec2(e, 0.0), time) - c, waveHeight(p + vec2(0.0, e), time) - c) / e;
    slope *= strength1;
    // Crests would otherwise turn edge-on and show as dark lines.
    slope /= 1.0 + length(slope) * 5.0;
    return normalize(vec3(-slope.x, 1.0, -slope.y));
}

// Light colors of emissive materials.
vec3 lamp(int id) {
    if (id == 21) return vec3(0.12, 0.62, 1.0);
    if (id == 22) return vec3(1.0, 0.07, 0.03);
    if (id == 23) return vec3(0.55, 0.9, 1.0);
    if (id == 24) return vec3(0.62, 0.16, 1.0);
    if (id == 25) return vec3(0.35, 1.0, 0.35);
    if (id == 26) return vec3(1.0, 0.45, 0.85);
    if (id == 27) return vec3(1.0, 0.66, 0.24);
    if (id == 28) return vec3(1.0, 0.92, 0.82);
    if (id == 4) return vec3(1.0, 0.3, 0.05);
    return vec3(1.0, 0.5, 0.17);
}

// Reflectance at normal incidence and roughness-free share of it. Metals tint their reflection.
vec3 mirror(int id, vec3 albedo, float wet) {
    if (id == 1) return vec3(0.02);
    if (id == 5) return mix(vec3(0.35), albedo, 0.8);
    if (id == 6) return vec3(0.055);
    if (id == 7 || id == 8) return vec3(0.05);
    return vec3(0.02) * wet;
}

// Fog between the eye and a surface, lit by the sun where rays found it.
vec3 haze(vec3 color, vec3 dir, vec3 sun, float distance1, float density, float shafts, float open) {
    float keep = exp(-distance1 * density);
    vec3 far1 = skyAt(vec3(dir.x, max(dir.y, 0.02), dir.z), sun);
    vec3 beam = sunLight() * (forward(dot(dir, sun), 0.62) + 0.03) * shafts * 1.3;
    return color * keep + (far1 * 0.55 * open + beam) * (1.0 - keep);
}
