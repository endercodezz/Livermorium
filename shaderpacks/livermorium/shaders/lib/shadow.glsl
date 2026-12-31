// The shadow map spends most of its texels near the player.
#define SQUEEZE 0.88

float squeeze(vec2 p) { return length(p) * SQUEEZE + (1.0 - SQUEEZE); }

vec3 squeezed(vec3 p) { return vec3(p.xy / squeeze(p.xy), p.z); }
