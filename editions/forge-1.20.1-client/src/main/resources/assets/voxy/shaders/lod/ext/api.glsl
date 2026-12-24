// NeoVoxy LOD shader extension contract, API 7 (me.cortex.voxy.client.api.ext.LodShaderExtensions).
//
// GL state contract (NeoVoxy 1.45.1, all API versions):
//   - NeoVoxy's during LOD draws: uniform buffer binding 0, shader storage bindings 0-15, texture units 0-7. Bind your
//     buffers elsewhere (AtmospheraLib uses the highest uniform binding) and your textures on units 8-15.
//   - beforeLodDraw runs with NeoVoxy's program, vertex array, framebuffer and buffers bound; NeoVoxy binds its
//     program, vertex array and buffers again right after, so whatever beforeLodDraw binds there does not reach the draw.
//   - The opaque pass can run twice in a frame (the opaque and the temporal draw), each with its own beforeLodDraw /
//     afterLodDraw pair. afterLodDraw runs after NeoVoxy restored its stencil write mask; it is skipped for an
//     extension whose beforeLodDraw threw.
//   - After its LOD frame NeoVoxy unbinds units 0-15 (every target and the sampler), so bind before every draw.
//   - Every call into an extension is guarded: a throw is logged once per method; after three the extension is
//     disabled for the session. Code that fails to compile alone disables only that extension.
//   - Threads (1.45.3): glslCommon/glslVertex/glslFragment/glslFog, requires and targetApi are read on the render
//     thread only (they may touch GL state); the mesh and model bake threads use the render thread's last answers.
//   - Band metric (1.46.0): the transition band (boundaryFadeStart/End, AtmospheraLib's atmos_Lod.xy) is measured with
//     voxyExt_bandMetric(cameraRelative) = max(length(xz), abs(y)), vanilla's cylindrical section distance, no longer the
//     3D length. The 3D length is never smaller, so fades written against it still finish before the band starts.
//   - Composite (1.46.0): the LOD colour stays premultiplied through the composite. Translucent output may add light
//     beyond its coverage (rgb > alpha, e.g. a reflection over nothing); it is no longer clamped by an un-premultiply.
//
// API 7 (NeoVoxy 1.49.0): nothing changes in these shaders either. Java side: requestSectionReport (columns and emitters
// of every loaded section again, without a remesh), onWorldClosed, and glslFogSplit for the composite fog hook: statements
// inside
//   void voxyExt_fogSplit(vec3 position, float dist, inout vec3 transmittance, inout vec3 scattered, inout float builtIn)
// (transmittance 1 and scattered 0 on entry), used instead of glslFog when targetApi() is 7 or more.
// The functions that hold the fog code are numbered (voxyExt_fog0, ...): do not call them by name.
//
// API 6 (NeoVoxy 1.47.2): nothing changes in these shaders either. Java side: requestSectionRemesh.
//
// API 5 (NeoVoxy 1.45.0): nothing changes in these shaders either. Java side: animationRefreshHz (how often an
// animating extension needs a new still-camera LOD image), afterLodDraw / beforeComposite / afterComposite, the
// REQUIRE_SHADES_WATER flag, lodFarDistance(), and units 8-15 (was 8-13). The entries array of sectionEmitters and the
// top/water arrays of sectionColumns are valid only during the call.
//
// API 4 (NeoVoxy 1.44.1): nothing changes in these terrain shaders. On the Java side it adds
// LodShaderExtension.sectionColumns (shadow-casting and water top per column of each built LOD section) and a fog
// hook that runs in the LOD composite, not here: LodShaderExtension.glslFog, statements inside
//   void voxyExt_fog(inout vec3 colour, vec3 position, float dist, inout float builtIn)
// with parameters in voxyExt_fogData[8] (LodShaderExtension.fogData), uploaded whenever the composite was compiled
// with fog code. API 4 documented texture units 8-13 for the extensions; API 5 extends that to 8-15
// (LodShaderExtensions.EXTENSION_UNIT_FIRST/_LAST).
// Imported by lod/gl46/quads3.vert and quads.frag after bindings.glsl. Hooks only run without shader packs.
//
// Defines set by NeoVoxy (only while an extension is active):
//   VOXY_EXT_API <n>, VOXY_EXT_NATIVE 1    always; n is LodShaderExtensions.API_VERSION. API 1 builds lack
//                                          everything marked "API 2" below; API 3-7 add no terrain GLSL
//   VOXY_EXT_VERTEX / VOXY_EXT_FRAGMENT    both always: both hooks run in both passes (NeoVoxy 1.43.4+; before, only
//                                          when some extension had statements for that stage). Extensions whose
//                                          vertex and fragment statements are all blank are not compiled in at all.
//                                          Each hook ends with a NeoVoxy statement that reads one member of every
//                                          uniform block in the common code (an identity at run time): an AMD driver
//                                          crashed when such a block was unread in one LOD stage
//                                          (LodShaderExtensions.glsl). Names starting voxyExt_/VOXY_EXT_ are NeoVoxy's.
//   VOXY_EXT_TRANSLUCENT                   translucent pass (water, glass, ice)
//   VOXY_EXT_OPAQUE_DEPTH                  translucent pass: f.sceneDepth is the opaque LOD terrain behind
//   VOXY_EXT_DUAL_SOURCE                   translucent pass: f.keep may differ per channel
//   VOXY_EXT_STAGE_VERTEX / _FRAGMENT      which stage the common code is compiled into (always set)
//
// Blending in the translucent pass is premultiplied: result = colour + behind * keep.
// NeoVoxy turns a straight colour into (rgb * a, keep = 1 - a); an extension that sets f.premultiplied writes the
// premultiplied colour into f.colour.rgb and the transmittance into f.keep. Without VOXY_EXT_DUAL_SOURCE the average of
// f.keep is used for all channels.
// In the opaque pass only change f.colour.rgb: the alpha channel carries NeoVoxy's SSAO metadata there.
//
// Relighting (API 2): f.light is voxyExt_lightmap(f.lightLevel).rgb * f.faceShade (to 8-bit precision), so an extension
// can rebuild it from other light levels, for example a shadowed sky level (NeoVoxy's colour is albedo * tint * light):
//   #ifdef VOXY_EXT_LIGHTMAP
//   vec3 lit = voxyExt_lightmap(vec2(f.lightLevel.x, f.lightLevel.y * shadow)).rgb * f.faceShade;
//   f.colour.rgb = f.albedo.rgb * f.bathyTint * lit;
//   #endif
// The /voxy debug views that replace the light colour (LOD level, stored light, full bright) break that equality.

#import <voxy:util/band.glsl>
#define voxyExt_bandMetric bandMetric

#if defined(VOXY_EXT_VERTEX) && !defined(PATCHED_SHADER)
#define VOXY_EXT_RUN_VERTEX
#endif
#if defined(VOXY_EXT_FRAGMENT) && !defined(PATCHED_SHADER)
#define VOXY_EXT_RUN_FRAGMENT
#endif
#if defined(VOXY_EXT_RUN_VERTEX) || defined(VOXY_EXT_RUN_FRAGMENT)
#define VOXY_EXT_RUN_ANY
#endif

// quadFlags bits (vertex and fragment)
#define VOXY_EXT_QUAD_WATER 1u        // the model uses the water datum (water surfaces and sides)
#define VOXY_EXT_QUAD_LEAF 2u         // leaf model (cube or card)
#define VOXY_EXT_QUAD_LEAF_CARD 4u    // Rainbow's Foliage leaf card (never merged)
#define VOXY_EXT_QUAD_FLUID_SHAPE 8u  // sloped fluid surface quad (1x1, corners at vanilla fluid heights)
#define VOXY_EXT_QUAD_UNMERGED 16u    // the quad covers one voxel (no greedy merge): per-vertex offsets cannot crack
// bits 8-9: column anchor of unmerged foliage (0 none, 1 bottom edge pinned, 2 top edge pinned)
uint voxyExt_anchor(uint quadFlags) { return (quadFlags >> 8u) & 3u; }

// API 2: (block, sky) light levels 0..15 of a raw light word (VoxyExtVertex.light), the voxyExt_lightmap argument.
vec2 voxyExt_lightLevel(uint light) { return vec2((light >> 4u) & 15u, light & 15u); }

#ifdef LIGHTING_SAMPLER_BINDING
// API 2, both stages: the vanilla lightmap colour (rgba) at level = (block, sky) light levels 0..15, with the lookup the
// LOD terrain itself uses (Embeddium's: uv = level * 16 / 256, clamped to the first and last texel centre). Fractional
// levels interpolate between the lightmap texels, so sky * k gives the same partial shadow vanilla-style shaders get.
#define VOXY_EXT_LIGHTMAP 1
vec4 voxyExt_lightmap(vec2 level) { return textureLod(lightSampler, getVanillaLightmapUvLevel(level), 0.0); }
#endif

struct VoxyExtVertex {
    vec3 relPos;        // corner position relative to the camera (blocks), before the offset
    vec3 offset;        // out: added to the corner (blocks)
    vec4 vary;          // out: interpolated into VoxyExtFragment.vary
    uint face;          // 0 down, 1 up, 2 north, 3 south, 4 west, 5 east
    uint material;      // OR of the extensions' material words for the model
    uint quadFlags;     // VOXY_EXT_QUAD_*
    uint light;         // raw light: bits 0-3 sky, 4-7 block
    uint lodLevel;
    float lodScale;     // blocks per LOD voxel (1 << lodLevel)
    float voxelFracY;   // corner height inside its voxel, 0 (floor) .. 1 (top)
    float blocksPerPixel;// size of one screen pixel one block in front of the camera (0 = unknown)
};

struct VoxyExtFragment {
    vec4 colour;        // inout: straight-alpha colour NeoVoxy would write (premultiplied if f.premultiplied is set)
    vec3 keep;          // out (translucent, with premultiplied): per-channel share of what is behind that shows through
    bool premultiplied; // out
    vec4 vary;          // from the vertex stage
    vec3 relPos;        // fragment position relative to the camera (blocks)
    vec3 geoNormal;     // geometric normal, facing the camera
    vec4 albedo;        // texture sample before tint and light
    vec3 tint;          // biome / block tint (1 when untinted)
    vec3 bathyTint;     // tint after NeoVoxy's Bathymetry depth ramp (= tint without Bathymetry)
    vec3 light;         // lightmap colour times face shade (= voxyExt_lightmap(lightLevel).rgb * faceShade)
    float sky;          // raw sky light 0..1
    float block;        // raw block light 0..1
    float fragDepth;    // linear view depth of this fragment (blocks)
    float sceneDepth;   // linear view depth of the opaque LOD terrain behind, -1 when unknown
    uint face;
    uint material;
    uint quadFlags;
    float lodScale;
    vec2 lightLevel;    // API 2: (block, sky) light levels 0..15 as stored (= vec2(block, sky) * 15)
    float faceShade;    // API 2: the shade factor inside light: vanilla directional face shade (Level.getShade per face,
                        // the shade:false value for unshaded models); Rainbow's leaf cards their smooth-lighting AO
                        // instead, distant leaf cubes their face shade
};

// Linear view depth (blocks) of a window-space depth of the LOD projection (gl_FragCoord.z or the opaque depth copy).
// Handles both depth conventions: extProjection.z is 1 when window depth equals NDC depth (glClipControl zero-one).
float voxyExt_linearDepth(float windowZ) {
    float ndc = extProjection.z > 0.5 ? windowZ : windowZ * 2.0 - 1.0;
    return extProjection.y / (ndc + extProjection.x);
}
