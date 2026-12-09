#version 450 core

//Smooth water handoff (the approach of Distant Horizons MR !120): in the transition band the composite leaves water
// pixels to vanilla, and after vanilla translucents this pass mixes the LOD water (with what lies under it) over them
// by distance instead of dithering, which stays visible on a flat surface between two water renderers. Coverage is 0
// at the transition start and 1 from its end to the edge of the loaded chunks, where the LOD water then replaces the
// vanilla water fully as before. Depth tested against what vanilla drew, so boats and entities stay in front.

#import <voxy:post/composite_common.glsl>

out vec4 colour;
in vec2 UV;

void main() {
    vec2 imageUv;
    ivec2 lodTexel;
    if (!mapToImage(UV, imageUv, lodTexel)) {
        discard;
    }
    if (!maskNear(lodTexel)) {
        discard;
    }
    //Same 3x3 reach as the composite's water check: the nearest masked texel with LOD content
    float lodDepth = texelFetch(lodDepthTex, lodTexel, 0).r;
    if (lodDepthEmpty(lodDepth) || texelFetch(translucentMask, lodTexel, 0).r < 0.5f) {
        ivec2 lodSize = textureSize(lodDepthTex, 0);
        int bestDistance = 1000;
        ivec2 bestTexel = lodTexel;
        for (int i = 0; i < 9; i++) {
            ivec2 offset = ivec2(i % 3 - 1, i / 3 - 1);
            int screenDistance = offset.x * offset.x + offset.y * offset.y;
            if (screenDistance >= bestDistance) continue;
            ivec2 texel = clamp(lodTexel + offset, ivec2(0), lodSize - 1);
            if (texelFetch(translucentMask, texel, 0).r < 0.5f || lodDepthEmpty(texelFetch(lodDepthTex, texel, 0).r)) continue;
            bestDistance = screenDistance;
            bestTexel = texel;
        }
        if (bestDistance == 1000) {
            discard;
        }
        lodTexel = bestTexel;
        lodDepth = texelFetch(lodDepthTex, lodTexel, 0).r;
    }
    //Only where the composite handed the pixel to vanilla (vanilla geometry beyond the transition start)
    vec3 vanillaPosition;
    float vanillaDepth;
    if (!vanillaSurface(UV, vanillaPosition, vanillaDepth) || length(vanillaPosition) <= lodBoundaryFadeStart) {
        discard;
    }
    vec3 point = imagePointAt(lodTexel, lodDepth);
    float lodDistance = length(point);
    float coverage = smoothstep(lodBoundaryFadeStart, lodBoundaryFadeEnd, lodDistance);
    if (coverageOverride >= 0.0f) coverage = coverageOverride;
    if (coverage <= 0.0f) {
        discard;
    }

    float tapSpread;
    vec4 lod = sampleLodColour(imageUv, lodDistance, true, point, tapSpread);
    if (lod.a <= 0.0f) {
        lod = texelFetch(colourTex, lodTexel, 0);
    }
    if (lod.a <= 0.0f) {
        discard;
    }
    lod.rgb /= lod.a;
    lod.rgb = applyLodFog(lod.rgb, lodTexel, lodDepth);
    //A wider pull than the composite: vanilla water swells and sits at its own height, and anything this pass must not
    // cover (boats, entities) is well in front of the surface
    gl_FragDepth = lodWindowDepth(point, 0.4f + 0.002f * lodDistance + 0.5f * tapSpread);
    colour = vec4(lod.rgb, coverage * min(lod.a, 1.0f));
    if (compositeView != 0) {
        colour = vec4(mix(vec3(0.0f, 0.2f, 1.0f), vec3(1.0f, 0.5f, 0.0f), coverage), 1.0f);
    }
}
