package me.cortex.voxy.client.mixin.fakesight;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

@Mixin(Options.class)
public abstract class MixinOptions {
    //1.47.5: @WrapOperation instead of an exclusive @Redirect, so another mod wrapping the same call still applies
    @WrapOperation(method = "broadcastOptions", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;", ordinal = 0), require = 0)
    private Object voxy$extendedDistance(OptionInstance<?> option, Operation<Object> original) {
        return VoxyConfig.CONFIG.enableExtendedRequestDistance
                ? Integer.valueOf(VoxyConfig.CONFIG.getRequestDistance()) : original.call(option);
    }
}
