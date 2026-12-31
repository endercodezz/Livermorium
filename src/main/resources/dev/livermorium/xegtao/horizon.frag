#version 450
// Adapted from Intel XeGTAO.hlsli. Copyright (C) 2016-2021, Intel Corporation
// SPDX-License-Identifier: MIT
layout(set=0,binding=0) uniform sampler2D source;
layout(push_constant) uniform Camera { vec2 depthTerms; vec2 tanHalfFov; };
layout(location=0) out vec2 result;

const float radius = 1.457;
const float pi = 3.14159265;
vec2 size;

float depthAt(vec2 p) {
    float d = textureLod(source, p / size, 0.0).r;
    return d > 0.0 ? depthTerms.y / max(d + depthTerms.x, 1e-8) : 1e5;
}

vec3 position(vec2 p, float z) {
    return vec3((2.0 * p / size - 1.0) * vec2(1,-1) * tanHalfFov, 1.0) * z;
}

vec3 normalAt(vec2 p, vec3 center, out vec4 edges) {
    const vec2 x = vec2(1,0), y = vec2(0,1);
    vec4 z = vec4(depthAt(p-x), depthAt(p+x), depthAt(p-y), depthAt(p+y));
    vec4 delta = z - center.z;
    vec2 slope = (delta.yw - delta.xz) * 0.5;
    vec4 adjusted = delta + vec4(slope.x,-slope.x,slope.y,-slope.y);
    edges = clamp(1.25 - min(abs(delta), abs(adjusted)) / (center.z * 0.011), 0.0, 1.0);
    vec4 w = min(edges.xzyw * edges.zywx + 0.01, 1.0);
    vec3 l = normalize(position(p-x,z.x)-center), r = normalize(position(p+x,z.y)-center);
    vec3 t = normalize(position(p-y,z.z)-center), b = normalize(position(p+y,z.w)-center);
    vec3 n = w.x*cross(l,t) + w.y*cross(t,r) + w.z*cross(r,b) + w.w*cross(b,l);
    return dot(n,n) > 1e-12 ? normalize(n) : normalize(-center);
}

float horizon(vec2 p, vec3 center, vec3 view, float low) {
    if (any(lessThan(p,vec2(0))) || any(greaterThanEqual(p,size))) return low;
    vec3 delta = position(p,depthAt(p)) - center;
    float distanceToSample = max(length(delta), 1e-6);
    float weight = clamp((radius - distanceToSample) / (0.615 * radius), 0.0, 1.0);
    return mix(low, dot(delta,view) / distanceToSample, weight);
}

void main() {
    size = vec2(textureSize(source,0));
    vec2 p = gl_FragCoord.xy;
    float z = depthAt(p);
    float pixels = radius * size.x / (2.0 * tanHalfFov.x * z);
    if (pixels < 1.3 || z >= 1e5) {
        result = vec2(1,0);
        return;
    }
    vec4 edges;
    vec3 normal = normalAt(p,position(p,z),edges);
    vec3 center = position(p,z*0.99998);
    vec3 view = normalize(-center);
    // Static interleaved noise avoids a temporal history dependency.
    float noise = fract(52.9829189 * fract(dot(p,vec2(0.06711056,0.00583715))));
    float visibility = max(10.0-pixels,0.0)*0.005;
    for (int slice=0; slice<3; ++slice) {
        float phi = (float(slice)+noise)*pi/3.0;
        vec3 dir = vec3(cos(phi),sin(phi),0);
        vec3 axis = normalize(cross(dir,view));
        vec3 projected = normal - axis*dot(normal,axis);
        float len = max(length(projected),1e-6);
        float cosN = clamp(dot(projected,view)/len,0.0,1.0);
        float n = sign(dot(dir-view*dot(dir,view),projected))*acos(cosN);
        vec2 low = vec2(-sin(n),sin(n));
        vec2 best = low;
        for (int i=0; i<3; ++i) {
            float jitter = fract(dot(p,vec2(0.75487766,0.56984029)) + float(slice+i*3)*0.61803399);
            float s = (float(i)+jitter)/3.0;
            vec2 offset = round(dir.xy*vec2(1,-1)*(1.3 + s*s*pixels));
            best.x = max(best.x,horizon(p+offset,center,view,low.x));
            best.y = max(best.y,horizon(p-offset,center,view,low.y));
        }
        vec2 h = acos(clamp(best,-1.0,1.0))*vec2(1,-1);
        vec2 arc = (cosN + 2.0*h*sin(n) - cos(2.0*h-n))*0.25;
        visibility += mix(len,1.0,0.05)*(arc.x+arc.y);
    }
    result.r = max(0.03,pow(clamp(visibility/3.0,0.0,1.0),2.2));
    result.g = dot(round(edges*2.9),vec4(64,16,4,1))/255.0;
}
