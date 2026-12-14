#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable

#ifdef GL_ARB_gpu_shader_int64
#define QUAD_DATA_USE_64_BIT
#endif


#ifdef USE_NV_JANK
#extension GL_NV_gpu_shader5 : enable
#endif

#define QUAD_BUFFER_BINDING 1
#define MODEL_BUFFER_BINDING 3
#define MODEL_COLOUR_BUFFER_BINDING 4
#define POSITION_SCRATCH_BINDING 5
#define LIGHTING_SAMPLER_BINDING 1

#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#import <voxy:lod/quad_format.glsl>
#import <voxy:lod/block_model.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#define BATHYMETRY_DRAW_BINDING 9//BathymetryRampManager.DRAW_SCRATCH_DRAW_BINDING (below the packs' SSBOs at 10+)
#import <voxy:lod/bathymetry.glsl>
#import <voxy:lod/quad_util.glsl>
#define VOXY_EXT_STAGE_VERTEX
#import <voxy:lod/ext/api.glsl>
//@VOXY_EXT_CODE

layout(location = 0) out flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) out vec2 uv;
#endif
layout(location = 3) out vec3 trackLocalPosition;
layout(location = 4) out flat uvec2 sectionPackedPos;
layout(location = 5) out float leafAo;
#ifdef TRANSLUCENT
//Section-local XZ in LOD cells and the section's Bathymetry pool slot; the fragment shader samples
// depth per pixel since greedy-merged water quads span many cells (corners alone read as shallow).
// Only water (translucent pass) uses it, so opaque terrain skips the lookup and the varyings.
// Locations 8 and 9 are left free: Voxy Server Side injects its own varyings there.
// Never write their names in this file: it skips its patch when it finds one, and the program then fails to link on NVIDIA.
layout(location = 6) out vec2 bathymetryCell;
layout(location = 10) out flat uint bathymetryPool;
#endif

#ifdef USE_NV_JANK
#ifdef GL_NV_gpu_shader5
out gl_PerVertex {
    f16vec4 gl_Position;
};
#endif
#endif

#ifdef DEBUG_RENDER
layout(location = 7) out flat uint quadDebug;
#endif
#ifdef VOXY_EXT_RUN_ANY
//LOD shader extensions: x material word, y quad flags | raw light << 16 | face shade << 24 (8 and 9 stay free for Voxy Server Side)
layout(location = 11) out flat uvec2 voxyExtFlat;
layout(location = 12) out vec4 voxyExtVary;
#endif

vec2 taaShift();

//TODO: add a mechanism so that some quads can ignore backface culling
// this would help alot with stuff like crops as they would look kinda weird i think,
// same with flowers etc
void main() {
    taaOffset = taaShift();

    QuadData quad;
    uvec2 pos = positionBuffer[gl_BaseInstance];
    sectionPackedPos = pos;
    setupQuad(quad, quadData[uint(gl_VertexID)>>2], pos, (gl_VertexID&3) == 1);

    uint cornerId = gl_VertexID&3;

    trackLocalPosition = getQuadCornerPoint(quad, cornerId);
    //Distant leaf cubes pass their face shade negated (constant over the quad), which also tells the fragment shader
    leafAo = quad.overflowLeaf == 0u ? 1.0
            : (overflowLeafAsCube(quad) ? -overflowLeafCubeShade(quad) : decodeLeafCornerAo(quad.leafAo, cornerId));

#ifdef TRANSLUCENT
    {
        uint detail = getLoDLevel(pos);
        ivec3 lodPos = getLoDPosition(pos);
        vec3 sectionOrigin = vec3(((lodPos << int(detail)) - baseSectionPos) << 5);
        bathymetryCell = (trackLocalPosition.xz - sectionOrigin.xz) / max(quad.lodScale, 1.0);
        bathymetryPool = bathymetryDrawBase[gl_BaseInstance];
    }
#endif
#ifdef VOXY_EXT_RUN_ANY
    voxyExtFlat = uvec2(quad.extMaterial, quad.extQuadFlags | (quad.rawLight << 16u) | (quad.extFaceShade << 24u));
    voxyExtVary = vec4(0.0);
#endif
#ifdef VOXY_EXT_RUN_VERTEX
    {
        VoxyExtVertex extVertex;
        extVertex.relPos = trackLocalPosition - cameraSubPos;
        extVertex.offset = vec3(0.0);
        extVertex.vary = vec4(0.0);
        extVertex.face = quad.overflowFace;
        extVertex.material = quad.extMaterial;
        extVertex.quadFlags = quad.extQuadFlags;
        extVertex.light = quad.rawLight;
        extVertex.lodLevel = quad.lodLevel;
        extVertex.lodScale = quad.lodScale;
        extVertex.voxelFracY = clamp((trackLocalPosition.y - quad.voxelOrigin.y) / quad.lodScale, 0.0, 1.0);
        extVertex.blocksPerPixel = blocksPerPixel;
        voxyExt_vertex(extVertex);
        float extLength = length(extVertex.offset);
        voxyExtOffset = extLength > 0.25 ? extVertex.offset * (0.25 / extLength) : extVertex.offset;
        voxyExtVary = extVertex.vary;
        trackLocalPosition += voxyExtOffset;
    }
#endif
    gl_Position =
    #ifdef USE_NV_JANK
    #ifdef GL_NV_gpu_shader5
    f16vec4
    #endif
    #endif
    (getQuadCornerPos(quad, cornerId));
    if (voxyDebug.x == 1.0 && quad.overflowLeaf != 0u) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);//perf debug: leaf cards clipped away
    }


    #ifndef USE_NV_BARRY
    uv = getCornerUV(quad, cornerId);
    #endif

    //Note: other data is automatically discarded as it is undefiend and has not been generated
    interData = quad.attributeData;


    #ifdef DEBUG_RENDER
    //quadDebug = uint(extractDetail(pos));
    quadDebug = uint(gl_VertexID)>>2;
    #endif
}

#ifndef TAA_PATCH
vec2 taaShift() {return vec2(0.0);}
#endif
