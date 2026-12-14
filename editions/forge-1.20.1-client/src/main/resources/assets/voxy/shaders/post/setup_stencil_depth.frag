#version 450 core
#ifdef COMBINED_GUARD
#extension GL_ARB_shader_stencil_export : require
#endif

layout(binding = 0) uniform sampler2D depthTex;
layout(location = 1) uniform vec2 scaleFactor;
layout(location = 2) uniform mat4 inverseVanillaMvp;
layout(location = 6) uniform float lodBoundaryFadeStart;
layout(location = 7) uniform float lodBoundaryFadeEnd;
layout(location = 8) uniform ivec3 cameraBlockOrigin;
layout(location = 9) uniform vec3 cameraFraction;
layout(location = 10) uniform int boundaryGuardPass;
layout(location = 11) uniform mat4 voxyMvp;
layout(location = 12) uniform int clipZeroToOne;
//LOD refresh rate (LodFrameShaping): the LOD target may cover a wider field of view than the screen (overscan factor,
// 1 = same). With ownershipMode the image is reprojected between refreshes and the composite decides vanilla/LOD per
// screen pixel, so the LOD draws behind vanilla too: a gap in vanilla geometry (leaf hole, crack between blocks) that
// moves onto a pixel vanilla covered when the image was drawn must still find LOD content there, or the sky shows
layout(location = 13) uniform float lodToScreenScale;
//1: the refresh-rate composite (reprojected image), 2: the per-pixel composite at the current frame (circular
// transition without a refresh rate). In both the composite decides ownership, so every band pixel gets the guard
// depth; mode 2 keeps the vanilla pixels closer than the transition start (NEAR) as without it
layout(location = 14) uniform int ownershipMode;
//Diagnostics (CompositeDebug, /voxy debug handoff compare): band coverage forced to 0 or 1, negative = normal
layout(location = 15) uniform float coverageOverride;

#import <voxy:util/depthutils.glsl>
#import <voxy:util/band.glsl>

in vec2 UV;

//Window depth <-> NDC z for the current GL clip mode. 1.20.1 never enables glClipControl, so vanilla depth is
// 0.5*ndc+0.5 and so is Voxy's (USE_ZERO_ONE_DEPTH only describes the shape of Voxy's projection matrix). Reading
// vanilla depth through SCREEN2NDC as on 26.1.2 (zero-to-one device) doubled every distance here.
float windowToNdcDepth(float depth) {
    return clipZeroToOne != 0 ? depth : depth * 2.0 - 1.0;
}

float ndcToWindowDepth(float ndcDepth) {
    return clipZeroToOne != 0 ? ndcDepth : ndcDepth * 0.5 + 0.5;
}

//Cells in world space, so the dither pattern stays on the terrain instead of crawling with the camera. 1/8 block, or
// smaller (power of two steps, down to 1/128) once a zoom mod makes a 1/8 block cell span more than a pixel: fixed
// 1/8 block cells turned into blocky multi-pixel noise in the handoff band when zoomed in
float stableWorldDither(vec3 cameraRelativePosition, int cellsPerBlock) {
    ivec3 cell = cameraBlockOrigin * cellsPerBlock
            + ivec3(floor((cameraRelativePosition + cameraFraction) * float(cellsPerBlock)));
    uint hash = uint(cell.x) * 0x8da6b343u;
    hash ^= uint(cell.y) * 0xd8163841u;
    hash ^= uint(cell.z) * 0xcb1ab31fu;
    hash ^= hash >> 16u;
    hash *= 0x7feb352du;
    hash ^= hash >> 15u;
    return (float(hash & 1023u) + 0.5) * (1.0 / 1024.0);
}

void main() {
    vec2 screenUv = (UV - 0.5) * lodToScreenScale + 0.5;
    if (any(lessThan(screenUv, vec2(0.0))) || any(greaterThan(screenUv, vec2(1.0)))) {
        discard;//overscan margin: no vanilla there, the LOD draws
    }
    float vanillaDepth = texture(depthTex, screenUv * scaleFactor).r;
    if (ownershipMode == 1) {
        //1.46.1: the overscanned LOD texel lies across screen pixels (its grid is 1/1.1 of a pixel, never aligned) and the
        // image is shown for several frames while the view drifts, so it must hold the LOD content of every screen pixel
        // it can land on. One nearest sample took the guard from a neighbour: over water at a grazing angle that pixel's
        // seabed is a block or more nearer, the guard then rejected the LOD seabed, the LOD water was stored over
        // nothing, and the water blend (scalar alpha) showed the sand through it untinted: a pale band at the hand-over
        // that only appeared while the refresh rate was engaged. The guard now uses the farthest of the 3x3 screen pixels
        // around the texel, and a texel touching sky gets none. The composite still decides per screen pixel.
        ivec2 depthSize = textureSize(depthTex, 0);
        ivec2 centre = ivec2(floor(screenUv * scaleFactor * vec2(depthSize)));
        for (int i = 0; i < 9; i++) {
            ivec2 p = clamp(centre + ivec2(i % 3 - 1, i / 3 - 1), ivec2(0), depthSize - 1);
            float tap = texelFetch(depthTex, p, 0).r;
            if (abs(tap - FAR) < 1e-5) {
                discard;
            }
            vanillaDepth = REDUCTION(vanillaDepth, tap);
        }
    }
    if (abs(vanillaDepth - FAR) < 1e-5) {
        discard;
    }

    vec3 cameraRelativePosition = vec3(0.0);
    bool handedToLod = false;
    bool inBand = false;
    if (lodBoundaryFadeEnd > lodBoundaryFadeStart) {
        vec4 cameraRelative = inverseVanillaMvp
                * vec4(screenUv * 2.0 - 1.0, windowToNdcDepth(vanillaDepth), 1.0);
        cameraRelativePosition = cameraRelative.xyz / cameraRelative.w;

        //1.46.0: band metric of util/band.glsl (vanilla's cylindrical section distance), as every other band test
        float cameraDistance = bandMetric(cameraRelativePosition);
        if (cameraDistance > lodBoundaryFadeStart) {
            inBand = true;
            float lodCoverage = bandCoverage(cameraDistance, lodBoundaryFadeStart, lodBoundaryFadeEnd);
            if (coverageOverride >= 0.0) lodCoverage = coverageOverride;
            //coverage is 1 from the fade end on and the dither stays below 1, so everything past it is handed over
            //World size of one screen pixel at this depth: the next pixel up unprojected at the same depth
            //(only picks a power of two cell size, so an approximate screen height is enough)
            float pixelNdc = 2.0 / max(float(textureSize(depthTex, 0).y), 1.0);
            vec4 nextPixel = inverseVanillaMvp
                    * vec4(screenUv * 2.0 - 1.0 + vec2(0.0, pixelNdc), windowToNdcDepth(vanillaDepth), 1.0);
            float pixelBlocks = length(nextPixel.xyz / nextPixel.w - cameraRelativePosition);
            int cellsPerBlock = int(clamp(exp2(floor(log2(1.0 / max(pixelBlocks, 1.0 / 128.0)))), 8.0, 128.0));
            handedToLod = stableWorldDither(cameraRelativePosition, cellsPerBlock) < lodCoverage;
        }
    }

    //Guard pass: every pixel handed to the LOD keeps a slightly pushed-back vanilla depth, so LOD geometry behind the
    // vanilla surface (caves under a missing, culled or coarser LOD surface) is rejected and the pixel stays empty;
    // empty LOD pixels show the vanilla terrain underneath (ssao.comp outputs them transparent)
    //Reprojected LOD image: no vanilla-owned pixels at all, only the guard depth on every band pixel (handed or not, the
    // dither pattern moves with the camera between refreshes); the composite picks the owner per screen pixel
    if (ownershipMode != 0) {
        if (inBand) {
            handedToLod = true;
        } else if (ownershipMode == 1) {
            discard;
        }
    }

    #ifdef COMBINED_GUARD
    //One pass for both: the stencil reference comes from the shader (1 = LOD may draw, 0 = vanilla keeps the pixel)
    if (!handedToLod) {
        gl_FragDepth = NEAR;
        gl_FragStencilRefARB = 0;
        return;
    }
    //Stencil bit 4: vanilla geometry in the band (the water handoff of the composite and the water blend use it)
    gl_FragStencilRefARB = inBand ? 5 : 1;
    #else
    if (boundaryGuardPass != 0) {
        if (!handedToLod) {
            discard;
        }
    #endif
    {

        float rayLength = max(length(cameraRelativePosition), 1.0);
        vec3 guardedPosition = cameraRelativePosition
                * (1.0 + min(2.0 / rayLength, 0.125));
        vec4 guardedClip = voxyMvp * vec4(guardedPosition, 1.0);
        float guardedDepth = ndcToWindowDepth(guardedClip.z / guardedClip.w);
        gl_FragDepth = gl_DepthRange.diff * guardedDepth + gl_DepthRange.near;
        return;
    }
    #ifndef COMBINED_GUARD
    }
    #endif

    //Vanilla keeps the pixel (depth NEAR + stencil) unless the handoff gives it to the LOD
    if (handedToLod) {
        discard;
    }

    gl_FragDepth = NEAR;
}
