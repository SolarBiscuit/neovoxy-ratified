//Shared by lod_composite.frag and lod_water_blend.frag: the LOD image, the vanilla depth copy, the mapping of a screen
// pixel into the image (rotation exact, the LOD point then moved to the current camera) and the LOD fog. Uniform
// locations are set by NormalRenderPipeline.bindCompositeUniforms for both.

layout(binding = 0) uniform sampler2D lodDepthTex;
layout(binding = 3) uniform sampler2D colourTex;
layout(binding = 4) uniform sampler2D vanillaDepthTex;
//1 where a LOD translucent surface drew over vanilla geometry in the band (NormalRenderPipeline.afterTranslucent)
layout(binding = 5) uniform sampler2D translucentMask;

layout(location = 1) uniform mat4 invVanillaMvp;
layout(location = 2) uniform mat4 vanillaMvp;
layout(location = 3) uniform mat4 imageMvp;
layout(location = 4) uniform vec2 fogParams;
layout(location = 5) uniform vec4 fogColour;
layout(location = 6) uniform int fogShape;
layout(location = 7) uniform float fogIntensity;
layout(location = 8) uniform float fogDensity;
layout(location = 9) uniform int linearFog;
layout(location = 10) uniform int clipZeroToOne;
layout(location = 11) uniform float lodDepthBias;
layout(location = 12) uniform mat4 invImageMvp;
layout(location = 13) uniform vec3 imageToCurrent;
layout(location = 14) uniform float lodBoundaryFadeStart;
layout(location = 15) uniform float lodBoundaryFadeEnd;
layout(location = 16) uniform ivec3 cameraBlockOrigin;
layout(location = 17) uniform vec3 cameraFraction;
//Diagnostics (CompositeDebug): band coverage forced to 0/1 (negative = normal), and the composite view
layout(location = 18) uniform float coverageOverride;
layout(location = 19) uniform int compositeView;
//Water in the band goes to vanilla and is blended after vanilla translucents (option lodWaterBlend)
layout(location = 20) uniform int waterHandoff;
//1 in the refresh-rate composite (the image may be older than the vanilla frame and overscanned), 0 at the current frame
layout(location = 21) uniform int reprojected;
//Land and leaves in the band cross-fade from vanilla to the LOD where both show the same surface (option lodLandBlend)
layout(location = 22) uniform int landBlend;
//1.46.0: 1 when the fog is vanilla's own (required, or closed in by another mod): the LODs fog at their true distance,
// exactly like the vanilla terrain next to them. 0: NeoVoxy's optional fog, at twice the distance (the look it is tuned on)
layout(location = 23) uniform int exactFog;
//1.48.0: NeoVoxy's optional fog while another mod's closed-in fog is being released: start, end, intensity, density
layout(location = 24) uniform vec4 fadingFog;

#import <voxy:util/depthutils.glsl>
#import <voxy:util/fog.glsl>
#import <voxy:util/band.glsl>

float windowToNdcDepth(float depth) {
    return clipZeroToOne != 0 ? depth : depth * 2.0f - 1.0f;
}

float ndcToWindowDepth(float ndcDepth) {
    return clipZeroToOne != 0 ? ndcDepth : ndcDepth * 0.5f + 0.5f;
}

//Same as setup_stencil_depth.frag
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

//Screen pixel -> LOD image: the view direction through this pixel, projected with the image's camera
bool mapToImage(vec2 screenUv, out vec2 imageUv, out ivec2 lodTexel) {
    vec4 farPoint = invVanillaMvp * vec4(screenUv * 2.0f - 1.0f, 1.0f, 1.0f);
    vec4 imageClip = imageMvp * vec4(farPoint.xyz / farPoint.w, 0.0f);
    imageUv = vec2(0.0f);
    lodTexel = ivec2(0);
    if (imageClip.w <= 0.0f) {
        return false;
    }
    imageUv = imageClip.xy / imageClip.w * 0.5f + 0.5f;
    if (any(lessThan(imageUv, vec2(0.0f))) || any(greaterThan(imageUv, vec2(1.0f)))) {
        return false;
    }
    ivec2 lodSize = textureSize(lodDepthTex, 0);
    lodTexel = clamp(ivec2(imageUv * vec2(lodSize)), ivec2(0), lodSize - 1);
    return true;
}

bool lodDepthEmpty(float depth) {
    return depth == 0.0f || depth == 1.0f;
}

//1.46.0: a LOD texel has colour when it has coverage or adds light. The colour is premultiplied, and water shaded by an
// extension (dual-source blending) can add a reflection over nothing (rgb > 0 at alpha 0), so alpha alone is not enough
bool lodHasColour(vec4 colour) {
    return colour.a > 0.0f || max(colour.r, max(colour.g, colour.b)) > 0.0f;
}

//Translucent mask at the texel or any of its 8 neighbours: a stale or rotated image can put the mask edge a texel off
// the screen pixel, which dropped band water pixels back to the dither
bool maskNear(ivec2 texel) {
    ivec2 lodSize = textureSize(lodDepthTex, 0);
    for (int i = 0; i < 9; i++) {
        ivec2 t = clamp(texel + ivec2(i % 3 - 1, i / 3 - 1), ivec2(0), lodSize - 1);
        if (texelFetch(translucentMask, t, 0).r > 0.5f) return true;
    }
    return false;
}

//Camera-relative point (current camera) of a LOD texel
vec3 imagePointAt(ivec2 texel, float depth) {
    vec2 texelUv = (vec2(texel) + 0.5f) / vec2(textureSize(lodDepthTex, 0));
    vec4 imagePoint = invImageMvp * vec4(texelUv * 2.0f - 1.0f, windowToNdcDepth(depth), 1.0f);
    return imagePoint.xyz / imagePoint.w + imageToCurrent;
}

//Camera-relative vanilla surface at this screen pixel, false where vanilla has nothing
bool vanillaSurface(vec2 screenUv, out vec3 position, out float vanillaDepth) {
    vanillaDepth = texelFetch(vanillaDepthTex, ivec2(gl_FragCoord.xy), 0).r;
    position = vec3(0.0f);
    if (abs(vanillaDepth - FAR) < 1e-5) {
        return false;
    }
    vec4 vanillaPoint = invVanillaMvp * vec4(screenUv * 2.0f - 1.0f, windowToNdcDepth(vanillaDepth), 1.0f);
    position = vanillaPoint.xyz / vanillaPoint.w;
    return true;
}

//Vanilla window depth of a LOD point, pulled towards the camera by the handoff bias plus extraBlocks
float lodWindowDepth(vec3 point, float extraBlocks) {
    vec3 depthPoint = point;
    if (lodDepthBias > 0.0f) {
        float pointDistance = max(length(point), 1.0f);
        depthPoint *= max(1.0f - (lodDepthBias + 0.002f * pointDistance + extraBlocks) / pointDistance, 0.0f);
    }
    vec4 depthClip = vanillaMvp * vec4(depthPoint, 1.0f);
    float depth = ndcToWindowDepth(depthClip.z / depthClip.w);
    depth = REDUCTION2(FAR+CLOSER_SIGN*(2.0f/((1<<24)-1)), depth);
    return gl_DepthRange.diff * depth + gl_DepthRange.near;
}

#ifdef VOXY_EXT_FOG
//@VOXY_EXT_FOG
#import <voxy:post/ext_fog.glsl>
#endif

//LOD fog on premultiplied colour (1.46.0: the composites no longer un-premultiply, see lod_composite.frag), at the
// camera-relative LOD point. Vanilla's own fog (exactFog) uses the true distance; NeoVoxy's optional fog keeps the
// legacy distance, which on 1.20.1 is exactly twice the true one (window depth read as zero-to-one NDC), so its look
// does not change and the second unprojection is gone
vec3 applyLodFog(vec3 rgb, float alpha, vec3 point) {
    float builtIn = 1.0;
#ifdef VOXY_EXT_FOG
    //API 4: extension fog first; it scales the optional built-in fog below
    rgb = extensionFog(rgb, alpha, point, builtIn);
#endif
    //linearFog 1: vanilla's own fog (required, or closed in, 1.46.1), applied like on the vanilla terrain; extensions
    // (builtIn) only scale NeoVoxy's optional fog
    float intensity = linearFog != 0 ? fogIntensity : fogIntensity * clamp(builtIn, 0.0, 1.0);
    if (intensity <= 0.0) {
        return rgb;
    }
    float dist = getFragDistance(fogShape, point);
    if (fadingFog.z > 0.0) {
        float fading = fogAmount(dist * 2.0, fadingFog.xy, fadingFog.w, false) * fadingFog.z * clamp(builtIn, 0.0, 1.0);
        rgb = mix(rgb, fogColour.rgb * alpha, clamp(fading, 0.0, 1.0));
    }
    float fogLerp = fogAmount(exactFog == 0 ? dist * 2.0 : dist, fogParams, fogDensity, linearFog != 0);
    return mix(rgb, fogColour.rgb * alpha, clamp(fogLerp * intensity, 0.0, 1.0));
}

//Depth-aware upscale: bilinear over the 2x2 LOD texels around the sample, but only texels on the same surface as the
// nearest one (similar distance) and with colour. Also interpolates the point (exact on planes) and reports the
// distance spread of the taps used. Plain bilinear mixed colours across block edges and blended in empty texels
vec4 sampleLodColour(vec2 imageUv, float lodDistance, bool requireMask, inout vec3 point, out float tapSpread) {
    ivec2 lodSize = textureSize(lodDepthTex, 0);
    vec2 texelPos = imageUv * vec2(lodSize) - 0.5f;
    ivec2 baseTexel = ivec2(floor(texelPos));
    vec2 frac = texelPos - vec2(baseTexel);
    float tolerance = 0.5f + lodDistance * 0.02f;
    //1.44.4: only taps of the same kind of texel as the nearest one: water over LOD seabed (alpha 1) and water over
    // nothing (a scalar alpha) averaged and then un-premultiplied gave pale water along the hand-over on refresh-rate
    // frames (the overscanned image is always resampled there)
    ivec2 nearestTexel = clamp(ivec2(floor(texelPos + 0.5f)), ivec2(0), lodSize - 1);
    vec4 nearestColour = texelFetch(colourTex, nearestTexel, 0);
    float nearestAlpha = lodHasColour(nearestColour) ? nearestColour.a : -1.0f;
    vec4 accum = vec4(0.0f);
    vec3 pointAccum = vec3(0.0f);
    float weightSum = 0.0f;
    float minTapDistance = 1e30f;
    float maxTapDistance = 0.0f;
    for (int i = 0; i < 4; i++) {
        ivec2 offset = ivec2(i & 1, i >> 1);
        ivec2 texel = clamp(baseTexel + offset, ivec2(0), lodSize - 1);
        float tapDepth = texelFetch(lodDepthTex, texel, 0).r;
        if (lodDepthEmpty(tapDepth)) continue;
        vec4 tapColour = texelFetch(colourTex, texel, 0);
        if (!lodHasColour(tapColour)) continue;
        if (nearestAlpha >= 0.0f && abs(tapColour.a - nearestAlpha) > 0.2f) continue;
        if (requireMask && texelFetch(translucentMask, texel, 0).r < 0.5f) continue;
        vec3 tapPoint = imagePointAt(texel, tapDepth);
        float tapDistance = length(tapPoint);
        if (abs(tapDistance - lodDistance) > tolerance) continue;
        float w = (offset.x == 1 ? frac.x : 1.0f - frac.x) * (offset.y == 1 ? frac.y : 1.0f - frac.y);
        accum += tapColour * w;
        pointAccum += tapPoint * w;
        weightSum += w;
        minTapDistance = min(minTapDistance, tapDistance);
        maxTapDistance = max(maxTapDistance, tapDistance);
    }
    tapSpread = 0.0f;
    if (weightSum <= 1e-4f) {
        return vec4(0.0f);
    }
    tapSpread = max(maxTapDistance - minTapDistance, 0.0f);
    //Interpolated depth only on one surface: across leaf layers it averaged depths that belong to none of them
    if (tapSpread <= 1.0f) {
        point = pointAccum / weightSum;
    } else {
        tapSpread = 0.0f;
    }
    return accum / weightSum;
}
