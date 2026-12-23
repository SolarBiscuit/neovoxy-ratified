#version 460 core
//Use quad shuffling to compute fragment mip
//#extension GL_KHR_shader_subgroup_quad: enable
#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#ifdef USE_NV_BARRY
#extension GL_NV_fragment_shader_barycentric: require
#endif

layout(binding = 0) uniform sampler2D blockModelAtlas;
layout(binding = 2) uniform sampler2D depthTex;
#if defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
layout(binding = 6) uniform sampler2D vanillaBlockAtlas;//EnvironmentalWaterCompat.ATLAS_UNIT
#endif

//#define DEBUG_RENDER

//TODO: need to fix when merged quads have discardAlpha set to false but they span multiple tiles
// however they are not a full block

layout(location = 0) in flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) in vec2 uv;
#endif
layout(location = 3) in vec3 trackLocalPosition;
layout(location = 4) in flat uvec2 sectionPackedPos;
layout(location = 5) in float leafAo;
#ifdef TRANSLUCENT
layout(location = 6) in vec2 bathymetryCell;
layout(location = 10) in flat uint bathymetryPool;//8 and 9 are taken by Voxy Server Side's injected varyings
#endif
layout(binding = 2, std430) readonly buffer TrackReplacementBlocks { ivec4 replacedTracks[]; };

#ifdef DEBUG_RENDER
layout(location = 7) in flat uint quadDebug;
#endif


#ifndef PATCHED_SHADER
#if defined(VOXY_EXT_DUAL_SOURCE) && defined(VOXY_EXT_FRAGMENT) && defined(TRANSLUCENT)
//LOD shader extensions: premultiplied colour plus the per-channel share of what is behind (GL_SRC1_COLOR)
layout(location = 0, index = 0) out vec4 outColour;
layout(location = 0, index = 1) out vec4 outKeep;
#define VOXY_EXT_WRITE_KEEP
#else
layout(location = 0) out vec4 outColour;
#endif
#else

//Bind the model buffer and import the model system as we need it
#define MODEL_BUFFER_BINDING 3
#import <voxy:lod/block_model.glsl>

#endif

#import <voxy:lod/gl46/bindings.glsl>
#define BATHYMETRY_POOL_BINDING 6//BathymetryRampManager.POOL_DRAW_BINDING (below the packs' SSBOs at 10+)
#import <voxy:lod/bathymetry.glsl>
#ifndef PATCHED_SHADER
#define LIGHTING_SAMPLER_BINDING 1//LightMapHelper.bind(1) in MDICSectionRenderer, for voxyExt_lightmap
#endif
#import <voxy:lod/lighting.glsl>
#import <voxy:lod/pos_util.glsl>
#define VOXY_EXT_STAGE_FRAGMENT
#import <voxy:lod/ext/api.glsl>
#import <voxy:util/band.glsl>
#ifdef VOXY_EXT_RUN_ANY
layout(location = 11) in flat uvec2 voxyExtFlat;
layout(location = 12) in vec4 voxyExtVary;
#endif
#if defined(VOXY_EXT_OPAQUE_DEPTH) && defined(TRANSLUCENT) && defined(VOXY_EXT_RUN_FRAGMENT)
layout(binding = 7) uniform sampler2D voxyExtOpaqueDepth;//MDICSectionRenderer.EXT_OPAQUE_DEPTH_UNIT
#endif
//@VOXY_EXT_CODE


#import <voxy:util/depthutils.glsl>


vec4 uint2vec4RGBA(uint colour) {
    return vec4((uvec4(colour)>>uvec4(24,16,8,0))&uvec4(0xFF))/255.0;
}

uint unpackAlpha8(float alpha) {
    return uint(round(clamp(alpha, 0.0, 1.0) * 255.0));
}

//The full-resolution atlas alpha at texPos, for the cutout test and the tint mask (its lowest bit): read once, on first use
float mip0Alpha = -1.0;
float sampleMip0Alpha(vec2 texturePos) {
    if (mip0Alpha < 0.0) mip0Alpha = textureLod(blockModelAtlas, texturePos, 0).a;
    return mip0Alpha;
}

bool sampleTintMask(vec2 texturePos) {
    return (unpackAlpha8(sampleMip0Alpha(texturePos)) & 1u) != 0u;
}

vec4 clearTintMaskFromColour(vec4 colour) {
    colour.a = float(unpackAlpha8(colour.a) & 0xFEu) / 255.0;
    return colour;
}

//bool useMipmaps() {
//    return (interData.x&2u)==0u;
//}

uint tintingState() {
    return (interData.x>>2)&3u;
}

bool modelIsLeaf() {
    return ((interData.w >> 12u) & 1u) != 0u;
}

bool modelOverflowsLeaf() {
    return ((interData.w >> 15u) & 1u) != 0u;
}

bool useDiscard() {
    return (interData.x&1u)==1u;
}

bool useBalancedLeafCutout() {
    return ((interData.x >> 1u) & 1u) == 1u;
}

bool useIndependentWaterBoundary() {
    return ((interData.w >> 11u) & 1u) == 1u;
}

bool useOriginalLeafHandoff() {
    return useBalancedLeafCutout() || ((interData.w >> 12u) & 1u) == 1u;
}

bool useCoarseFluidProxy() {
    return ((interData.w >> 13u) & 1u) == 1u;
}

vec2 varyBalancedLeafUV(vec2 localUV, vec2 tile, out uint transform, out uint leafHash) {
    uvec2 tilePos = uvec2(max(tile, vec2(0.0f)));
    uint hash = interData.w >> 16u;
    hash ^= tilePos.x * 0x9e3779b9u;
    hash ^= tilePos.y * 0x85ebca6bu;
    hash ^= hash >> 16u;
    hash *= 0x7feb352du;
    hash ^= hash >> 15u;
    leafHash = hash;
    transform = hash & 7u;
    if ((transform & 1u) != 0u) localUV = localUV.yx;
    if ((transform & 2u) != 0u) localUV.x = 1.0f - localUV.x;
    if ((transform & 4u) != 0u) localUV.y = 1.0f - localUV.y;
    return fract(localUV + vec2((hash >> 3u) & 3u, (hash >> 5u) & 3u) / 16.0f);
}

bool sparseBalancedLeafHole(vec2 localUV, uint hash) {
    uvec2 pixel = uvec2(clamp(floor(localUV * 16.0f), vec2(0.0f), vec2(15.0f)));
    hash ^= pixel.x * 0x27d4eb2du;
    hash ^= pixel.y * 0x165667b1u;
    hash ^= hash >> 15u;
    hash *= 0x85ebca6bu;
    return (hash & 63u) == 0u;
}

uint getFace() {
    return (interData.x>>4)&7u;
}


uint getModelId() {
    return interData.x>>16;
}

//Model atlas cells: 256 columns, and as many rows as the atlas currently holds (it grows by rows as models bake)
vec2 atlasCells() {
    return vec2(256.0, float(textureSize(blockModelAtlas, 0).y) / 32.0);
}

vec2 getBaseUV() {
    uint face = getFace();
    uint modelId = interData.x>>16;
    vec2 modelUV = vec2(modelId&0xFFu, (modelId>>8)&0xFFu)/atlasCells();
    return modelUV + (vec2(face>>1, face&1u) * (1.0/(vec2(3.0, 2.0)*atlasCells())));
}

#ifndef UP_FACE_TINT
#define UP_FACE_TINT 1.0
#define DOWN_FACE_TINT 0.5
#endif

vec2 getOverflowBushyUV(vec2 localUV) {
    uint modelId = interData.x>>16;
    vec2 modelUV = vec2(modelId&0xFFu, (modelId>>8)&0xFFu)/atlasCells();
    vec2 sampleUV = localUV;
    uint face = getFace();
    if (face == 1u) {
        if (gl_FrontFacing) {
            // Pack UP rotation 270 CW.
            sampleUV = vec2(1.0 - localUV.y, localUV.x);
        } else {
            // Pack DOWN rotation 90 on the back of the Y plane.
            sampleUV = vec2(localUV.y, 1.0 - localUV.x);
        }
    }
    return modelUV + sampleUV * vec2(2.0, 2.0) / (vec2(3.0, 2.0)*atlasCells());
}

//Rainbow's leaf cards are shade:false on both sides; their shading is smooth-lighting AO (leafAo)
float overflowFacingShade() {
    return modelOverflowsLeaf() ? abs(leafAo) : 1.0;//negative: distant leaf cube face shade
}

//Depth tint is for water only (interData.w bit 11 = model uses the fluid datum = water); ice, stained glass etc
// in the same section keep their colour and skip the pool loads
vec4 applyBathymetryTint(vec4 colour) {
#ifdef TRANSLUCENT
    if (bathymetrySettings.enabled >= 0.5 && useIndependentWaterBoundary()) {
        colour = bathymetryTintColourRamp(colour, bathymetrySampleRamp(bathymetryPool, bathymetryCell));
    }
#endif
    return colour;
}

#ifdef PATCHED_SHADER
struct VoxyFragmentParameters {
    //TODO: pass in derivative data
    vec4 sampledColour;
    vec2 tile;
    vec2 uv;
    uint face;
    uint modelId;
    vec2 lightMap;
    vec4 tinting;
    uint customId;//Same as iris's modelId
};

void voxy_emitFragment(VoxyFragmentParameters parameters);
#else

bool lodShouldTint(vec2 texturePos) {
    //Conditional tinting, TODO: FIXME: this is better but still not great, try encode data into the top bit of alpha so its per pixel

    uint tintingFunction = tintingState();
    bool doTint = tintingFunction==2;//Always tint if function == 2
    if (tintingFunction == 1) {//partial tint
        doTint = (modelIsLeaf() && !modelOverflowsLeaf()) || sampleTintMask(texturePos);
    }
    return doTint;
}

vec4 computeColour(bool doTint, vec4 colour) {
    if (doTint) {
        colour *= uint2vec4RGBA(interData.z).yzwx;
    }
    colour = (colour * uint2vec4RGBA(interData.y)) + vec4(0,0,0,float(interData.w&0xFFu)/255);
    colour = applyBathymetryTint(colour);
    return colour;
}

#endif

#if defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
//Water texture pack compat: the live vanilla water sprite (current animation frame, vanilla mipmaps) in world space,
// 16 texels per block at every LOD like vanilla still water, instead of the frame baked into the Voxy atlas
bool useLiveWater() {
    return voxyDebug.z > 0.5 && useIndependentWaterBoundary() && liveWaterSprite.z > liveWaterSprite.x;
}

vec2 liveWaterBlockUv() {
    uint face = (interData.x >> 4u) & 7u;
    return face < 2u ? trackLocalPosition.xz : (face < 4u ? trackLocalPosition.xy : trackLocalPosition.zy);
}

//dx/dy: screen derivatives of blockUv, taken by the caller while every fragment is still running
vec4 sampleLiveWater(vec2 blockUv, vec2 dx, vec2 dy) {
    vec2 spriteSize = liveWaterSprite.zw - liveWaterSprite.xy;
    vec2 atlasUv = liveWaterSprite.xy + fract(blockUv) * spriteSize;
    return textureGrad(vanillaBlockAtlas, atlasUv, dx * spriteSize, dy * spriteSize);
}
#endif

bool hasDedicatedTrack() {
    if (trackReplacement.x < 0.5 || ((interData.w >> 14u) & 1u) == 0u) return false;
    uint face = (interData.x >> 4u) & 7u;
    vec3 inside = trackLocalPosition;
    uint axis = face < 2u ? 1u : (face < 4u ? 2u : 0u);
    inside[axis] += (face & 1u) == 0u ? 0.001 : -0.001;
    ivec3 block = ivec3(floor(inside)) + baseSectionPos * 32;
    vec3 origin = vec3((block >> 4) * 16 - baseSectionPos * 32) - cameraSubPos;
    float distanceSq = dot(origin, origin);
    if (distanceSq < trackReplacement.y || distanceSq > trackReplacement.z) return false;
    //1.46.0: a zero-length table cannot underflow the mask, and probing is capped (the table is at most half full)
    uint tableLength = uint(replacedTracks.length());
    if (tableLength == 0u) return false;
    uint mask = tableLength - 1u;
    uint slot = (uint(block.x) * 73856093u ^ uint(block.y) * 19349663u ^ uint(block.z) * 83492791u) & mask;
    uint probes = min(tableLength, 64u);
    for (uint i = 0u; i < probes; i++) {
        ivec4 entry = replacedTracks[slot];
        if (entry.w == 0) return false;
        if (all(equal(entry.xyz, block))) return true;
        slot = (slot + 1u) & mask;
    }
    return false;
}

void main() {
    bathymetrySettings.enabled = bathymetryDepth.x;
    bathymetrySettings.intensity = bathymetryDepth.y;
    bathymetrySettings.shallowDepth = bathymetryDepth.z;
    bathymetrySettings.deepDepth = bathymetryDepth.w;
    bathymetrySettings.shallowTint = bathymetryShallowTint.rgb;
    bathymetrySettings.deepTint = bathymetryDeepTint.rgb;
    if (hasDedicatedTrack()) discard;
//vec2 uv = vec2(0);
    //Tile is the tile we are in
    vec2 tile;
    #ifdef USE_NV_BARRY
    #ifdef USE_SINGLE_TRI
    if (gl_BaryCoordNV.x>=0.5||gl_BaryCoordNV.y>=0.5) discard;
    vec2 uv = gl_BaryCoordNV.yx*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1)*2;
    #else
    vec2 uv = mix(gl_BaryCoordNV.yx, 1-gl_BaryCoordNV.xz, gl_PrimitiveID&1)*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1);
    #endif
    #endif

    uint leafTransform = 0u;
    uint leafHash = 0u;
    #ifdef USE_NV_BARRY
    vec2 tileUv = uv;//the single-triangle path draws past the quad and relies on the tile test below
    #else
    //Seam padding (quad_util paddedCornerMask) runs the uv a fraction of a texel past the quad: stay on the edge texels
    vec2 tileUv = clamp(uv, vec2(0.0), vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu) + (1.0 - 1.0/1024.0));
    #endif
    vec2 localUV = modf(tileUv, tile);
    // Leaf cubes keep vanilla's 16 texels per block at every LOD: a coarse cell (2^lvl blocks) repeats the
    // texture instead of stretching one leaf texture over the whole cell. tile stays in cells for the bounds test.
    bool leafCube = modelIsLeaf() && !modelOverflowsLeaf();
    float leafScale = leafCube ? float(1u << getLoDLevel(sectionPackedPos)) : 1.0f;
    vec2 leafTile = tile;
    if (leafCube) {
        localUV = modf(tileUv * leafScale, leafTile);
    }
    if (useBalancedLeafCutout()) {
        localUV = varyBalancedLeafUV(localUV, leafTile, leafTransform, leafHash);
    }
    vec2 uv2 = localUV*(1.0/(vec2(3.0,2.0)*atlasCells()));
    vec4 colour;
    vec2 texPos = modelOverflowsLeaf() ? getOverflowBushyUV(localUV) : (uv2 + getBaseUV());
    if (modelOverflowsLeaf() && voxyDebug.x == 2.0) {
        #ifndef PATCHED_SHADER
        outColour = vec4(0.25, 0.45, 0.25, 1.0);//perf debug: flat leaf cards, no texture/cutout
        #endif
        return;
    }

    //1.47.0: every derivative is taken first, then the fragments that cannot draw leave, and only the rest read the atlas.
    // Fragments outside the quad or owned by a built vanilla chunk used to pay for the (often anisotropic) fetch as well
    vec2 uvDx = dFdx(uv), uvDy = dFdy(uv);
    #if defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
    vec2 liveWaterUv = liveWaterBlockUv();
    vec2 liveWaterDx = dFdx(liveWaterUv), liveWaterDy = dFdy(liveWaterUv);
    #endif
    #ifdef VOXY_EXT_RUN_FRAGMENT
    //Derivatives for the extension normal must be taken before the helper invocations leave
    //1.48.0 (M27): a quad seen exactly edge on has no area, and normalising that gave the extensions a NaN normal
    vec3 voxyExtGeo = cross(dFdx(trackLocalPosition), dFdy(trackLocalPosition));
    float voxyExtGeoLength = dot(voxyExtGeo, voxyExtGeo);
    voxyExtGeo = voxyExtGeoLength > 1e-20 ? voxyExtGeo * inversesqrt(voxyExtGeoLength) : vec3(0.0, 1.0, 0.0);
    #endif

    //If we are in shaders and are a helper invocation, just exit, as it enables extra performance gains for small sized
    // fragments, we do this here after derivative computation
    //Trying it with all shaders
    //#ifdef PATCHED_SHADER
    #ifndef PATCHED_SHADER_ALLOW_DERIVATIVES
    if (gl_HelperInvocation) {
        return;
    }
    #endif
    //#endif

    if (any(notEqual(clamp(tile, vec2(0), vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)), tile))) {
        discard;
        return;
    }

    // Circular handoff: closer than the transition start the LOD behaves exactly as without it (vanilla sections that
    // are built own their volume through the chunk-bound mask, sections vanilla has not built yet are filled by the
    // LOD instead of opening onto caves); from the start on the stencil/depth setup decides ownership. Water and other
    // translucents follow the terrain pixel they lie over: they only draw where the stencil gave that pixel to the LOD,
    // and the composite depth then keeps vanilla water from drawing a second surface there.
    // 1.46.0: measured with the band metric (util/band.glsl, vanilla's cylindrical section distance) like the stencil
    // setup and the composites, so the three agree on where the band starts at every camera height.
    vec3 boundaryOffset = trackLocalPosition - cameraSubPos;//exact per fragment (planar quads), unlike a varying of the squared distance
    bool useChunkBounds = circularLodBoundaryEnabled < 0.5
            || bandMetric(boundaryOffset) < lodBoundaryFadeStart;
    if (useChunkBounds && DEPTH_SCALAR_COMPARE(gl_FragCoord.z,
            texelFetch(depthTex, ivec2(gl_FragCoord.xy), 0).r)) {
        discard;
        return;
    }

    if (modelOverflowsLeaf()) {
        // Leaf card mips use Embeddium's colour (alpha-weighted, no darkening) and vanilla's cutout alpha
        // (< 96 dropped), so sample them with real derivatives: distant canopies keep the vanilla leaf colour
        // and close up like cutout_mipped leaves. uv is continuous across the repeated tiles.
        vec2 du = uvDx, dv = uvDy;
        if (getFace() == 1u) { du = du.yx; dv = dv.yx; }
        vec2 cardScale = vec2(2.0) / (vec2(3.0, 2.0)*atlasCells());
        colour = clearTintMaskFromColour(textureGrad(blockModelAtlas, texPos, du * cardScale, dv * cardScale));
        if (leafAo < 0.0) {
            //Distant leaf cube: solid face, the card's holes filled with the sprite's average leaf colour
            float averageLevel = min(4.0, float(max(textureQueryLevels(blockModelAtlas) - 1, 0)));
            vec4 average = clearTintMaskFromColour(textureLod(blockModelAtlas, texPos, averageLevel));
            vec3 fill = average.a > 0.05 ? average.rgb : vec3(0.42);
            colour.rgb = mix(fill, colour.rgb, clamp(colour.a, 0.0, 1.0));
            colour.a = 1.0;
        }
    } else if (leafCube) {
        // Leaf cube mips: Embeddium colour, vanilla cutout alpha (see MipGen.leafMip), sampled with real
        // derivatives like vanilla cutout_mipped leaves: distant canopies close up instead of aliasing into
        // speckle from full-resolution samples.
        vec2 uvSmol = leafScale * (1.0/(vec2(3.0,2.0)*atlasCells()));
        vec2 dx = uvDx * uvSmol;
        vec2 dy = uvDy * uvSmol;
        if ((leafTransform & 1u) != 0u) { dx = dx.yx; dy = dy.yx; }
        if ((leafTransform & 2u) != 0u) { dx.x = -dx.x; dy.x = -dy.x; }
        if ((leafTransform & 4u) != 0u) { dx.y = -dx.y; dy.y = -dy.y; }
        colour = clearTintMaskFromColour(textureGrad(blockModelAtlas, texPos, dx, dy));
    } else {
        vec2 uvSmol = 1.0/(vec2(3.0,2.0)*atlasCells());
        vec2 dx = uvDx * uvSmol;
        vec2 dy = uvDy * uvSmol;
        if ((leafTransform & 1u) != 0u) { dx = dx.yx; dy = dy.yx; }
        if ((leafTransform & 2u) != 0u) { dx.x = -dx.x; dy.x = -dy.x; }
        if ((leafTransform & 4u) != 0u) { dx.y = -dx.y; dy.y = -dy.y; }
        colour = textureGrad(blockModelAtlas, texPos, dx, dy);
        colour = clearTintMaskFromColour(colour);
        #if defined(TRANSLUCENT) && !defined(PATCHED_SHADER)
        if (useLiveWater()) {
            colour = sampleLiveWater(liveWaterUv, liveWaterDx, liveWaterDy);
        }
        #endif
        if (useCoarseFluidProxy() && colour.a == 0.0f) {
            vec2 faceCentre = getBaseUV() + vec2(0.5f) / (vec2(3.0f, 2.0f)*atlasCells());
            colour = clearTintMaskFromColour(textureLod(blockModelAtlas, faceCentre, 0));
        }
    }

    //Also, small quad is really fking over the mipping level somehow
    #ifndef TRANSLUCENT
    bool leafCard = modelOverflowsLeaf();
    bool mippedLeaf = leafCard || leafCube;
    //Models that never discard (solid blocks) skip the exact-texel alpha fetch entirely
    bool cutoutDiscard = false;
    if (useDiscard()) {
        float cutoutAlpha = (useBalancedLeafCutout() || mippedLeaf) ? colour.a : sampleMip0Alpha(texPos);
        if (useBalancedLeafCutout() && sparseBalancedLeafHole(localUV, leafHash)) cutoutAlpha = 0.0f;
        if (leafCard && leafAo < 0.0) cutoutAlpha = 1.0f;//distant leaf cube: solid
        //Leaves (cards and cubes): vanilla cutout_mipped alpha test (0.5) on the mipped alpha
        float cutoutThreshold = useBalancedLeafCutout() ? 0.42f : (mippedLeaf ? 0.5f : 0.1f);
        cutoutDiscard = cutoutAlpha <= cutoutThreshold;
    }
    colour.a = 1.0f;
    if (cutoutDiscard) {
    //if (useDiscard() && (colour.a <= 0.1f)) {
    #else
    if (sampleMip0Alpha(texPos) == 0.0f) {
    #endif
        //This is stupidly stupidly bad for divergence
        //TODO: FIXME, basicly what this do is sample the exact pixel (no lod) for discarding, this stops mipmapping fucking it over
        #ifndef DEBUG_RENDER
        discard;
        return;
        #endif
    }

    #ifndef PATCHED_SHADER_ALLOW_DERIVATIVES
    if (gl_HelperInvocation) {
        return;
    }
    #endif

    #ifndef PATCHED_SHADER
    #ifdef VOXY_EXT_RUN_FRAGMENT
    vec4 voxyExtAlbedo = colour;
    #endif
    //1.45.1: the tint decision (a tint-mask texture fetch) and the facing shade are computed once, and shared with
    // the extension block below instead of being re-evaluated there
    bool voxyDoTint = lodShouldTint(texPos);
    float voxyFacingShade = overflowFacingShade();
    colour = computeColour(voxyDoTint, colour);
    colour.rgb *= voxyFacingShade;
    #ifdef VOXY_EXT_RUN_FRAGMENT
    VoxyExtFragment extFragment;
    {
        extFragment.colour = colour;
        extFragment.keep = vec3(1.0 - colour.a);
        extFragment.premultiplied = false;
        extFragment.vary = voxyExtVary;
        extFragment.relPos = trackLocalPosition - cameraSubPos;
        extFragment.geoNormal = dot(voxyExtGeo, extFragment.relPos) > 0.0 ? -voxyExtGeo : voxyExtGeo;
        extFragment.albedo = voxyExtAlbedo;
        extFragment.tint = voxyDoTint ? uint2vec4RGBA(interData.z).yzw : vec3(1.0);
        extFragment.bathyTint = applyBathymetryTint(vec4(extFragment.tint, 1.0)).rgb;
        extFragment.light = uint2vec4RGBA(interData.y).rgb * voxyFacingShade;
        uint extLight = voxyExtFlat.y >> 16u;
        extFragment.sky = float(extLight & 15u) / 15.0;
        extFragment.block = float((extLight >> 4u) & 15u) / 15.0;
        extFragment.fragDepth = voxyExt_linearDepth(gl_FragCoord.z);
        extFragment.sceneDepth = -1.0;
        #if defined(VOXY_EXT_OPAQUE_DEPTH) && defined(TRANSLUCENT)
        extFragment.sceneDepth = voxyExt_linearDepth(texelFetch(voxyExtOpaqueDepth, ivec2(gl_FragCoord.xy), 0).r);
        #endif
        extFragment.face = getFace();
        extFragment.material = voxyExtFlat.x;
        extFragment.quadFlags = voxyExtFlat.y & 0xFFFFu;
        extFragment.lodScale = float(1u << getLoDLevel(sectionPackedPos));
        extFragment.lightLevel = vec2((extLight >> 4u) & 15u, extLight & 15u);
        extFragment.faceShade = float(voxyExtFlat.y >> 24u) / 255.0 * voxyFacingShade;
        voxyExt_fragment(extFragment);
        colour = extFragment.colour;
    }
    #endif
    #if defined(VOXY_EXT_RUN_FRAGMENT) && defined(TRANSLUCENT)
    //Fragment extensions switch the translucent blend to premultiplied (MDICSectionRenderer.extensionPremultiplied)
    vec3 voxyExtKeep = extFragment.premultiplied ? extFragment.keep : vec3(1.0 - colour.a);
    if (!extFragment.premultiplied) colour.rgb *= colour.a;
    colour.a = 1.0 - dot(voxyExtKeep, vec3(1.0 / 3.0));
    #endif
    outColour = colour;
    #ifdef VOXY_EXT_WRITE_KEEP
    outKeep = vec4(voxyExtKeep, 1.0);
    #endif
    #if !defined(TRANSLUCENT) && defined(OPAQUE_ALPHA_ONE)
    outColour.a = 1.0f;
    #endif

    #ifdef DEBUG_RENDER
    uint hash = quadDebug*1231421+123141;
    hash ^= hash>>16;
    hash = hash*1231421+123141;
    hash ^= hash>>16;
    hash = hash * 1827364925 + 123325621;
    outColour = vec4(float(hash&15u)/15, float((hash>>4)&15u)/15, float((hash>>8)&15u)/15, 0);
    #endif

    #else
    uint modelId = getModelId();
    BlockModel model = modelData[modelId];
    uint tintingFunction = tintingState();
    bool doTint = tintingFunction==2;//Always tint if function == 2
    if (tintingFunction==1) {//Partial tint
        doTint = (modelIsLeaf(model) && !modelOverflowsLeaf()) || sampleTintMask(texPos);
    }
    vec4 tint = vec4(1);
    if (doTint) {
        tint = uint2vec4RGBA(interData.z).yzwx;
    }
    float backShade = overflowFacingShade();
    #ifdef PATCHED_SEPARATE_AO
    //Leaf card shade is smooth-lighting AO; with separateAo the pack never bakes AO into vanilla leaf colour, so
    // multiplying it here darkened LOD canopies (down to 0.2) well below the nearby trees. Distant cube face shade stays
    if (leafAo > 0.0) backShade = 1.0;
    #endif
    if (doTint) {
        tint.rgb *= backShade;
    } else {
        colour.rgb *= backShade;
    }

    colour = applyBathymetryTint(colour);

    uint face = getFace();
    face ^= uint((face&1u)!=uint(gl_FrontFacing!=((face>>1)!=0u)));
    voxy_emitFragment(VoxyFragmentParameters(colour, tile, texPos, face, modelId, getLightmapUv(interData.y), tint, model.customId));

    #endif
}



//#ifdef GL_KHR_shader_subgroup_quad
/*
uint hash = (uint(tile.x)*(1<<16))^uint(tile.y);
uint horiz = subgroupQuadSwapHorizontal(hash);
bool sameTile = horiz==hash;
uint sv = mix(uint(-1), hash, sameTile);
uint vert = subgroupQuadSwapVertical(sv);
sameTile = sameTile&&vert==hash;
mipBias = sameTile?0:-5.0;
*/
/*
vec2 uvSmol = uv*(1.0/(vec2(3.0,2.0)*atlasCells()));
float lDx = subgroupQuadSwapHorizontal(uvSmol.x)-uvSmol.x;
float lDy = subgroupQuadSwapVertical(uvSmol.y)-uvSmol.y;
float dDx = subgroupQuadSwapDiagonal(lDx);
float dDy = subgroupQuadSwapDiagonal(lDy);
vec2 dx = vec2(lDx, dDx);
vec2 dy = vec2(lDy, dDy);
colour = textureGrad(blockModelAtlas, texPos, dx, dy);
*/
//#else
//colour = texture(blockModelAtlas, texPos);
//#endif

//Undefine the depth stuff
#import <voxy:util/depthutils.glsl>

