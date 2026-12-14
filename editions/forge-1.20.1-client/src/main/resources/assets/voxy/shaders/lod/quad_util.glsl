#import <voxy:lod/pos_util.glsl>
#import <voxy:lod/lighting.glsl>
//Common utility functions for decoding and operating on quads

vec3 swizzelDataAxis(uint axis, vec3 data) {
    return mix(mix(data.zxy,data.xzy,bvec3(axis==0)),data,bvec3(axis==1));
}

// Rainbow's Foliage card rotations live in the scene uniform block (leafRotations), see LeafRotations.java

// Leaf card width in voxels beyond LOD 0. Vanilla's 2-block card (2x the block) only applies at LOD 0;
// at 2x on coarse voxels every far canopy pixel ran ~12 alpha-tested layers. 1.25x keeps neighbouring
// rotated cards overlapping (no see-through) at ~2.5x less overdraw; mipped alpha closes the rest.
#define LEAF_LOD_CARD_WIDTH 1.25

#ifndef UP_FACE_TINT
#define UP_FACE_TINT 1.0
#define DOWN_FACE_TINT 0.5
#define Z_AXIS_FACE_TINT 0.8
#define X_AXIS_FACE_TINT 0.6
#endif

#ifdef GL_ARB_gpu_shader_int64
uint64_t mixStafford13(uint64_t seed) {
    seed = (seed ^ (seed >> 30)) * 0xBF58476D1CE4E5B9ul;
    seed = (seed ^ (seed >> 27)) * 0x94D049BB133111EBul;
    return seed ^ (seed >> 31);
}

uint64_t rotl64(uint64_t x, uint n) {
    return (x << n) | (x >> (64u - n));
}

// Block.getSeed + XoroshiroRandomSource first nextLong, then abs((int)x) % 32.
uint vanillaLeafRotIndex(ivec3 pos) {
    int64_t i = int64_t(pos.x * 3129871) ^ (int64_t(pos.z) * int64_t(116129781)) ^ int64_t(pos.y);
    i = i * i * int64_t(42317861) + i * int64_t(11);
    uint64_t seed = uint64_t(i >> 16);
    uint64_t lo = mixStafford13(seed ^ 0x6A09E667F3BCC909ul);
    uint64_t hi = mixStafford13((seed ^ 0x6A09E667F3BCC909ul) + 0x9E3779B97F4A7C15ul);
    uint64_t result = rotl64(lo + hi, 17u) + lo;
    uint bits = uint(result);
    uint mag = (bits & 0x80000000u) != 0u ? (0u - bits) : bits;
    return mag % 32u;
}
#else
uint vanillaLeafRotIndex(ivec3 pos) {
    uint h = uint(pos.x) * 0x8da6b343u;
    h ^= uint(pos.y) * 0xd8163841u;
    h ^= uint(pos.z) * 0xcb1ab31fu;
    h ^= h >> 16u;
    h *= 0x7feb352du;
    h ^= h >> 15u;
    return h & 31u;
}
#endif

vec4 getFaceSize(uint faceData) {
    float EPSILON = 0.00005f;

    vec4 faceOffsetsSizes = extractFaceSizes(faceData);

    //Expand the quads by a very small amount (because of the subtraction after this also becomes an implicit add)
    faceOffsetsSizes.xz -= vec2(EPSILON);

    //Make the end relative to the start
    faceOffsetsSizes.yw -= faceOffsetsSizes.xz;

    return faceOffsetsSizes;
}


vec2 taaOffset = vec2(0);//TODO: compute this

struct QuadData {
    uvec4 attributeData;

    float lodScale;
    uint axis;
    //Used for computing the 4 corners of the quad
    vec3 basePoint;
    vec2 quadSizeAddin;
    vec2 uvCorner;
    vec2 uvSizeAddin;
    vec4 fluidCornerHeights;
    float fluidBaseY;
    uint fluidShape;
    uint overflowLeaf;
    uint overflowFace;
    uint overflowRot;
    uint leafAo;//8 bits, 2 per card corner (corner = a*2+b), see RenderDataFactory.leafCardAo
    float leafHalf;//Half the card width in blocks
    vec3 voxelOrigin;
    uint lodShape;//0, or LodGroundShapes payload | 0x100 (shaped) | 0x200 (rail)
    //LOD shader extensions (every corner, unlike attributeData which only the provoking corner fills)
    uint extMaterial;
    uint extQuadFlags;//VOXY_EXT_QUAD_* (lod/ext/api.glsl)
    uint rawLight;//bits 0-3 sky, 4-7 block
    uint extFaceShade;//directional face shade alone, 0..255 (VoxyExtFragment.faceShade)
    uint lodLevel;
};

uint makeQuadFlags(uint faceData, uint modelId, ivec2 quadSize, const in BlockModel model, uint face) {
    //bit: 0-use cuttout, 1-dont use mipmaps, 2|3-tint state, 4|6-face, 8|11-width, 12|15-height, 16|31-model id
    uint flags = 0;

    flags |= modelId<<16;//Model id
    flags |= (uint(quadSize.x-1)<<8)|(uint(quadSize.y-1)<<12);//quad size

    {//Cuttout
        flags |= faceHasAlphaCuttout(faceData);
        flags |= uint(any(greaterThan(quadSize, ivec2(1)))) & faceHasAlphaCuttoutOverride(faceData);
    }

    flags |= modelUsesBalancedLeafCutout(model) ? 2u : 0u;

    //TODO: remove, there is no non mip code path anymore
    //flags |= uint(!modelHasMipmaps(model))<<1;//Not mipmaps

    flags |= faceTintState(faceData)<<2;
    flags |= face<<4;//Face

    return flags;
}

uint makeBalancedLeafSeed(const in Quad quad, ivec3 lodPos, uint lodLevel, uint face) {
    uvec3 worldPos = (uvec3(lodPos) << lodLevel) * 32u
            + (uvec3(extractPos(quad)) << lodLevel);
    uint hash = worldPos.x * 0x8da6b343u;
    hash ^= worldPos.y * 0xd8163841u;
    hash ^= worldPos.z * 0xcb1ab31fu;
    hash ^= face * 0x165667b1u;
    hash ^= lodLevel * 0x9e3779b9u;
    hash ^= hash >> 16u;
    hash *= 0x7feb352du;
    hash ^= hash >> 15u;
    return hash & 0xFFFFu;
}

uint packVec4(vec4 vec) {
    uvec4 vec_=uvec4(vec*255)<<uvec4(24,16,8,0);
    return vec_.x|vec_.y|vec_.z|vec_.w;
}

vec4 uint2vec4RGBA(uint colour) {
    return vec4((uvec4(colour)>>uvec4(24,16,8,0))&uvec4(0xFFu))/255.0;
}

uint shadeTintRgb(uint tintColour, float shade) {
    vec4 abgr = uint2vec4RGBA(tintColour);
    abgr.yzw *= shade;
    return packVec4(abgr);
}


#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face);
#endif

uvec3 makeRemainingAttributes(const in BlockModel model, const in Quad quad, uint lodLevel, uint face, uint overflowRot) {
    uvec3 attributes = uvec3(0);

    uint lighting = extractLightId(quad);

    //Apply model colour tinting
    uint tintColour = model.colourTint;

    if (modelHasBiomeLUT(model)) {
        tintColour = quadUsesBlendPalette(quad) == 0u
                ? colourData[tintColour + extractBiomeId(quad)]
                : modelUsesFluidDatum(model)
                ? colourData[7680u + extractBiomeId(quad)]//1.44.3: blended water, BiomeBlendPalette.WATER_BASE
                : colourData[0u + extractBlendIdx(quad)];//Blend palette occupies entries 0..7679
    }

    #ifdef PATCHED_SHADER
    attributes.x = lighting;
    attributes.y = tintColour;
    #else
    bool isTranslucent = modelIsTranslucent(model);

    //afak, these are the same variable in vanilla, (i.e. shaded == ao)
    bool isShaded = modelIsShaded(model);
    bool hasAO = isShaded;

    vec4 tinting = getLighting(lighting);

    uint conditionalTinting = 0;
    if (tintColour != uint(-1)) {
        conditionalTinting = tintColour;
    }

    uint addin = 0;
    if (!isTranslucent) {
        tinting.w = 0.0;
        //Encode the face, the lod level and
        uint encodedData = 0;
        encodedData |= face;
        encodedData |= (lodLevel<<3);
        encodedData |= uint(hasAO)<<6;
        //Leaves still occlude in SSAO (bit 6) but do not receive it: vanilla canopies have no screen-space AO, and
        // the darkening on bumpy LOD canopies made them visibly darker than the vanilla trees at the LOD border
        encodedData |= uint(modelIsLeaf(model))<<7;
        addin = encodedData;
    }

    float faceShade = modelOverflowsLeaf(model) ? 1.0 : computeDirectionalFaceTint(isShaded, face);
    tinting.rgb *= faceShade;

    //Diagnostics (/voxy debug view, voxyDebug.y): 1 colour by LOD level, 2 stored light (red = block, green = sky,
    // blue = no light at all), 4 full bright (geometry present but unlit becomes visible). 3 (guard) is in ssao.comp.
    if (voxyDebug.y > 0.5) {
        uint diagView = uint(voxyDebug.y + 0.5);
        if (diagView == 1u) {
            const vec3 DIAG_LOD_COLOURS[6] = vec3[6](vec3(1.0), vec3(0.25, 1.0, 0.25), vec3(1.0, 1.0, 0.2),
                    vec3(1.0, 0.55, 0.1), vec3(1.0, 0.15, 0.15), vec3(1.0, 0.25, 1.0));
            tinting.rgb = DIAG_LOD_COLOURS[min(lodLevel, 5u)];
        } else if (diagView == 2u) {
            float diagBlock = float((lighting >> 4u) & 0xFu) / 15.0;
            float diagSky = float(lighting & 0xFu) / 15.0;
            tinting.rgb = vec3(0.12 + 0.88 * diagBlock, 0.12 + 0.88 * diagSky, (lighting & 0xFFu) == 0u ? 1.0 : 0.12);
        } else if (diagView == 4u) {
            tinting.rgb = vec3(faceShade);
        }
    }

    attributes.x = packVec4(tinting);
    attributes.y = conditionalTinting;
    attributes.z = addin|(face<<8);
    #endif

    attributes.z |= modelUsesFluidDatum(model) ? (1u << 11u) : 0u;
    attributes.z |= modelIsLeaf(model) ? (1u << 12u) : 0u;
    attributes.z |= (modelUsesFluidDatum(model) || modelIsLava(model))
            ? (1u << 13u) : 0u;

    return attributes;
}

bool modelIsVanillaFluid(BlockModel model) {
    return modelUsesFluidDatum(model) || modelIsLava(model);
}

float coarseFluidTopIndentation(BlockModel model, float lodScale) {
    return (1.0 - modelFluidHeight(model)) / lodScale;
}

float resolveFluidTopIndentation(BlockModel model, uint face, float bakedIndentation, float localY, float lodScale, ivec3 lodPos, uint lodLevel) {
    if (face != 1u || !modelIsVanillaFluid(model)) return bakedIndentation;

    if (lodLevel > 0u && modelUsesFluidDatum(model)) {
        float coarseBottom = localY * lodScale + float((lodPos.y << lodLevel) << 5);
        float datumPosition = (fluidDatumY - coarseBottom) / lodScale;
        if (datumPosition > 0.0 && datumPosition <= 1.0) {
            return clamp(1.0 - datumPosition, 0.0, 62.0 / 64.0);
        }
    }

    return coarseFluidTopIndentation(model, lodScale);
}

vec4 resolveFluidSideSize(BlockModel model, const in Quad rawQuad, uint face, vec4 faceSize, float lodScale, uint lodLevel, bool fluidShape) {
    if (!modelIsVanillaFluid(model)) return faceSize;
    if (fluidShape) return vec4(0.0, 1.0, 0.0, 1.0);
    const float fluidEpsilon = 0.00005f;
    float top = 1.0 - coarseFluidTopIndentation(model, lodScale);
    if (face == 1u) {
        faceSize = vec4(-fluidEpsilon, 1.0 + fluidEpsilon, -fluidEpsilon, 1.0 + fluidEpsilon);
    } else if (face == 2u || face == 3u) {
        float lowerHeight = float(extractFluidLowerHeight(rawQuad)) / 9.0;
        float bottom = lowerHeight > 0.0 ? 1.0 - ((1.0 - lowerHeight) / lodScale) : 0.0;
        faceSize = vec4(-fluidEpsilon, 1.0 + fluidEpsilon, bottom, max(top - bottom, fluidEpsilon));
    } else if (face == 4u || face == 5u) {
        float lowerHeight = float(extractFluidLowerHeight(rawQuad)) / 9.0;
        float bottom = lowerHeight > 0.0 ? 1.0 - ((1.0 - lowerHeight) / lodScale) : 0.0;
        faceSize = vec4(bottom, max(top - bottom, fluidEpsilon), -fluidEpsilon, 1.0 + fluidEpsilon);
    }
    return faceSize;
}

float decodeFluidCornerHeight(uint code) {
    if (code == 0u) return 0.0;
    if (code == 6u) return 8.0 / 9.0;
    if (code == 7u) return 1.0;
    return float(code + 1u) / 9.0;
}

vec4 decodeFluidCorners(const in Quad rawQuad, float lodScale) {
    uint payload = extractFluidShapePayload(rawQuad);
    vec4 heights = vec4(
            decodeFluidCornerHeight(payload & 7u),
            decodeFluidCornerHeight((payload >> 3u) & 7u),
            decodeFluidCornerHeight((payload >> 6u) & 7u),
            decodeFluidCornerHeight((payload >> 9u) & 7u));
    for (int i = 0; i < 4; i++) {
        if (heights[i] > 0.0) {
            heights[i] = 1.0 - ((1.0 - heights[i]) / lodScale);
        }
    }
    return heights;
}

//Distant leaf cubes (voxyDebug.w: squared switch distance, 0 = off): past it each leaf card becomes the cube face on its
// own axis that faces the camera, so a leaf voxel's three cards draw as its three visible cube faces. Decided once per
// quad in setupQuad (overflowLeaf = 2) instead of on every corner
bool leafVoxelIsCube(vec3 voxelOrigin, float lodScale) {
    if (voxyDebug.w <= 0.0) return false;
    vec3 toVoxel = voxelOrigin + vec3(0.5 * lodScale) - cameraSubPos;
    return dot(toVoxel, toVoxel) >= voxyDebug.w;
}

void setupQuad(out QuadData quad, const in Quad rawQuad, uvec2 sPos, bool generateAttributes) {
    uint lodLevel = getLoDLevel(sPos);
    float lodScale = 1<<lodLevel;
    ivec3 lodPos = getLoDPosition(sPos);
    ivec3 baseSection = (lodPos<<lodLevel) - baseSectionPos;

    uint face = extractFace(rawQuad);
    uint modelId = extractStateId(rawQuad);
    BlockModel model = modelData[modelId];
    uint faceData = model.faceData[face];
    bool fluidShape = modelIsVanillaFluid(model) && face != 0u && quadHasFluidShape(rawQuad);
    ivec2 quadSize = fluidShape ? ivec2(1) : extractSize(rawQuad);
    uint overflowRot = 0u;
    bool overflowLeaf = !fluidShape && modelOverflowsLeaf(model);
    bool leafCube = false;
    uint leafAo = 0xFFu;
    float leafHalf = 1.0;
    if (overflowLeaf) {
        leafCube = leafVoxelIsCube((extractPos(rawQuad) * lodScale) + vec3(baseSection << 5), lodScale);
        if (!leafCube) {//Cube faces are axis aligned: no card rotation to hash
            ivec3 worldBlock = (lodPos << int(lodLevel)) * 32 + (ivec3(extractPos(rawQuad)) << int(lodLevel));
            overflowRot = vanillaLeafRotIndex(worldBlock);
        }
        // Leaf cards are never merged, so the size bits carry corner AO instead
        leafAo = uint(quadSize.x - 1) | (uint(quadSize.y - 1) << 4u);
        // A coarse voxel stands for 2^lod blocks of leaves: size the card to the voxel and repeat the
        // 2-block bushy texture across it, keeping vanilla's 16 texels per block
        leafHalf = lodLevel == 0u ? 1.0 : 0.5 * LEAF_LOD_CARD_WIDTH * lodScale;
        quadSize = ivec2(min(int(ceil(leafHalf)), 16));
    }
    uint lodShape = 0u;
    if (!fluidShape && !overflowLeaf && modelHasLodShape(model)) {
        // Shaped quads are never merged either, so the size bits carry the shape (LodGroundShapes)
        lodShape = (uint(quadSize.x - 1) | (uint(quadSize.y - 1) << 4u)) | 0x100u | (modelIsRail(model) ? 0x200u : 0u);
        quadSize = ivec2(1);
    }
    // LOD shader extension foliage (LodShaderExtensions.MATERIAL_UNMERGED): one voxel per quad at LOD 0, the size bits
    // carry the column anchor (RenderDataFactory.foliageAnchor)
    uint extAnchor = 0u;
    bool extUnmerged = false;
    if (!fluidShape && !overflowLeaf && lodShape == 0u && lodLevel == 0u && (modelExtMaterial(model) & 0x400u) != 0u) {
        extAnchor = uint(quadSize.x - 1) & 3u;
        quadSize = ivec2(1);
        extUnmerged = true;
    }

    if (generateAttributes) {
        quad.attributeData.x = makeQuadFlags(faceData, modelId, quadSize, model, face);
        quad.attributeData.yzw = makeRemainingAttributes(model, rawQuad, lodLevel, face, overflowRot);
        quad.attributeData.w |= ((model.flagsA >> 13u) & 1u) << 14u;
        quad.attributeData.w |= ((model.flagsA >> 14u) & 1u) << 15u;
        if (modelUsesBalancedLeafCutout(model)) {
            quad.attributeData.w |= makeBalancedLeafSeed(rawQuad, lodPos, lodLevel, face) << 16u;
        }
    }

    vec4 faceSize = resolveFluidSideSize(model, rawQuad, face, getFaceSize(faceData), lodScale, lodLevel, fluidShape);
    #ifdef USE_SINGLE_TRI
    if (!fluidShape) faceSize *= 2;
    #endif
    vec3 quadStart = extractPos(rawQuad);
    quad.fluidShape = fluidShape ? 1u : 0u;
    quad.fluidCornerHeights = fluidShape ? decodeFluidCorners(rawQuad, lodScale) : vec4(0.0);
    quad.fluidBaseY = quadStart.y * lodScale + float(baseSection.y << 5);
    float depthOffset = resolveFluidTopIndentation(
            model, face, extractFaceIndentation(faceData), quadStart.y, lodScale, lodPos, lodLevel);
    if (fluidShape && face == 1u && lodLevel > 0u && modelUsesFluidDatum(model)) {
        quad.fluidCornerHeights = vec4(1.0 - depthOffset);
    }
    if (fluidShape) depthOffset = 0.0;
    float depth = mix(depthOffset, 1.0 - depthOffset, float(face&1u));
    vec4 worldFace = faceSize;
    quad.overflowLeaf = 0u;
    quad.overflowFace = face;
    quad.overflowRot = 0u;
    quad.leafAo = leafAo;
    quad.leafHalf = leafHalf;
    quad.voxelOrigin = (extractPos(rawQuad) * lodScale) + vec3(baseSection << 5);
    quad.lodShape = lodShape;
    quad.extMaterial = modelExtMaterial(model);
    quad.rawLight = extractLightId(rawQuad);
    #ifndef PATCHED_SHADER
    //The factor makeRemainingAttributes multiplies into the lightmap colour, for extensions that relight the quad
    float extFaceShade = modelOverflowsLeaf(model) ? 1.0 : computeDirectionalFaceTint(modelIsShaded(model), face);
    quad.extFaceShade = uint(round(clamp(extFaceShade, 0.0, 1.0) * 255.0));
    #else
    quad.extFaceShade = 255u;
    #endif
    quad.lodLevel = lodLevel;
    {
        bool unmergedQuad = fluidShape || overflowLeaf || lodShape != 0u || extUnmerged || all(equal(quadSize, ivec2(1)));
        quad.extQuadFlags = (modelUsesFluidDatum(model) ? 1u : 0u)
                | (modelIsLeaf(model) ? 2u : 0u)
                | ((overflowLeaf && !leafCube) ? 4u : 0u)
                | (fluidShape ? 8u : 0u)
                | (unmergedQuad ? 16u : 0u)
                | (extAnchor << 8u);
    }
    if (overflowLeaf) {
        // Geometry is three 2x2 midplanes, rotated in getQuadCornerPoint.
        // Keep unit UVs (faceSize) so the baked face-on sprite maps 1:1.
        quad.overflowLeaf = leafCube ? 2u : 1u;
        quad.overflowRot = overflowRot;
        // Per-face computeBounds on sparse 16px quadrants (birch) or empty EAST collapse into a
        // sliver line, so use the full unit face; UVs then run 0..2^lod (one tile per repeat).
        faceSize = vec4(0.0, 1.0, 0.0, 1.0);
        worldFace = faceSize;
    }
    quadStart += swizzelDataAxis(face>>1, vec3(worldFace.xz, depth));

    quad.lodScale = lodScale;
    quad.axis = face>>1;
    quad.basePoint = (quadStart*lodScale)+vec3(baseSection<<5);
    #ifdef USE_SINGLE_TRI
    quad.quadSizeAddin = fluidShape ? vec2(1.0) : (worldFace.yw + (quadSize - 1)*2);
    quad.uvSizeAddin = fluidShape ? vec2(1.0) : (faceSize.yw + (quadSize - 1)*2);
    #else
    quad.quadSizeAddin = fluidShape ? vec2(1.0) : worldFace.yw + quadSize - 1;
    quad.uvSizeAddin = fluidShape ? vec2(1.0) : faceSize.yw + quadSize - 1;
    #endif
    quad.uvCorner = faceSize.xz;
    if (quad.overflowLeaf != 0u) {
        quad.uvSizeAddin = vec2(quad.leafHalf);
    }
}

bool overflowLeafAsCube(in QuadData quad) {
    return quad.overflowLeaf == 2u;
}

float overflowLeafCubeShade(in QuadData quad) {
    if (quad.overflowFace == 1u) {
        return cameraSubPos.y >= quad.voxelOrigin.y + 0.5 * quad.lodScale ? UP_FACE_TINT : DOWN_FACE_TINT;
    }
    return quad.overflowFace == 3u ? Z_AXIS_FACE_TINT : X_AXIS_FACE_TINT;
}

// Height of a rail's top surface above its voxel floor before the slope (vanilla flat rails are 1/16 thick)
#define RAIL_LOD_SURFACE (1.0/16.0)

// LodGroundShapes payload: a ramp from the low-coordinate to the high-coordinate side of the voxel along X or Z.
// Rail top/bottom faces are placed at that height, everything else is moved by it (Twigs items on slabs)
vec3 applyLodShape(in QuadData quad, vec3 point) {
    const float heights[4] = float[4](0.0, -0.5, 0.5, 1.0);
    uint payload = quad.lodShape;
    bool alongZ = (payload & 16u) != 0u;
    // Not clamped: the single-triangle path draws past the voxel and needs the same plane
    float u = (alongZ ? point.z - quad.voxelOrigin.z : point.x - quad.voxelOrigin.x) / quad.lodScale;
    float h = mix(heights[payload & 3u], heights[(payload >> 2u) & 3u], u);
    if ((payload & 0x200u) != 0u && quad.axis == 0u) {
        point.y = quad.voxelOrigin.y + (RAIL_LOD_SURFACE + h) * quad.lodScale;
    } else {
        point.y += h * quad.lodScale;
    }
    return point;
}

// Seam padding, in screen pixels. Neighbouring quads meet along edges whose vertices differ (greedy-merged quads end
// mid-edge of their neighbours), so far away a pixel centre can fall between them and the sky shows through as dotted
// lines along terrain edges. The fixed EPSILON in getFaceSize is far below a pixel at LOD distances, so every quad also
// grows outwards in its plane by this much of a pixel. Sized from the real projection (blocksPerPixel): 1.41.12 used a
// fixed share of the distance, which a zoom mod's narrow FOV turned into several pixels of faces spilling over their
// neighbours (overlapping textures, dark/light edge marks, distant trunks a block too wide)
#define LOD_SEAM_PAD_PIXELS 0.2

// Corner position on the quad (0..1 per axis) after seam padding; positions and UVs both use it so the texture
// mapping on the plane is unchanged
vec2 paddedCornerMask(in QuadData quad, uint cornerId) {
    vec2 mask = vec2((cornerId>>1)&1u, cornerId&1u);
    #ifndef USE_SINGLE_TRI
    vec2 extent = quad.quadSizeAddin * quad.lodScale;
    vec3 corner = quad.basePoint + swizzelDataAxis(quad.axis, vec3(extent * mask, 0.0));
    vec2 pad = vec2(length(corner - cameraSubPos) * blocksPerPixel * LOD_SEAM_PAD_PIXELS) / max(extent, vec2(1.0e-3));
    mask = mask * (1.0 + 2.0 * pad) - pad;
    #endif
    return mask;
}

vec3 getQuadCornerPoint(in QuadData quad, uint cornerId) {
    if (quad.overflowLeaf != 0u) {
        // Midplane card through the voxel centre, rotated like Rainbow's blockstate variant
        vec2 ab = vec2(float((cornerId >> 1u) & 1u), float(cornerId & 1u)) * 2.0 - 1.0;
        if (overflowLeafAsCube(quad)) {
            vec3 centre = quad.voxelOrigin + vec3(0.5 * quad.lodScale);
            vec3 side = mix(vec3(1.0), sign(cameraSubPos - centre), notEqual(cameraSubPos, centre));
            vec3 cubeOffset;
            if (quad.overflowFace == 1u) {
                cubeOffset = vec3(ab.x, side.y, ab.y);
            } else if (quad.overflowFace == 3u) {
                cubeOffset = vec3(ab.x, ab.y, side.z);
            } else {
                cubeOffset = vec3(side.x, ab.x, ab.y);
            }
            return centre + cubeOffset * (0.5 * quad.lodScale);
        }
        vec3 offset;
        if (quad.overflowFace == 1u) {
            offset = vec3(ab.x, 0.0, ab.y);
        } else if (quad.overflowFace == 3u) {
            offset = vec3(ab.x, ab.y, 0.0);
        } else {
            offset = vec3(0.0, ab.x, ab.y);
        }
        return quad.voxelOrigin + vec3(0.5 * quad.lodScale) + leafRotations[quad.overflowRot] * (offset * quad.leafHalf);
    }
    vec2 cornerMask = paddedCornerMask(quad, cornerId)*quad.lodScale;
    vec3 point = quad.basePoint + swizzelDataAxis(quad.axis,vec3(quad.quadSizeAddin*cornerMask,0));
    if (quad.fluidShape != 0u) {
        point.y = quad.fluidBaseY + quad.fluidCornerHeights[cornerId] * quad.lodScale;
    }
    if (quad.lodShape != 0u) {
        point = applyLodShape(quad, point);
    }
    return point;
}

vec3 applyWorldCurvature(vec3 point) {
    float radius = worldCurveData.x;
    if (radius <= 0.0) return point;//Off (the default): no distance to compute
    vec2 delta = point.xz - cameraSubPos.xz;
    float distanceFromCamera = length(delta);
    float curvedDistance = distanceFromCamera - worldCurveData.y;
    if (curvedDistance <= 0.0) return point;
    float localRadius = max(radius + point.y, 1.0);
    float angle = curvedDistance / localRadius;
    point.y += (cos(angle) - 1.0) * localRadius;
    point.xz = cameraSubPos.xz + delta * ((worldCurveData.y + sin(angle) * localRadius) / distanceFromCamera);
    return point;
}

//LOD shader extensions: offset of the current corner (blocks), set by quads3.vert before projecting
vec3 voxyExtOffset = vec3(0.0);

vec4 getQuadCornerPos(in QuadData quad, uint cornerId) {
    vec4 pos = MVP * vec4(applyWorldCurvature(getQuadCornerPoint(quad, cornerId) + voxyExtOffset), 1.0f);
    pos.xy += taaOffset*pos.w;
    return pos;
}

#ifndef USE_NV_BARRY
vec2 getCornerUV(const in QuadData quad, uint cornerId) {
    //Leaf cards place their own corners (unpadded)
    vec2 corner = quad.overflowLeaf != 0u ? vec2((cornerId>>1)&1u, cornerId&1u) : paddedCornerMask(quad, cornerId);
    // Twigs floor items: the top face turns like the blockstate's random y rotations (full-face bounds)
    uint rotation = (quad.lodShape >> 5u) & 3u;
    if (rotation == 1u) corner = vec2(corner.y, 1.0 - corner.x);
    else if (rotation == 2u) corner = 1.0 - corner;
    else if (rotation == 3u) corner = vec2(1.0 - corner.y, corner.x);
    return quad.uvCorner + quad.uvSizeAddin*corner;
}
#endif

#ifndef PATCHED_SHADER
float computeDirectionalFaceTint(bool isShaded, uint face) {
    //Apply face tint
    if (isShaded) {
        //just index on a const array with the face as an index, will be much faster
        // or use a vector and select/sum
        // but per face might be easier?


        if ((face>>1) == 1) {//NORTH, SOUTH
            return Z_AXIS_FACE_TINT;
        } else if ((face>>1) == 2) {//EAST, WEST
            return X_AXIS_FACE_TINT;
        } else if (face == 1) {//UP
            return UP_FACE_TINT;
        }
        //DOWN
        return DOWN_FACE_TINT;
    } else {
        return NO_SHADE_FACE_TINT;
    }
}
#endif

//Vanilla-style smooth-lighting AO for a leaf card corner (0.2 fully enclosed .. 1.0 open)
float decodeLeafCornerAo(uint leafAo, uint cornerId) {
    uint corner = (((cornerId >> 1u) & 1u) << 1u) | (cornerId & 1u);
    return 0.2 + float((leafAo >> (corner * 2u)) & 3u) * (0.8 / 3.0);
}
