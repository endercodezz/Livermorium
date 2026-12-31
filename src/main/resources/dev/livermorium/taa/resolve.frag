#version 450
// Blends the jittered frame with what earlier frames saw at the same place. Works on the finished image, 0 to 1.
layout(set=0,binding=0) uniform sampler2D source;
layout(set=0,binding=1) uniform sampler2D motion;  // See motion.frag. Alpha is the depth.
layout(set=0,binding=2) uniform sampler2D history; // Color, then how many frames it holds, over LIMIT.
layout(push_constant) uniform Constants { vec4 options; }; // One when the history can be used, depth of the nearest world surface.
layout(location=0) out vec4 color;

const float LIMIT = 32.0;

// Luma and two color differences. Boxes in this space follow edges better than in RGB.
vec3 split(vec3 c) { return vec3(dot(c, vec3(0.25, 0.5, 0.25)), 0.5 * (c.r - c.b), 0.5 * c.g - 0.25 * (c.r + c.b)); }
vec3 join(vec3 c) { float t = c.x - c.z; return vec3(t + c.y, c.x + c.z, t - c.y); }

// Catmull-Rom filter from five bilinear reads. A plain bilinear read would blur the image a little more every frame.
vec4 sharpRead(vec2 at, vec2 size) {
    vec2 middle = floor(at - 0.5) + 0.5;
    vec2 f = at - middle;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 p0 = (middle - 1.0) / size;
    vec2 p3 = (middle + 2.0) / size;
    vec2 p12 = (middle + w2 / w12) / size;
    vec4 sum = textureLod(history, vec2(p12.x, p0.y), 0.0) * w12.x * w0.y
        + textureLod(history, vec2(p0.x, p12.y), 0.0) * w0.x * w12.y
        + textureLod(history, p12, 0.0) * w12.x * w12.y
        + textureLod(history, vec2(p3.x, p12.y), 0.0) * w3.x * w12.y
        + textureLod(history, vec2(p12.x, p3.y), 0.0) * w12.x * w3.y;
    return sum / (w12.x * w0.y + w0.x * w12.y + w12.x * w12.y + w3.x * w12.y + w12.x * w3.y);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(source, 0) - 1;
    vec2 size = vec2(last + 1);
    vec4 center = texelFetch(source, p, 0);
    vec3 now = split(center.rgb);
    vec3 mean = now;
    vec3 square = now * now;
    vec3 low = now;
    vec3 high = now;
    vec4 moved = texelFetch(motion, p, 0);
    float own = moved.a;
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        if (x == 0 && y == 0) continue;
        ivec2 q = clamp(p + ivec2(x, y), ivec2(0), last);
        vec3 c = split(texelFetch(source, q, 0).rgb);
        mean += c;
        square += c * c;
        low = min(low, c);
        high = max(high, c);
        // The edge of an object moves with the object, not with what is behind it.
        vec4 m = texelFetch(motion, q, 0);
        if (m.a > moved.a) moved = m;
    }
    // A pack draws the hand closer than any block can be. It hangs on the camera.
    if (own > options.y) moved = vec4(0.0, 0.0, 0.0, own);
    vec2 at = gl_FragCoord.xy + moved.xy;
    if (options.x < 0.5 || any(lessThan(at, vec2(0.0))) || any(greaterThan(at, size))) {
        color = vec4(center.rgb, 1.0 / LIMIT);
        return;
    }
    vec4 old = sharpRead(at, size);
    float speed = length(moved.xy);
    // The history may only hold colors that this place can have now. Still images get more room, so thin lines do not flicker.
    mean /= 9.0;
    vec3 spread = sqrt(max(square / 9.0 - mean * mean, 0.0)) * mix(1.75, 1.0, min(speed * 0.5, 1.0));
    low = max(low, mean - spread);
    high = min(high, mean + spread);
    vec3 before = split(old.rgb);
    vec3 half_ = max((high - low) * 0.5, 1e-4);
    vec3 away = (before - (high + low) * 0.5) / half_;
    float outside = max(max(abs(away.x), abs(away.y)), abs(away.z));
    if (outside > 1.0) before = (high + low) * 0.5 + away / outside * half_;
    float count = clamp(old.a * LIMIT, 1.0, LIMIT);
    // History that had to change a lot starts over.
    count = mix(count, min(count, 4.0), clamp((outside - 1.0) * 0.5, 0.0, 1.0));
    float share = max(1.0 / (count + 1.0), moved.b > 0.5 ? 0.06 : 0.12);
    share = max(share, min(speed * 0.004, 0.1));
    color = vec4(clamp(join(mix(before, now, share)), 0.0, 1.0), min(count + 1.0, LIMIT) / LIMIT);
}
