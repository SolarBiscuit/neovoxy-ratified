package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.ShaderCompatStatus;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.shaderpack.properties.ShaderProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Function;

@Mixin(value = ProgramSet.class, remap = false)
public class MixinProgramSet implements IGetVoxyPatchData {
    @Unique IrisShaderPatch patchData;

    //1.47.4: the pack probe runs here, at RETURN, right before the patch is made. It was a second constructor inject at
    // @At(value = "INVOKE", target = Object.<init>, shift = AFTER), which the Mixin of Forge 1.20.1 refuses
    // (InvalidInjectionException, so Oculus 1.8.0 with any shader pack crashed at start). Nothing reads the probe's
    // result (CURRENT_PACK_HAS_PATCH, ShaderCompatStatus) while ProgramSet is constructed: only the pipeline factory does,
    // afterwards. docs/Testing/Scripts/check_ctor_injects.py keeps constructor injects at RETURN/TAIL
    @Inject(method = "<init>", at = @At("RETURN"))
    private void voxy$injectPatchMaker(AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider, ShaderProperties shaderProperties, ShaderPack pack, CallbackInfo ci) {
        if (VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.SHADER_SUPPORT) {
            me.cortex.voxy.client.iris.OculusPatchSource.detectPackPatch(directory, sourceProvider);
            this.patchData = me.cortex.voxy.client.iris.OculusPatchSource.makePatch(pack, directory, sourceProvider);
        } else {
            ShaderCompatStatus.reset();
            IrisShaderPatch.CURRENT_PACK_HAS_PATCH = false;
        }
    }

    @Override
    public IrisShaderPatch voxy$getPatchData() {
        return this.patchData;
    }
}
