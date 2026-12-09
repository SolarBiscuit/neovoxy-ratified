package me.cortex.voxy.client.iris;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

public class VoxySamplers {
    //Shared by every program/pipeline (like IrisSamplers' static samplers), created lazily on the render
    // thread the first time samplers are registered so pipeline rebuilds dont leak GL sampler objects
    private static GlSampler depthSampler;

    private static GlSampler getDepthSampler() {
        if (depthSampler == null) {
            depthSampler = new GlSampler(false, true, false, false);
        }
        return depthSampler;
    }

    public static void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        // Oculus 1.20.1 compiles composite programs while IrisRenderingPipeline is
        // still inside its constructor. Register the names unconditionally here;
        // their suppliers stay inert until Voxy's pipeline exists.
            String[] opaqueNames = VoxyLodValues.opaqueDepthNames();
            String[] translucentNames = VoxyLodValues.translucentDepthNames();

            samplers.addDynamicSampler(TextureType.TEXTURE_2D,
                    () -> VoxyLodValues.depthTexture(((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData(), false),
                    getDepthSampler(), opaqueNames);

            samplers.addDynamicSampler(TextureType.TEXTURE_2D,
                    () -> VoxyLodValues.depthTexture(((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData(), true),
                    getDepthSampler(), translucentNames);
    }
}
