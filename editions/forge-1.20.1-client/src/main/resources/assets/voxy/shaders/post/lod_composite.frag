#version 450 core

//Per-pixel composite: the LOD refresh rate (see LodFrameShaping), and with the circular transition also every frame
// (identity mapping). The LOD image may cover a wider field of view (overscan) and come from a slightly older camera,
// so each screen pixel is mapped into it and the vanilla/LOD owner is decided here per screen pixel from a copy of the
// vanilla depth, with the same rules as the stencil/depth setup: vanilla closer than the handoff start keeps its
// pixel, in the transition band the world-stable dither hands pixels to the LOD, beyond it (or where vanilla has
// nothing) the LOD draws. Water in the band goes to vanilla and lod_water_blend.frag mixes the LOD back in smoothly.

#import <voxy:post/composite_common.glsl>

out vec4 colour;
in vec2 UV;

void main() {
    vec2 imageUv;
    ivec2 lodTexel;
    if (!mapToImage(UV, imageUv, lodTexel)) {
        discard;
    }
    float lodDepth = texelFetch(lodDepthTex, lodTexel, 0).r;
    bool filled = false;
    if (reprojected != 0 && !lodDepthEmpty(lodDepth) && texelFetch(colourTex, lodTexel, 0).a <= 0.0f
            && lodBoundaryFadeEnd > lodBoundaryFadeStart) {
        //Refresh rate, guard shadow: where vanilla had geometry when the image was drawn, the guard depth kept the LOD
        // terrain behind it out of the image. A swaying vanilla leaf that has moved off such a pixel since then
        // uncovers it, and the sky showed through instead of the LOD terrain behind the tree. Take the farthest
        // LOD texel nearby with colour (what lies behind), within 4 texels (Gale's sway at the band, zoom included)
        vec3 skyCheck;
        float skyDepth;
        if (!vanillaSurface(UV, skyCheck, skyDepth)) {
            ivec2 lodSize = textureSize(lodDepthTex, 0);
            float bestFar = -1.0f;
            ivec2 bestTexel = lodTexel;
            float bestDepth = lodDepth;
            for (int i = 0; i < 81; i++) {
                ivec2 offset = ivec2(i % 9 - 4, i / 9 - 4);
                if (offset == ivec2(0)) continue;
                ivec2 texel = clamp(lodTexel + offset, ivec2(0), lodSize - 1);
                float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
                if (lodDepthEmpty(tapDepth) || texelFetch(colourTex, texel, 0).a <= 0.0f) continue;
                float tapDistance = length(imagePointAt(texel, tapDepth));
                if (tapDistance > bestFar) {
                    bestFar = tapDistance;
                    bestTexel = texel;
                    bestDepth = tapDepth;
                }
            }
            if (bestFar < 0.0f) {
                discard;
            }
            lodTexel = bestTexel;
            lodDepth = bestDepth;
            filled = true;
        }
    }
    if (lodDepthEmpty(lodDepth)) {
        //Refresh rate: the image keeps the sway pose (Gale) and camera of its last refresh while vanilla moves on, so
        // where vanilla shows sky past a leaf the stale LOD leaf may not cover the pixel and the sky showed through.
        // Fill such pixels from the nearest LOD texel within 2 (Gale's LOD sway is at most 0.25 block, ~2 px in the
        // band) that lies in the vanilla region; elsewhere, and at the current frame, empty stays empty
        vec3 skyCheck;
        float skyDepth;
        if (reprojected == 0 || lodBoundaryFadeEnd <= lodBoundaryFadeStart || vanillaSurface(UV, skyCheck, skyDepth)) {
            discard;
        }
        ivec2 lodSize = textureSize(lodDepthTex, 0);
        int bestDistance = 1000;
        ivec2 bestTexel = lodTexel;
        float bestDepth = lodDepth;
        for (int i = 0; i < 25; i++) {
            ivec2 offset = ivec2(i % 5 - 2, i / 5 - 2);
            int screenDistance = offset.x * offset.x + offset.y * offset.y;
            if (screenDistance == 0 || screenDistance >= bestDistance) continue;
            ivec2 texel = clamp(lodTexel + offset, ivec2(0), lodSize - 1);
            float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
            if (lodDepthEmpty(tapDepth) || texelFetch(colourTex, texel, 0).a <= 0.0f) continue;
            if (length(imagePointAt(texel, tapDepth)) > lodBoundaryFadeEnd + 32.0f) continue;
            bestDistance = screenDistance;
            bestTexel = texel;
            bestDepth = tapDepth;
        }
        if (bestDistance == 1000) {
            discard;
        }
        lodTexel = bestTexel;
        lodDepth = bestDepth;
        filled = true;
    }
    vec3 point = imagePointAt(lodTexel, lodDepth);
    float lodDistance = length(point);

    //Who owns this screen pixel
    bool circular = lodBoundaryFadeEnd > lodBoundaryFadeStart;
    bool rejectedBehindVanilla = false;
    bool recovered = false;
    bool waterToVanilla = false;
    bool ditherWater = false;
    float blendAlpha = 1.0f;
    vec3 vanillaPosition;
    float vanillaDepth;
    if (vanillaSurface(UV, vanillaPosition, vanillaDepth)) {
        float vanillaDistance = length(vanillaPosition);
        if (circular) {
            if (vanillaDistance <= lodBoundaryFadeStart) {
                discard;
            }
            if (waterHandoff != 0 && maskNear(lodTexel)) {
                //LOD water over vanilla geometry: vanilla keeps the pixel and draws its own water, the water blend
                // after vanilla translucents mixes the LOD water in by distance (a dither between two water renderers
                // stays visible on a flat surface)
                if (compositeView == 0) discard;
                waterToVanilla = true;
            } else {
                float lodCoverage = smoothstep(lodBoundaryFadeStart, lodBoundaryFadeEnd, vanillaDistance);
                lodCoverage *= lodCoverage;
                if (coverageOverride >= 0.0f) lodCoverage = coverageOverride;
                float guardDistance = vanillaDistance * (1.0f + min(2.0f / max(vanillaDistance, 1.0f), 0.125f));
                float surfaceMargin = guardDistance - vanillaDistance;
                //Smooth handoff: where the LOD sample shows the same surface as vanilla (within the guard margin), the
                // LOD is blended over the vanilla pixel by the coverage instead of dithered, so the band has no speckle
                // at any zoom; where they differ (silhouettes, overhangs) the dither below decides as before
                if (landBlend != 0 && !filled && lodDistance <= guardDistance && lodDistance >= vanillaDistance - surfaceMargin
                        && texelFetch(colourTex, lodTexel, 0).a > 0.0f) {
                    if (lodCoverage <= 0.0f) discard;
                    blendAlpha = lodCoverage;
                } else {
                //Dither cell size from the pixel footprint, as in setup_stencil_depth.frag
                float pixelNdc = 2.0f / max(float(textureSize(vanillaDepthTex, 0).y), 1.0f);
                vec4 nextPixel = invVanillaMvp * vec4(UV * 2.0f - 1.0f + vec2(0.0f, pixelNdc), windowToNdcDepth(vanillaDepth), 1.0f);
                float pixelBlocks = length(nextPixel.xyz / nextPixel.w - vanillaPosition);
                int cellsPerBlock = int(clamp(exp2(floor(log2(1.0f / max(pixelBlocks, 1.0f / 128.0f)))), 8.0f, 128.0f));
                if (stableWorldDither(vanillaPosition, cellsPerBlock) >= lodCoverage) {
                    discard;
                }
                //Diagnostics: the dither handed a pixel whose LOD sample lies well in front of the vanilla surface (LOD
                // water over a vanilla seabed that the water handoff missed)
                ditherWater = lodDistance < vanillaDistance - 1.0f;
                //The handed pixel must show the surface it replaces, as the guard depth does: the image may be older
                // than the vanilla frame (swaying leaves, reprojection), so a vanilla leaf pixel can land on a texel
                // that shows the terrain behind the tree. The nearest neighbouring texel on the vanilla surface is
                // used instead; only when there is none does vanilla keep the pixel
                if (lodDistance > guardDistance) {
                    ivec2 lodSize = textureSize(lodDepthTex, 0);
                    float bestScore = 1e30f;
                    ivec2 bestTexel = lodTexel;
                    float bestDepth = lodDepth;
                    vec3 bestPoint = point;
                    for (int i = 0; i < 9; i++) {
                        ivec2 texel = clamp(lodTexel + ivec2(i % 3 - 1, i / 3 - 1), ivec2(0), lodSize - 1);
                        if (i == 4) continue;
                        float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
                        if (lodDepthEmpty(tapDepth) || texelFetch(colourTex, texel, 0).a <= 0.0f) continue;
                        vec3 tapPoint = imagePointAt(texel, tapDepth);
                        float tapDistance = length(tapPoint);
                        if (tapDistance > guardDistance) continue;
                        float score = abs(tapDistance - vanillaDistance);
                        if (score < bestScore) {
                            bestScore = score;
                            bestTexel = texel;
                            bestDepth = tapDepth;
                            bestPoint = tapPoint;
                        }
                    }
                    if (bestScore < 1e30f) {
                        lodTexel = bestTexel;
                        lodDepth = bestDepth;
                        point = bestPoint;
                        lodDistance = length(point);
                        recovered = true;
                    } else {
                        if (compositeView == 0) discard;
                        rejectedBehindVanilla = true;
                    }
                }
                }
            }
        } else if (lodDistance >= vanillaDistance) {
            discard;
        }
    }

    float tapSpread = 0.0f;
    if (recovered || filled) {
        colour = texelFetch(colourTex, lodTexel, 0);
    } else {
        colour = sampleLodColour(imageUv, lodDistance, false, point, tapSpread);
        if (colour.a <= 0.0f) {
            colour = texelFetch(colourTex, lodTexel, 0);
        }
    }
    if (colour.a <= 0.0f) {
        discard;
    }
    bool partialAlpha = colour.a < 0.999f;
    //The LOD colour is premultiplied (cleared to 0, translucents blended over it): undo it so translucent texels
    // composite with their own alpha
    colour.rgb /= colour.a;
    colour.rgb = applyLodFog(colour.rgb, lodTexel, lodDepth);
    gl_FragDepth = lodWindowDepth(point, 0.5f * tapSpread);
    if (blendAlpha < 0.999f) {
        //Cross-faded: the vanilla surface stays in the depth buffer (the two lie within the guard margin)
        colour.a *= blendAlpha;
        gl_FragDepth = vanillaDepth;
    }

    //Diagnostics (/voxy debug composite view): red = vanilla keeps the pixel (LOD sample behind it, no neighbour on
    // its surface), magenta = a neighbouring texel was used, blue = water handed to vanilla and the water blend,
    // cyan = sky pixel filled from a neighbouring texel (refresh rate), green = dithered pixel with the LOD sample well
    // in front of vanilla (water the handoff missed), yellow = translucent texel over nothing (alpha < 1)
    if (compositeView != 0) {
        if (rejectedBehindVanilla) {
            colour = vec4(1.0f, 0.0f, 0.0f, 1.0f);
        } else if (recovered) {
            colour = vec4(1.0f, 0.0f, 1.0f, 1.0f);
        } else if (waterToVanilla) {
            colour = vec4(0.1f, 0.3f, 1.0f, 1.0f);
        } else if (filled) {
            colour = vec4(0.0f, 1.0f, 1.0f, 1.0f);
        } else if (ditherWater) {
            colour = vec4(0.0f, 1.0f, 0.0f, 1.0f);
        } else if (partialAlpha) {
            colour = vec4(1.0f, 1.0f, 0.0f, 1.0f);
        }
    }
}
