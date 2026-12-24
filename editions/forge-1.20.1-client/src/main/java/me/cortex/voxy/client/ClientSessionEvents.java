package me.cortex.voxy.client;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;

public class ClientSessionEvents {
    public static boolean inSession = false;

    public static void sessionStart() {
        if (inSession) {
            Logger.error("Tried to start a new session while in a session, ending the previous session first");
            sessionEnd();
        }
        inSession = true;

        //Should never try creating multiple instances via session start
        if (VoxyCommon.getInstance() != null) {
            Logger.error("Voxy instance was still active at session start, shutting it down");
            VoxyCommon.shutdownInstance();
        }

        if (VoxyCommon.isAvailable()) {
            if (VoxyConfig.CONFIG.enabled) {
                VoxyCommon.createInstance();
            }
        }
    }

    public static void sessionEnd() {
        if (!inSession) {
            Logger.warn("Tried to end a session while not in a session");
        }
        inSession = false;

        //The LOD renderer holds a world ref and uses the instance's services and shared GPU resources; it must go first.
        // Usually setLevel already did this, but a second login packet (proxy server switch) ends the session before setLevel
        var levelRenderer = net.minecraft.client.Minecraft.getInstance().levelRenderer;
        if (levelRenderer instanceof me.cortex.voxy.client.core.IGetVoxyRenderSystem holder) {
            holder.voxy$shutdownRenderer();
        }
        me.cortex.voxy.client.api.ext.LodShaderExtensions.onSessionEnd();
        if (VoxyClient.isXaeroWorldMapPresent()) {
            //1.47.7: before the instance goes, so its scanner no longer holds the world (see onSessionEnd)
            me.cortex.voxy.client.compat.xaero.XaeroLodMapWriter.INSTANCE.onSessionEnd();
        }
        ChunkLeaveIngest.clear();//1.47.6: it held the last ClientLevel (the whole world) until the next session
        ClientSectionReingest.clear();
        VoxyCommon.shutdownInstance();
        me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery.releaseAtlasSnapshot();
        me.cortex.voxy.client.core.model.LodTintCache.clear();//1.48.0: its keys are the left world's biomes
        me.cortex.voxy.client.distantgen.DistantLodGenerator.INSTANCE.onSessionEnd();
    }
}
