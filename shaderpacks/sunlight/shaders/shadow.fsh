varying vec2 uv;
uniform sampler2D tex;
void main() {
    vec4 color = texture2D(tex, uv);
    gl_FragData[0] = vec4(color.rgb, step(0.5, color.a));
}
