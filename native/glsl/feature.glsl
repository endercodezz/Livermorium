// Geometry the game batches on the CPU: entities, block entities, items, particles and weather.
// Pack ids for each tag the client wrote next to the vertex normals: entity, block entity and item.
layout(set=0, binding=1) uniform isamplerBuffer lvTags;
// The game's own block, see include/dynamictransforms.glsl in 26.4 and 26.4.1.
layout(std140, set=0, binding=2) uniform LvTransform { mat4 lvGameView; mat4 lvGameTexture; vec4 lvGameTint; };
// The client binds the position again for parts a vertex format lacks, and lvParts leaves them out.
layout(location=0) in vec3 lvPosition;
layout(location=1) in vec4 lvPaint;
layout(location=2) in vec2 lvUv;
layout(location=3) in ivec2 lvOverlay;
layout(location=4) in ivec2 lvLight;
layout(location=5) in vec4 lvDirection;
layout(location=6) in uvec4 lvTag;

mat4 lvTextureMatrix[8] = mat4[8](mat4(1.0),lvLightMatrix,lvLightMatrix,mat4(1.0),mat4(1.0),mat4(1.0),mat4(1.0),mat4(1.0));
vec4 lvVertex; vec4 lvTexCoord; vec4 lvLightCoord; vec3 lvNormal; vec4 lvColor;
vec4 lv_mc_midTexCoord; vec4 lv_at_tangent;
const vec4 lv_mc_Entity = vec4(-1.0);
const vec4 lv_at_midBlock = vec4(0.0);

ivec4 lvFindIds() { return (lvParts & 16) != 0 ? texelFetch(lvTags, int(lvTag.w)) : ivec4(-1, -1, 0, 0); }
// The game mixes in one texel of a small image: red rows for damage, then white by column.
vec4 lvFindOverlay() {
    if ((lvParts & 4) == 0) return vec4(0.0);
    return lvOverlay.y < 8 ? vec4(1.0, 0.0, 0.0, 0.302) : vec4(1.0, 1.0, 1.0, float(lvOverlay.x) * 0.05);
}
void lvLoad() {
    lvVertex = vec4(lvPosition, 1.0);
    lvTexCoord = vec4((lvParts & 1) != 0 ? lvUv : vec2(0.0), 0.0, 1.0);
    lvColor = (lvParts & 2) != 0 ? lvGameTint * lvPaint : lvGameTint;
    // The game scales its glint by an option and ignores the color of the item below it.
    if (lvShine >= 0.0) lvColor = vec4(lvShine);
    lvLightCoord = vec4((lvParts & 8) != 0 ? vec2(lvLight) : vec2(240.0), 0.0, 1.0);
    if ((lvParts & 32) != 0) lvTextureMatrix[0] = lvGameTexture;
    // Flat sprites without a normal face the camera.
    vec3 n = (lvParts & 16) != 0 ? lvDirection.xyz : vec3(0.0, 0.0, 1.0) * mat3(lvModelView);
    lvNormal = n / max(length(n), 1e-6);
    // Neighboring corners are out of reach here, so the tangent and center are only plausible.
    vec3 side = cross(abs(lvNormal.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, 0.0, 1.0), lvNormal);
    lv_at_tangent = vec4(normalize(side), 1.0);
    lv_mc_midTexCoord = lvTexCoord;
}
