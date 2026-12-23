#version 450

#import <voxy:util/depthutils.glsl>

layout(location = 0) in vec2 uv;
layout(binding = 0) uniform sampler2D depthTex;
#ifdef OUTPUT_COLOUR
layout(location=0) out vec4 colour;
#endif
#ifdef EXPLICIT_LEVEL
//-1: first level, read from level 0 of the scene depth (baseSize texels); otherwise the HiZ level read, so the chain
// needs no base/max level changes between levels (reading level n-1 while writing n, separated by texture barriers)
layout(location = 1) uniform int srcLevel;
layout(location = 2) uniform ivec2 baseSize;
#endif
void main() {
    #ifdef EXPLICIT_LEVEL
    //Exact 2:1 footprint at every level, scene depth included (1.45.1): level 0 is half the scene size, so each texel
    // reduces exactly the 2x2 pixels under it. The old power-of-two level 0 (1920 -> 1024) gathered 2x2 texels for a
    // ~1.9 texel footprint that can span 3, so slivers of geometry never reached the pyramid (over-culling holes).
    int lvl = max(srcLevel, 0);
    ivec2 srcSize = srcLevel < 0 ? baseSize : textureSize(depthTex, srcLevel);
    ivec2 dst = ivec2(gl_FragCoord.xy);
    ivec2 lo = min(dst * 2, srcSize - 1);
    ivec2 hi = min(dst * 2 + 1, srcSize - 1);
    //GL floors odd level sizes, so the last texel of a row/column also covers the odd trailing source texel
    ivec2 dstLast = max(srcSize >> 1, ivec2(1)) - 1;
    if (dst.x == dstLast.x) hi.x = srcSize.x - 1;
    if (dst.y == dstLast.y) hi.y = srcSize.y - 1;
    //1.48.0 (NVX-006): empty pixels stay FAR. They were turned into NEAR here, so a texel with nothing but sky in it said
    // "everything behind me is hidden", and LOD sections with only sky behind them (floating islands, tall builds, the
    // whole view right after a rebuild) were culled. Pixels vanilla owns are NEAR already (setup_stencil_depth.frag).
    float res = NEAR;
    for (int y = lo.y; y <= hi.y; y++) {
        for (int x = lo.x; x <= hi.x; x++) {
            res = REDUCTION(res, texelFetch(depthTex, ivec2(x, y), lvl).r);
        }
    }
    #else
    vec4 depths = textureGather(depthTex, uv, 0); // Get depth values from all surrounding texels.

    bvec4 cv = equal(vec4(FAR), depths);
    if (any(cv)) {//Patch holes (its very dodgy but should work :tm:, should clamp it to the first 3 levels)
        depths = mix(vec4(NEAR), depths, cv);
    }

    float res = REDUCTION(REDUCTION(depths.x, depths.y), REDUCTION(depths.z, depths.w));
    #endif

    #ifdef OUTPUT_COLOUR
    colour = vec4(res);
    #else
    gl_FragDepth = res; // Write conservative depth.
    #endif
}
