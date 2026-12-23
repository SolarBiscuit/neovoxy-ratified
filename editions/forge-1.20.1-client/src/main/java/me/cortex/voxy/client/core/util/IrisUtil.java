package me.cortex.voxy.client.core.util;

import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.shadows.ShadowRenderer;

import java.io.IOException;

public class IrisUtil {
    public record CapturedViewportParameters(ChunkRenderMatrices matrices, int width, int height, double x, double y, double z) {
        public Viewport<?> apply(VoxyRenderSystem vrs) {
            return vrs.setupViewport(this.matrices.projection(), this.matrices.modelView(), this.width, this.height, this.x, this.y, this.z);
        }
    }

    public static CapturedViewportParameters CAPTURED_VIEWPORT_PARAMETERS;
    private static final ThreadLocal<net.irisshaders.iris.pipeline.WorldRenderingPipeline> CONSTRUCTING_PIPELINE = new ThreadLocal<>();

    public static void beginConstructingPipeline(net.irisshaders.iris.pipeline.WorldRenderingPipeline pipeline) {
        CONSTRUCTING_PIPELINE.set(pipeline);
    }

    public static void endConstructingPipeline() {
        CONSTRUCTING_PIPELINE.remove();
    }

    public static net.irisshaders.iris.pipeline.WorldRenderingPipeline constructingPipeline() {
        return CONSTRUCTING_PIPELINE.get();
    }

    public static final boolean IRIS_INSTALLED = VoxyCommon.getPlatformUtil().isModLoaded("iris") || VoxyCommon.getPlatformUtil().isModLoaded("oculus");
    /** Visus 0.5+ is installed: shader packs are reached through the Visus API (compat/visus), never through Oculus internals. */
    public static final boolean VISUS = IRIS_INSTALLED && me.cortex.voxy.client.mixin.ClientVoxyMixinPlugin.hasVisusApi();
    public static final boolean SHADER_SUPPORT = true;//System.getProperty("voxy.enableExperimentalIrisPipeline", "false").equalsIgnoreCase("true");


    private static boolean irisShadowActive0() {
        return ShadowRenderer.ACTIVE;
    }

    public static boolean irisShadowActive() {
        if (VISUS) return me.cortex.voxy.client.compat.visus.VisusPath.shadowActive();
        return IRIS_INSTALLED && irisShadowActive0();
    }

    public static void clearIrisSamplers() {
        //Under Visus the GL scope of the LOD pass puts the sampler objects back
        if (IRIS_INSTALLED && !VISUS) clearIrisSamplers0();
    }
    /** {@link #reload}, with a failure (a pack that does not compile) in the log instead of thrown. */
    public static void reloadLogged() {
        try {
            reload();
        } catch (Throwable t) {
            me.cortex.voxy.common.Logger.error("Reloading the shader pack failed", t);
        }
    }

    public static void reload() {
        if (VISUS) {
            me.cortex.voxy.client.compat.visus.VisusPath.reload();
        } else if (IRIS_INSTALLED) {
            reload0();
        }
    }

    private static void reload0() {
        try {
            if (IrisApi.getInstance().isShaderPackInUse()||IrisApi.getInstance().getConfig().areShadersEnabled()) {//Only reload if there is a shaderpack
                Iris.reload();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Opens the LOD pass's GL scope under Visus (false when there is none or one is already open). Plain Oculus: false. */
    public static boolean openGlScope() {
        return VISUS && me.cortex.voxy.client.compat.visus.VisusPath.openScope();
    }

    public static void closeGlScope() {
        if (VISUS) me.cortex.voxy.client.compat.visus.VisusPath.closeScope();
    }

    private static void clearIrisSamplers0() {
        for (int i = 0; i < 16; i++) {
            IrisRenderSystem.bindSamplerToUnit(i, 0);
        }
    }

    private static boolean irisShaderPackEnabled0() {
        return Iris.getCurrentPack().isPresent();
    }

    public static boolean irisShaderPackEnabled() {
        if (VISUS) return me.cortex.voxy.client.compat.visus.VisusPath.packInUse();
        return IRIS_INSTALLED && irisShaderPackEnabled0();
    }
    private static boolean irisShadersEnabledInConfig0() {
        return !Iris.getCurrentPack().isEmpty();
    }
    public static boolean irisShadersEnabledInConfig() {
        if (VISUS) return me.cortex.voxy.client.compat.visus.VisusPath.packSelected();
        return IRIS_INSTALLED && irisShadersEnabledInConfig0();
    }
    //Pack's separateAo directive: vanilla AO goes to vertex alpha instead of being multiplied into the block colour
    private static boolean irisSeparateAo0() {
        return net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings.INSTANCE.shouldUseSeparateAo();
    }
    public static boolean irisSeparateAo() {
        if (VISUS) return me.cortex.voxy.client.compat.visus.VisusPath.separateAo();
        return irisShaderPackEnabled() && irisSeparateAo0();
    }
    public static void disableIrisShaders() {
        //Under Visus nothing turns the shader pack off from here (that was bug #30): the failing pack pipeline is
        // disabled for NeoVoxy alone, see VisusPath.pipelineFailed
        if (VISUS) {
            me.cortex.voxy.client.compat.visus.VisusPath.keepShadersOn();
        } else if (IRIS_INSTALLED) {
            disableIrisShaders0();
        }
    }
    private static void disableIrisShaders0() {
        //Deferred to the next client task (#30): this is reached from inside Oculus's own pipeline construction, and
        // applying the config there reloads Oculus re-entrantly while its half-built pipeline is still on the stack
        net.minecraft.client.Minecraft.getInstance().tell(() ->
                IrisApi.getInstance().getConfig().setShadersEnabledAndApply(false));//Disable shaders
    }
}
