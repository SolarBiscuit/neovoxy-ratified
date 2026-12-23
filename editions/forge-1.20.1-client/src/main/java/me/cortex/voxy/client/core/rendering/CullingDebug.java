package me.cortex.voxy.client.core.rendering;

/**
 * Debug switches for isolating LOD culling problems (/voxy debug culling). The HiZ and raster switches are compiled
 * into the traversal and command generation shaders, so changing them rebuilds the shader pipeline (not the whole
 * renderer, so LOD residency is kept and the result is comparable). Not saved.
 */
public final class CullingDebug {
    //Traversal: skip the HiZ (depth pyramid) occlusion test, nodes are only frustum culled
    public static volatile boolean disableHiz;
    //Command generation: draw every section in the render list, skipping the bounding box raster occlusion test
    public static volatile boolean disableRasterCull;
    //Do not mask LODs behind loaded vanilla chunk sections (vanilla terrain itself still covers them)
    public static volatile boolean disableChunkBoundMask;
    //Run HiZ, traversal and command generation every frame instead of reusing them while the scene is unchanged
    public static volatile boolean disableCullingReuse;
    //Traversal: compare node depth with the HiZ in window depth (0.5*ndc+0.5 without glClipControl) instead of raw NDC.
    // On since 1.48.0 (C2). Off (/voxy debug culling hizold) = the test before it, which hid a node only behind something
    // at most half as far away
    public static volatile boolean hizWindowDepth = true;

    private CullingDebug() {
    }

    public static String describe() {
        if (!disableHiz && !disableRasterCull && !disableChunkBoundMask && !disableCullingReuse && hizWindowDepth) return "normal";
        StringBuilder sb = new StringBuilder();
        if (disableHiz) sb.append("HiZ off ");
        if (disableRasterCull) sb.append("raster occlusion off ");
        if (disableChunkBoundMask) sb.append("chunk mask off ");
        if (disableCullingReuse) sb.append("culling reuse off ");
        if (!hizWindowDepth) sb.append("HiZ depth test from before 1.48.0 ");
        return sb.toString().trim();
    }
}
