#ifndef _VOXY_LIGHTING_DECL
#define _VOXY_LIGHTING_DECL

vec2 getLightmapUv(uint index) {
    vec2 base = vec2((index>>4)&0xFu, index&0xFu)/15;

    return clamp(base*(15.0f/16.0f)+(0.5/16.0f), vec2(8.0f/256), vec2(248.0f/256));//+vec2(8.0f/256)
}

#ifdef LIGHTING_SAMPLER_BINDING

layout(binding = LIGHTING_SAMPLER_BINDING) uniform sampler2D lightSampler;

//Embeddium's chunk shader lookup (block_layer_opaque.vsh _sample_lightmap): uv = level*16 over 256, clamped to the
// first/last texel centre. Level n lands between texels n-1 and n of the linear-filtered lightmap, so the LOD gets
// the same brightness as the vanilla terrain next to it. Shader packs keep getLightmapUv (their lmcoord convention).
// level = (block, sky) in light levels 0..15; fractional levels interpolate (voxyExt_lightmap, lod/ext/api.glsl).
vec2 getVanillaLightmapUvLevel(vec2 level) {
    return clamp(level*(16.0f/256.0f), vec2(0.5f/16.0f), vec2(15.5f/16.0f));
}

vec2 getVanillaLightmapUv(uint index) {
    return getVanillaLightmapUvLevel(vec2((index>>4)&0xFu, index&0xFu));
}

vec4 getLighting(uint index) {
    return textureLod(lightSampler, getVanillaLightmapUv(index), 0);
}
#endif

#endif