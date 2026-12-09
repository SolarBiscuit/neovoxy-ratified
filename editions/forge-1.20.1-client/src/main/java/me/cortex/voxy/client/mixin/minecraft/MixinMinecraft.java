package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.ClientSessionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MixinMinecraft {
    //clearLevel() delegates to clearLevel(Screen), and PauseScreen's Save & Quit / disconnect paths call
    // clearLevel(Screen) directly, so hooking the Screen overload covers every way of leaving a world
    @Inject(method = "clearLevel(Lnet/minecraft/client/gui/screens/Screen;)V", at = @At("TAIL"), require = 0)
    private void voxy$injectClearLevel(Screen screen, CallbackInfo ci) {
        voxy$closeSession();
    }

    private static void voxy$closeSession() {
        if (ClientSessionEvents.inSession) {
            ClientSessionEvents.sessionEnd();
        }
    }
}
