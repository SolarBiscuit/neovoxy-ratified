package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class MixinClientPacketListener {
    @Inject(method = "handleLogin", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;setLevel(Lnet/minecraft/client/multiplayer/ClientLevel;)V", shift = At.Shift.BEFORE))
    private void voxy$init(ClientboundLoginPacket packet, CallbackInfo ci) {
        if (ClientSessionEvents.inSession) {
            //The previous session never ended (missed disconnect path), restart it so the old instance
            // (and its save path) is not reused for this world/server
            Logger.warn("Previous voxy session was still active on login, restarting session");
            ClientSessionEvents.sessionEnd();
        }
        ClientSessionEvents.sessionStart();
    }
}
