#version 450 core

//Smooth water handoff (the approach of Distant Horizons MR !120): in the transition band the composite leaves water
// pixels to vanilla, and after vanilla translucents this pass mixes the LOD water (with what lies under it) over them
// by distance instead of dithering, which stays visible on a flat surface between two water renderers. Coverage is 0
// at the transition start and 1 from its end to the edge of the loaded chunks, where the LOD water then replaces the
// vanilla water fully as before. Depth tested against what vanilla drew, so boats and entities stay in front.
//1.46.0: the LOD side is made opaque before mixing: LOD water over nothing (no LOD seabed behind it in the image) is
// composited onto a copy of the frame taken before vanilla translucents (what lies under the vanilla water), never onto
// the vanilla water itself. Two shaded water layers on top of each other stacked their reflections and lost the
// per-channel transmittance (the pale ring of 1.44.2 that the "switch at the edge" option worked around). The result is
// then mixed over the finished vanilla pixel by coverage, so shaded water (Torrente) blends too. Premultiplied output,
// blended ONE, ONE_MINUS_SRC_ALPHA.

#import <voxy:post/composite_common.glsl>

//The frame before vanilla translucents, after the composite (NormalRenderPipeline.finishOwnership)
layout(binding = 6) uniform sampler2D underWaterColour;

out vec4 colour;
in vec2 UV;

void main() {
    vec2 imageUv;
    ivec2 lodTexel;
    if (!mapToImage(UV, imageUv, lodTexel)) {
        discard;
    }
    //The masked texel with LOD content, or the nearest one within the 3x3 reach of the composite's water check
    // (1.46.0: one search instead of maskNear followed by a second 3x3 loop)
    float lodDepth = texelFetch(lodDepthTex, lodTexel, 0).r;
    if (lodDepthEmpty(lodDepth) || texelFetch(translucentMask, lodTexel, 0).r < 0.5f) {
        ivec2 lodSize = textureSize(lodDepthTex, 0);
        int bestDistance = 1000;
        ivec2 bestTexel = lodTexel;
        float bestDepth = lodDepth;
        for (int i = 0; i < 9; i++) {
            ivec2 offset = ivec2(i % 3 - 1, i / 3 - 1);
            int screenDistance = offset.x * offset.x + offset.y * offset.y;
            if (screenDistance >= bestDistance) continue;
            ivec2 texel = clamp(lodTexel + offset, ivec2(0), lodSize - 1);
            if (texelFetch(translucentMask, texel, 0).r < 0.5f) continue;
            float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
            if (lodDepthEmpty(tapDepth)) continue;
            bestDistance = screenDistance;
            bestTexel = texel;
            bestDepth = tapDepth;
        }
        if (bestDistance == 1000) {
            discard;
        }
        lodTexel = bestTexel;
        lodDepth = bestDepth;
    }
    //Only where the composite handed the pixel to vanilla (vanilla geometry past the transition start)
    vec3 vanillaPosition;
    float vanillaDepth;
    if (!vanillaSurface(UV, vanillaPosition, vanillaDepth)) {
        discard;
    }
    float seabedMetric = bandMetric(vanillaPosition);
    if (seabedMetric <= lodBoundaryFadeStart) {
        discard;
    }
    vec3 point = imagePointAt(lodTexel, lodDepth);
    float lodDistance = length(point);
    //Coverage from the water surface, drawn towards the seabed's metric as the seabed nears the end of the band: over
    // deep water at a grazing angle the seabed reaches the edge of the loaded chunks (where the LOD takes over fully)
    // while the surface in front of it is still well inside the band, and coverage then jumped to 1 at the edge
    float surfaceMetric = bandMetric(point);
    float blendMetric = max(surfaceMetric, mix(surfaceMetric, seabedMetric,
            smoothstep(lodBoundaryFadeStart, lodBoundaryFadeEnd, seabedMetric)));
    float coverage = bandCoverage(blendMetric, lodBoundaryFadeStart, lodBoundaryFadeEnd);
    if (coverageOverride >= 0.0f) coverage = coverageOverride;
    if (coverage <= 0.0f) {
        discard;
    }

    float tapSpread;
    vec4 lod = sampleLodColour(imageUv, lodDistance, true, point, tapSpread);
    if (!lodHasColour(lod)) {
        lod = texelFetch(colourTex, lodTexel, 0);
    }
    if (!lodHasColour(lod)) {
        discard;
    }
    float lodAlpha = clamp(lod.a, 0.0f, 1.0f);
    //1.46.1: LOD water with no LOD seabed under it in the image (alpha < 1) is only an approximation here: the image keeps
    // a scalar alpha, not the per-channel transmittance of shaded water (Torrente's dual-source keep), so the vanilla
    // seabed below came through untinted and pale. Vanilla draws its own water out to the chunk edge and it is right
    // at this pixel, so it is kept. Debug view: red where this happens
    //1.48.0 (M27): eased over alpha 0.9 to 0.98; the cut at 0.98 drew an edge where the LOD seabed ends
    float seabed = smoothstep(0.90f, 0.98f, lodAlpha);
    bool noSeabed = seabed <= 0.0f;
    if (noSeabed && compositeView == 0) {
        discard;
    }
    coverage *= seabed;
    vec3 lodRgb = applyLodFog(lod.rgb, lodAlpha, point);
    //Opaque LOD result: the LOD water over what lies under the vanilla water at this pixel
    vec3 under = texelFetch(underWaterColour, ivec2(gl_FragCoord.xy), 0).rgb;
    vec3 lodFull = lodRgb + (1.0f - lodAlpha) * under;
    //A wider pull than the composite: vanilla water swells and sits at its own height, and anything this pass must not
    // cover (boats, entities) is well in front of the surface
    gl_FragDepth = lodWindowDepth(point, 0.4f + 0.002f * lodDistance + 0.5f * tapSpread);
    colour = vec4(lodFull * coverage, coverage);
    if (compositeView != 0) {
        colour = noSeabed ? vec4(1.0f, 0.0f, 0.0f, 1.0f)
                : vec4(mix(vec3(0.0f, 0.2f, 1.0f), vec3(1.0f, 0.5f, 0.0f), coverage), 1.0f);
    }
}
