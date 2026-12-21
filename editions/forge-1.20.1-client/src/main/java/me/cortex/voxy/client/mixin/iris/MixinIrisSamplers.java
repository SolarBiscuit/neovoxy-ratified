package me.cortex.voxy.client.mixin.iris;

import com.google.common.collect.ImmutableSet;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.VoxySamplers;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.IntSupplier;
import java.util.function.Supplier;

@Mixin(value = IrisSamplers.class, remap = false)
public class MixinIrisSamplers {
    /**
     * 1.47.7: while NeoVoxy impersonates Distant Horizons, Oculus 1.8.0's own dhDepthTex/dhDepthTex0/dhDepthTex1 samplers
     * (no DH installed: texture -1) are left out. Oculus adds a binding per registration without merging names, so its
     * -1 binding stayed next to NeoVoxy's (registered at TAIL, which the sampler uniform ends up pointing at) and was
     * bound every frame: GL_INVALID_OPERATION "<texture> is not a valid texture name" in every pass that samples them
     * (MakeUp 9.5e and Solas 3.7 composites, about 50 a second).
     */
    @WrapOperation(method = "addRenderTargetSamplers", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/gl/sampler/SamplerHolder;addDynamicSampler(Lnet/irisshaders/iris/gl/texture/TextureType;Ljava/util/function/IntSupplier;Lnet/irisshaders/iris/gl/sampler/GlSampler;[Ljava/lang/String;)Z"))
    private static boolean voxy$skipOculusDhDepth(SamplerHolder holder, TextureType type, IntSupplier texture, GlSampler sampler,
                                                  String[] names, Operation<Boolean> original) {
        if (names.length > 0 && names[0].startsWith("dhDepthTex") && IrisShaderPatch.impersonateDistantHorizons()
                && VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.SHADER_SUPPORT) {
            return false;
        }
        return original.call(holder, type, texture, sampler, names);
    }

    @Inject(method = "addRenderTargetSamplers", at = @At("TAIL"))
    private static void voxy$injectSamplers(SamplerHolder samplers, Supplier<ImmutableSet<Integer>> flipped, RenderTargets renderTargets, boolean isFullscreenPass, WorldRenderingPipeline pipeline, CallbackInfo ci) {
        if (pipeline instanceof IrisRenderingPipeline ipipe) {
            VoxySamplers.addSamplers(ipipe, samplers);
        }
    }
}
