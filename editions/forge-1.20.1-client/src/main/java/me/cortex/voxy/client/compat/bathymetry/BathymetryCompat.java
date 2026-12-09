package me.cortex.voxy.client.compat.bathymetry;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import net.minecraftforge.fml.ModList;

public final class BathymetryCompat {
    // Render thread only: last observed enabled() state, null before the first tick
    private static Boolean lastEnabled;

    private BathymetryCompat() {
    }

    public static boolean enabled() {
        return VoxyConfig.CONFIG.bathymetryCompatibility
                && ModList.get().isLoaded("bathymetry")
                && BathymetryConfigBridge.isPresent();
    }

    /** Render thread only (called from the Voxy render system each frame). */
    public static void clientTick() {
        boolean enabled = enabled();
        if (enabled && lastEnabled != null && !lastEnabled) {
            // Thickness grids are only built while enabled, so sections meshed before need a remesh to get them
            BathymetryRampManager.INSTANCE.onConfigChanged();
        }
        lastEnabled = enabled;
        if (enabled) {
            BathymetryConfigBridge.pollConfigChange();
        }
        BathymetryRampManager.INSTANCE.tickUploads();
        if (BathymetryRampManager.INSTANCE.consumeRemeshRequest()) {
            requestRemesh();
        }
    }

    private static void requestRemesh() {
        var renderSystem = IGetVoxyRenderSystem.getNullable();
        if (renderSystem == null) {
            return;
        }
        int count = renderSystem.debugRemeshAll();
        Logger.info("Bathymetry settings changed, remeshing " + count + " LOD sections");
    }
}
