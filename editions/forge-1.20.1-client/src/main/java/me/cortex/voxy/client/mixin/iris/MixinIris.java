package me.cortex.voxy.client.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.iris.ShaderLoadError;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.materialmap.NamespacedId;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = Iris.class, remap = false)
public class MixinIris {
    @WrapOperation(method = "createPipeline", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shaderpack/ShaderPack;getProgramSet(Lnet/irisshaders/iris/shaderpack/materialmap/NamespacedId;)Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;"))
    private static ProgramSet voxy$redirectProgramSet(ShaderPack shaderPack, NamespacedId dim, Operation<ProgramSet> original) {
        try {
            return original.call(shaderPack, dim);
        } catch (ShaderLoadError e) {
            //1.47.5: null on purpose: Oculus 1.8.0 catches only around new IrisRenderingPipeline (a rethrow here crashes),
            // so it falls back to its vanilla pipeline with a NullPointerException; the log says what it really was
            Logger.error("The shader pack's voxy.json was rejected; Oculus will report a NullPointerException and fall back"
                    + " to its vanilla pipeline. Cause: " + e.getMessage(), e);
            //The pack's voxy.json was rejected (parse/version error) and Oculus falls back to its vanilla pipeline: the
            // flag was set before parsing, and left on it made the pipeline factory wait for a patched pipeline forever
            me.cortex.voxy.client.iris.IrisShaderPatch.CURRENT_PACK_HAS_PATCH = false;
            me.cortex.voxy.client.iris.ShaderCompatStatus.setUnpatchedFallback();
            return null;
        }
    }
}
