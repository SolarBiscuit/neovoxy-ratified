package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;

import java.util.function.BooleanSupplier;

public class RenderPipelineFactory {
    public static AbstractRenderPipeline createPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        //Extensions' build-time answers (GLSL, requires, targetApi) are read once per pipeline build
        me.cortex.voxy.client.api.ext.LodShaderExtensions.beginBuild();
        //Note this is where will choose/create e.g. IrisRenderPipeline or normal pipeline
        AbstractRenderPipeline pipeline = null;
        if (IrisUtil.IRIS_INSTALLED && IrisUtil.SHADER_SUPPORT) {
            pipeline = createIrisPipeline(properties, nodeManager, nodeCleaner, traversal, frexSupplier);
            if (pipeline == null && IrisUtil.irisShaderPackEnabled()
                    && me.cortex.voxy.client.iris.IrisShaderPatch.CURRENT_PACK_HAS_PATCH) {
                // Patched pack is still constructing; do not blit onto the vanilla main target.
                return null;
            }
        }
        if (pipeline == null) {
            pipeline = new NormalRenderPipeline(properties, nodeManager, nodeCleaner, traversal, frexSupplier);
        }
        return pipeline;
    }

    private static AbstractRenderPipeline createIrisPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        if (IrisUtil.VISUS) {
            return createVisusPipeline(properties, nodeManager, nodeCleaner, traversal, frexSupplier);
        }
        var irisPipe = IrisUtil.constructingPipeline();
        if (irisPipe == null) {
            irisPipe = Iris.getPipelineManager().getPipelineNullable();
        }
        if (irisPipe == null) {
            return null;
        }
        if (irisPipe instanceof IGetIrisVoxyPipelineData getVoxyPipeData) {
            var pipeData = getVoxyPipeData.voxy$getPipelineData();
            if (pipeData == null) {
                return null;
            }
            Logger.info("Creating voxy iris render pipeline");
            try {
                return new IrisVoxyRenderPipeline(properties, pipeData, nodeManager, nodeCleaner, traversal, frexSupplier);
            } catch (Exception e) {
                Logger.error("Failed to create iris render pipeline", e);
                IrisUtil.disableIrisShaders();
                return null;
            }
        }
        return null;
    }

    /** Visus: the pipeline data comes from compat/visus, and a failure disables NeoVoxy's pipeline for the pack, not the shaders (#30). */
    private static AbstractRenderPipeline createVisusPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        var pipeData = me.cortex.voxy.client.compat.visus.VisusPath.dataForNewPipeline();
        if (pipeData == null) {
            return null;
        }
        Logger.info("Creating voxy iris render pipeline");
        try {
            return new IrisVoxyRenderPipeline(properties, pipeData, nodeManager, nodeCleaner, traversal, frexSupplier);
        } catch (Exception e) {
            me.cortex.voxy.client.compat.visus.VisusPath.pipelineFailed(pipeData, e);
            return null;
        }
    }
}
