void main() {
    vec4 base = texture(colortex0, texcoord);
    float depth = texture(depthtex0, texcoord).r;
    vec3 p = lvWorld(texcoord, depth);
    vec3 normal = cross(dFdx(p), dFdy(p));
    normal /= max(length(normal), 1e-6);
    if (dot(normal,p) > 0.0) normal = -normal;
    float diffuse = max(dot(normal,frame.sun.xyz), 0.0);
    float light = (0.94 + 0.12 * diffuse) * mix(0.68, 1.0, lvShadow(texcoord));
    float weight = strength * smoothstep(0.0,0.12,frame.sun.y) * (1.0 - smoothstep(18.0,24.0,length(p)));
    fragColor = vec4(base.rgb * mix(1.0, light, depth > 0.0 ? weight : 0.0), base.a);
}
