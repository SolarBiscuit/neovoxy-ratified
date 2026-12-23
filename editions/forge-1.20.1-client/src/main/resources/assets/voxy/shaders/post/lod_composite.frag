#version 450 core

//Per-pixel composite: the LOD refresh rate (see LodFrameShaping), and with the circular transition also every frame
// (identity mapping). The LOD image may cover a wider field of view (overscan) and come from a slightly older camera,
// so each screen pixel is mapped into it and the vanilla/LOD owner is decided here per screen pixel from a copy of the
// vanilla depth, with the same rules as the stencil/depth setup: vanilla closer than the handoff start keeps its
// pixel, in the transition band the world-stable dither hands pixels to the LOD, beyond it (or where vanilla has
// nothing) the LOD draws. Water in the band goes to vanilla and lod_water_blend.frag mixes the LOD back in smoothly.
//1.46.0: the band is measured with bandMetric (vanilla's cylindrical section distance), and the output stays
// premultiplied (blended ONE, ONE_MINUS_SRC_ALPHA). Un-premultiplying blew up LOD water whose extension adds a reflection
// beyond its coverage (rgb > alpha): the RGBA8 target clamped it, which showed as white flicker on refresh-rate frames.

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
    if (reprojected != 0 && !lodDepthEmpty(lodDepth) && !lodHasColour(texelFetch(colourTex, lodTexel, 0))
            && lodBoundaryFadeEnd > lodBoundaryFadeStart) {
        //Refresh rate, guard shadow: where vanilla had geometry when the image was drawn, the guard depth kept the LOD
        // terrain behind it out of the image. A swaying vanilla leaf that has moved off such a pixel since then
        // uncovers it, and the sky showed through instead of the LOD terrain behind the tree. Take the farthest
        // LOD texel nearby with colour (what lies behind), within 4 texels (Gale's sway at the band, zoom included).
        //1.46.0: opaque texels first (a translucent texel over nothing is not what lies behind a leaf), compared by
        // depth (monotonic along nearby rays) instead of one unprojection per tap
        //1.48.0 (M5): 24 taps, the 8 directions at 1, 2 and 4 texels, instead of all 80 around the pixel. The search wants
        // any texel of the terrain behind the leaf, and that terrain is wider than the gaps between the taps
        vec3 skyCheck;
        float skyDepth;
        if (!vanillaSurface(UV, skyCheck, skyDepth)) {
            ivec2 lodSize = textureSize(lodDepthTex, 0);
            bool foundOpaque = false;
            bool foundAny = false;
            ivec2 bestTexel = lodTexel;
            float bestDepth = lodDepth;
            for (int i = 0; i < 27; i++) {
                ivec2 offset = ivec2(i % 3 - 1, (i / 3) % 3 - 1) * (1 << (i / 9));
                if (offset == ivec2(0)) continue;
                ivec2 texel = clamp(lodTexel + offset, ivec2(0), lodSize - 1);
                float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
                if (lodDepthEmpty(tapDepth)) continue;
                vec4 tapColour = texelFetch(colourTex, texel, 0);
                if (!lodHasColour(tapColour)) continue;
                bool opaque = tapColour.a >= 0.999f;
                if (foundOpaque && !opaque) continue;
                if (!foundAny || (opaque && !foundOpaque) || DEPTH_SCALAR_COMPARE(bestDepth, tapDepth)) {
                    foundAny = true;
                    foundOpaque = foundOpaque || opaque;
                    bestTexel = texel;
                    bestDepth = tapDepth;
                }
            }
            if (!foundAny) {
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
        //1.46.0: nearest first (rings by screen distance), opaque texels only (a stale leaf is opaque; water over nothing
        // must not spread onto sky pixels), one unprojection per candidate that has colour
        const ivec2 RING[24] = ivec2[24](
                ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1),
                ivec2(1, 1), ivec2(-1, 1), ivec2(1, -1), ivec2(-1, -1),
                ivec2(2, 0), ivec2(-2, 0), ivec2(0, 2), ivec2(0, -2),
                ivec2(2, 1), ivec2(-2, 1), ivec2(2, -1), ivec2(-2, -1),
                ivec2(1, 2), ivec2(-1, 2), ivec2(1, -2), ivec2(-1, -2),
                ivec2(2, 2), ivec2(-2, 2), ivec2(2, -2), ivec2(-2, -2));
        ivec2 lodSize = textureSize(lodDepthTex, 0);
        bool found = false;
        for (int i = 0; i < 24 && !found; i++) {
            ivec2 texel = clamp(lodTexel + RING[i], ivec2(0), lodSize - 1);
            float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
            if (lodDepthEmpty(tapDepth) || texelFetch(colourTex, texel, 0).a < 0.999f) continue;
            if (bandMetric(imagePointAt(texel, tapDepth)) > lodBoundaryFadeEnd + 32.0f) continue;
            found = true;
            lodTexel = texel;
            lodDepth = tapDepth;
        }
        if (!found) {
            discard;
        }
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
            float vanillaMetric = bandMetric(vanillaPosition);
            if (vanillaMetric <= lodBoundaryFadeStart) {
                discard;
            }
            if (waterHandoff != 0 && maskNear(lodTexel)) {
                //LOD water over vanilla geometry: vanilla keeps the pixel and draws its own water, the water blend
                // after vanilla translucents mixes the LOD water in by distance (a dither between two water renderers
                // stays visible on a flat surface)
                if (compositeView == 0) discard;
                waterToVanilla = true;
            } else {
                float lodCoverage = bandCoverage(vanillaMetric, lodBoundaryFadeStart, lodBoundaryFadeEnd);
                if (coverageOverride >= 0.0f) lodCoverage = coverageOverride;
                float guardDistance = vanillaDistance * (1.0f + min(2.0f / max(vanillaDistance, 1.0f), 0.125f));
                float surfaceMargin = guardDistance - vanillaDistance;
                //Smooth handoff: where the LOD sample shows the same surface as vanilla (within the guard margin), the
                // LOD is blended over the vanilla pixel by the coverage instead of dithered, so the band has no speckle
                // at any zoom; where they differ (silhouettes, overhangs) the dither below decides as before
                if (landBlend != 0 && !filled && lodDistance <= guardDistance && lodDistance >= vanillaDistance - surfaceMargin
                        && lodHasColour(texelFetch(colourTex, lodTexel, 0))) {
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
                        if (lodDepthEmpty(tapDepth) || !lodHasColour(texelFetch(colourTex, texel, 0))) continue;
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
        if (!lodHasColour(colour)) {
            colour = texelFetch(colourTex, lodTexel, 0);
        }
    }
    if (!lodHasColour(colour)) {
        discard;
    }
    bool partialAlpha = colour.a < 0.999f;
    //The LOD colour is premultiplied (cleared to 0, translucents blended over it) and composited as such
    colour.rgb = applyLodFog(colour.rgb, colour.a, point);
    gl_FragDepth = lodWindowDepth(point, 0.5f * tapSpread);
    if (blendAlpha < 0.999f) {
        //Cross-faded: the vanilla surface stays in the depth buffer (the two lie within the guard margin)
        colour *= blendAlpha;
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
