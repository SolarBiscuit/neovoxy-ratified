package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;

/**
 * Values NeoVoxy gives shader packs (the vx* and dh* uniforms), shared by the plain-Oculus path ({@link VoxyUniforms})
 * and the Visus path. No Oculus or Visus types here.
 */
public final class VoxyLodValues {
    private VoxyLodValues() {
    }

    //Null while the render system is absent, its Iris pipeline is pending (shader reload) or during the shadow pass
    public static Viewport<?> viewport() {
        var getVrs = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
        if (getVrs == null || getVrs.voxy$getRenderSystem() == null) {
            return null;
        }
        return getVrs.voxy$getRenderSystem().getViewport();
    }

    public static float dhNearPlane() {
        Minecraft mc = Minecraft.getInstance();
        int chunks = mc != null && mc.options != null ? mc.options.getEffectiveRenderDistance() : 12;
        return Math.max(16.0f, chunks * 16.0f - 16.0f);
    }

    public static float dhFarPlane() {
        return Math.max(1024.0f, VoxyConfig.CONFIG.getLodRenderDistanceBlocks());
    }

    public static int dhRenderDistanceBlocks() {
        return VoxyConfig.CONFIG.getLodRenderDistanceBlocks();
    }

    /** In chunks. */
    public static int vxRenderDistance() {
        return Math.round(VoxyConfig.CONFIG.sectionRenderDistance * 32);
    }

    /** Names the depth textures go by in packs: Voxy's own, plus the Distant Horizons ones when impersonating. */
    public static String[] opaqueDepthNames() {
        return IrisShaderPatch.impersonateDistantHorizons()
                ? new String[]{"vxDepthTexOpaque", "dhDepthTex1"}
                : new String[]{"vxDepthTexOpaque"};
    }

    public static String[] translucentDepthNames() {
        return IrisShaderPatch.impersonateDistantHorizons()
                ? new String[]{"vxDepthTexTrans", "dhDepthTex", "dhDepthTex0"}
                : new String[]{"vxDepthTexTrans"};
    }

    /** The depth texture the LOD pass left, or 0 while there is no pipeline for the data (first frame, reload). */
    public static int depthTexture(IrisVoxyRenderPipelineData data, boolean translucent) {
        if (data == null || data.thePipeline == null) {
            return 0;
        }
        var texture = translucent ? data.thePipeline.fbTranslucent.getDepthTex() : data.thePipeline.fb.getDepthTex();
        return texture == null ? 0 : texture.id;
    }
}
