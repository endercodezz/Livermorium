layout(binding=2) uniform sampler2D shadowtex0;
float lvShadow(vec2 uv) {
    float depth = texture(depthtex0, uv).r;
    if (depth <= 0.0 || frame.sun.y <= 0.02) return 1.0;
    vec3 p = lvLight(lvWorld(uv, depth));
    if (any(lessThan(p,vec3(0.0))) || any(greaterThan(p,vec3(1.0)))) return 1.0;
    float visible = 0.0;
    for (int x=-1;x<=1;x++) for (int y=-1;y<=1;y++) {
        float nearest = textureLod(shadowtex0, p.xy + vec2(x,y)/512.0, 0.0).r;
        visible += step(p.z - 0.002, nearest);
    }
    float edge = max(abs(p.x - 0.5), abs(p.y - 0.5));
    return mix(visible / 9.0, 1.0, smoothstep(0.4,0.5,edge));
}
