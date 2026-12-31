//! GLSL that surrounds the code of a pack.

pub(super) const FULLSCREEN: &str = "
vec4 lvVertex; vec4 lvTexCoord;
const mat4 lvModelView = mat4(1.0);
const mat4 lvProjection = mat4(2,0,0,0, 0,2,0,0, 0,0,1,0, -1,-1,0,1);
const vec3 lvNormal = vec3(0.0, 0.0, 1.0);
const vec4 lvColor = vec4(1.0);
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_mc_midTexCoord = vec4(0.5, 0.5, 0.0, 1.0);
const vec4 lv_at_midBlock = vec4(0.0);
const vec4 lv_at_tangent = vec4(1.0, 0.0, 0.0, 1.0);
void lvLoad() {
    vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    lvVertex = vec4(p, 0.0, 1.0);
    lvTexCoord = vec4(p, 0.0, 1.0);
}
";

pub(super) const TERRAIN: &str = concat!(
    include_str!("../../glsl/terrain.glsl"),
    "
vec4 lvVertex; vec4 lvTexCoord; vec4 lvLightCoord; vec3 lvNormal; vec4 lvColor;
vec4 lv_mc_midTexCoord; vec4 lv_mc_Entity; vec4 lv_at_midBlock; vec4 lv_at_tangent;
void lvLoad() {
    LvTerrain t = lvTerrain();
    lvVertex = vec4(t.position, 1.0);
    lvTexCoord = vec4(t.uv, 0.0, 1.0);
    lvNormal = t.normal;
    lvColor = t.color;
    lvLightCoord = vec4(t.light, 0.0, 1.0);
    lv_mc_midTexCoord = vec4(t.center, 0.0, 1.0);
    lv_mc_Entity = vec4(t.block, 0.0, 0.0, 1.0);
    lv_at_midBlock = vec4(t.middle * 64.0, t.glow);
    lv_at_tangent = t.tangent;
}
"
);

/// The block of terrain.glsl for the fragment stage. The last component of the offset is the alpha limit.
/// The last component of the block is the render stage.
pub(super) const TERRAIN_DRAW: &str =
    "layout(push_constant) uniform LvDraw { ivec4 block; vec4 offset; } lvDraw;\n";

/// Values that change between feature draws, visible to both stages.
pub(super) const FEATURE_DRAW: &str =
    "layout(push_constant) uniform LvFeature { int lvParts; int lvStage; float lvShine; };
#define renderStage lvStage
";

/// Values that change between the draws of one sky program, visible to both stages.
pub(super) const SKY_DRAW: &str = "layout(push_constant) uniform LvSky { mat4 lvModelView; vec4 lvTint; int lvParts; int lvStage; };
#define renderStage lvStage
";

/// The client binds the position again for parts a shape lacks, and lvParts leaves them out.
pub(super) const SKY: &str = "
layout(location=0) in vec3 lvPosition;
layout(location=1) in vec2 lvUv;
layout(location=2) in vec4 lvPaint;
#define lvProjection gbufferProjection
vec4 lvVertex; vec4 lvTexCoord; vec4 lvColor;
const vec3 lvNormal = vec3(0.0, 1.0, 0.0);
const vec4 lvLightCoord = vec4(240.0, 240.0, 0.0, 1.0);
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_mc_midTexCoord = vec4(0.5, 0.5, 0.0, 1.0);
const vec4 lv_at_midBlock = vec4(0.0);
const vec4 lv_at_tangent = vec4(1.0, 0.0, 0.0, 1.0);
void lvLoad() {
    lvVertex = vec4(lvPosition, 1.0);
    lvTexCoord = vec4((lvParts & 1) != 0 ? lvUv : vec2(0.0), 0.0, 1.0);
    lvColor = (lvParts & 2) != 0 ? lvTint * lvPaint : lvTint;
}
";

/// Packs expect window depth from near 0 to far 1. The game's target holds reversed depth.
pub(super) const DEPTH: &str = "
float lvFragDepth() {
    float near = lvDepthTerms.z, far = lvDepthTerms.w;
    return clamp(far * (1.0 - near * gl_FragCoord.w) / (far - near), 0.0, 1.0);
}
#define lvFragCoord vec4(gl_FragCoord.xy, lvFragDepth(), gl_FragCoord.w)
";

/// The hand's depth does not follow its distance, so undo the conversion of the vertex stage.
pub(super) const HAND_DEPTH: &str = "
float lvFragDepth() {
    float near = lvDepthTerms.z, far = lvDepthTerms.w;
    return clamp(far * (1.0 - near * (gl_FragCoord.z + lvDepthTerms.x) / lvDepthTerms.y) / (far - near), 0.0, 1.0);
}
#define lvFragCoord vec4(gl_FragCoord.xy, lvFragDepth(), gl_FragCoord.w)
";

pub(super) const FEATURES: &str = include_str!("../../glsl/feature.glsl");

pub(super) const CLOUDS: &str = include_str!("../../glsl/clouds.glsl");

pub const LIBRARY: &str = "
float lvShadowTexture(sampler2D s, vec3 p) {
    vec4 lit = step(vec4(p.z), textureGather(s, p.xy));
    vec2 f = fract(p.xy * vec2(textureSize(s, 0)) - 0.5);
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}
float lvShadowTexture(sampler2D s, vec4 p) { return lvShadowTexture(s, p.xyz); }
float lvShadowTexture(sampler2D s, vec3 p, float bias) { return lvShadowTexture(s, p); }
vec4 lvShadow2D(sampler2D s, vec3 p) { return vec4(lvShadowTexture(s, p)); }
vec4 lvShadow2D(sampler2D s, vec3 p, float lod) { return vec4(lvShadowTexture(s, p)); }
";

pub const FOG: &str = "
struct LvFog { vec4 color; float density; float start; float end; float scale; };
#define lvFog LvFog(vec4(fogColor, 1.0), 0.0, fogStart, fogEnd, 1.0 / max(fogEnd - fogStart, 1e-4))
";

pub const DEFAULT_VERTEX: &str = "varying vec2 texcoord; varying vec2 texCoord; void main(){ gl_Position = ftransform(); texcoord = gl_MultiTexCoord0.xy; texCoord = texcoord; }";
