varying vec2 texcoord;
uniform sampler2D colortex0, depthtex0;
uniform sampler2DShadow shadowtex0;
uniform mat4 gbufferProjectionInverse, gbufferModelViewInverse, shadowModelView, shadowProjection;
uniform vec3 shadowLightPosition;
uniform float strength, rainStrength;
const int shadowMapResolution = 2048;
const float shadowDistance = 96.0;

// Camera-relative world position.
vec3 worldAt(vec2 uv) {
    vec4 view = gbufferProjectionInverse * vec4(vec3(uv, texture2D(depthtex0, uv).r) * 2.0 - 1.0, 1.0);
    return (gbufferModelViewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

void main() {
    vec4 base = texture2D(colortex0, texcoord);
    float depth = texture2D(depthtex0, texcoord).r;
    vec3 world = worldAt(texcoord);
    vec3 normal = cross(dFdx(world), dFdy(world));
    normal /= max(length(normal), 1e-6);
    if (dot(normal, world) > 0.0) normal = -normal;
    vec3 sun = normalize(mat3(gbufferModelViewInverse) * shadowLightPosition);
    float facing = dot(normal, sun);

    // Offset along the normal by about two shadow texels to avoid self-shadowing.
    vec4 position = shadowProjection * (shadowModelView * vec4(world + normal * 0.2, 1.0));
    vec3 p = position.xyz * 0.5 + 0.5;
    float visible = 0.0;
    for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) {
        visible += shadow2D(shadowtex0, vec3(p.xy + vec2(x, y) / 2048.0, p.z - 0.0002)).x;
    }
    visible = visible / 9.0 * smoothstep(0.0, 0.1, facing);
    float edge = max(abs(p.x - 0.5), abs(p.y - 0.5));
    visible = mix(visible, 1.0, smoothstep(0.42, 0.5, edge));
    float light = mix(0.6, 1.05, visible);
    float weight = depth < 1.0 ? strength * smoothstep(0.02, 0.15, sun.y) * (1.0 - rainStrength) : 0.0;
    gl_FragColor = vec4(base.rgb * mix(1.0, light, weight), base.a);
}
