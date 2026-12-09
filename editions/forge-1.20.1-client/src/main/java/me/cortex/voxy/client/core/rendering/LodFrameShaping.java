package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;

/**
 * LOD refresh rate (option, non-shader-pack pipeline only). While engaged the LOD image is composited by the ownership
 * composite (post/lod_composite.frag), which decides vanilla/LOD per screen pixel, so the image can be a few frames old:
 * between refreshes it is reprojected to the current camera. The image covers {@link #OVERSCAN} more of the view on
 * each side, so turning the camera between refreshes does not run off its edges.
 * <p>
 * (1.41.0 also had a LOD render scale; removed in 1.41.2: the LOD pass is bound by quad count, not pixels, so 75% saved
 * 0-5% while its upscale magnified leaf holes into specks.)
 */
public final class LodFrameShaping {
    //5% per side = 21% more target area (8% was 35%: full frames cost 30-60% more quads than they saved)
    public static final float OVERSCAN = 0.05f;
    /** Refresh rate choices (0 = every frame), in slider order. */
    public static final int[] REFRESH_RATES = {0, 240, 165, 144, 120, 60, 30};
    //Parallax (screen pixels at 1440p) allowed for LOD content this close (blocks) between refreshes: reprojection moves
    // the image by direction only, so nearby LOD (unbuilt sections filled by LOD) shifts relative to vanilla when moving
    private static final float EDGE_MARGIN_PIXELS_AT_1440P = 16.0f;
    private static final float EDGE_DISTANCE_BLOCKS = 2.5f;

    //Diagnostics that must measure every LOD frame (HiZ bench) switch reprojection off
    public static volatile boolean suspended;

    private LodFrameShaping() {
    }

    public static boolean active() {
        return refreshHz() > 0 && !IrisUtil.irisShaderPackEnabled();
    }

    public static int refreshHz() {
        return suspended || !refreshEngaged ? 0 : Math.max(0, VoxyConfig.CONFIG.lodRefreshRate);
    }

    //A refresh rate only pays off while the game runs clearly faster than it (otherwise every frame is a full LOD frame
    // anyway, plus the overscan): engaged above 1.25x the rate, released below 1.08x
    private static boolean refreshEngaged;

    /** Render thread, once per frame before the viewport is set up. */
    public static void updateEngagement() {
        int hz = Math.max(0, VoxyConfig.CONFIG.lodRefreshRate);
        if (hz == 0 || suspended) {
            refreshEngaged = false;
            return;
        }
        int fps = net.minecraft.client.Minecraft.getInstance().getFps();
        if (!refreshEngaged && fps > hz * 1.25f) {
            refreshEngaged = true;
        } else if (refreshEngaged && fps < hz * 1.08f) {
            refreshEngaged = false;
        }
    }

    public static boolean refreshEngaged() {
        return refreshEngaged;
    }

    /** LOD target size relative to the screen per axis (the overscan). */
    public static float targetScale() {
        return overscanFactor();
    }

    public static float overscanFactor() {
        return refreshHz() > 0 ? 1.0f + 2.0f * OVERSCAN : 1.0f;
    }

    /**
     * Camera movement (blocks) allowed between refreshes: keeps the parallax of LOD content at
     * {@link #EDGE_DISTANCE_BLOCKS} within {@link #EDGE_MARGIN_PIXELS_AT_1440P}. projectionY is the vanilla projection's m11.
     */
    public static double maxReprojectionShift(float projectionY) {
        float margin = EDGE_MARGIN_PIXELS_AT_1440P;
        return margin * EDGE_DISTANCE_BLOCKS / (Math.max(projectionY, 0.1f) * 1440.0f / 2.0f);
    }
}
