#version 450
// Adapted from Intel XeGTAO.hlsli. Copyright (C) 2016-2021, Intel Corporation
// SPDX-License-Identifier: MIT
layout(set=0,binding=0) uniform sampler2D source;
layout(location=0) out vec4 color;

vec4 edges(float packedEdges) {
    uint bits = uint(round(packedEdges*255.0));
    return vec4((uvec4(bits) >> uvec4(6,4,2,0)) & 3u)/3.0;
}

void main() {
    vec2 stepUV = 1.0/vec2(textureSize(source,0));
    vec2 uv = gl_FragCoord.xy*stepUV;
    vec2 x = vec2(stepUV.x,0), y = vec2(0,stepUV.y);
    vec2 c = textureLod(source,uv,0).rg;
    vec2 l = textureLod(source,uv-x,0).rg, r = textureLod(source,uv+x,0).rg;
    vec2 t = textureLod(source,uv-y,0).rg, b = textureLod(source,uv+y,0).rg;
    vec4 el = edges(l.g), er = edges(r.g), et = edges(t.g), eb = edges(b.g);
    vec4 w = edges(c.g)*vec4(el.y,er.x,et.w,eb.z);
    vec4 diag = 0.425*(w.xxyy*vec4(el.zw,er.zw) + w.zwzw*vec4(et.x,eb.x,et.y,eb.y));
    vec4 corners = vec4(textureLod(source,uv-x-y,0).r, textureLod(source,uv-x+y,0).r,
                        textureLod(source,uv+x-y,0).r, textureLod(source,uv+x+y,0).r);
    float sum = 1.2*c.r + dot(w,vec4(l.r,r.r,t.r,b.r)) + dot(diag,corners);
    float visibility = sum/(1.2 + dot(w+diag,vec4(1)));
    // Modulate display-referred RGB, leaving alpha and the depth attachment intact.
    color = vec4(vec3(mix(1.0,visibility,0.55)),1.0);
}
