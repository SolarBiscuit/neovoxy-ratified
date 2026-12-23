package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.material.FogType;

/**
 * Camera-centred handoff band between vanilla terrain and LODs (port of the 26.1.2 circular LOD transition).
 * Between fadeStart and fadeEnd (band metric from the camera, in blocks; 3D distance before 1.46.0) loaded vanilla terrain is replaced by LOD
 * pixels with a world-stable ordered dither whose coverage rises across the band; past fadeEnd only LODs draw.
 * Off under Oculus shader packs (they own their own LOD transitions), underwater and with a detached camera.
 */
public final class LodBoundaryFade {
    private static final float MIN_VANILLA_RADIUS = 16.0f;
    private static final Distances DISABLED = new Distances(0.0f, 0.0f);
    private static int cachedRenderDistance = Integer.MIN_VALUE;
    private static boolean cachedEnabled;
    private static int cachedLength;
    private static int cachedInset;
    private static boolean cachedSubmerged;
    private static boolean cachedDetachedCamera;
    private static boolean cachedShaders;
    private static net.minecraft.world.phys.Vec3 fluidCheckedAt;
    private static boolean submergedNow;
    private static Distances cachedDistances = DISABLED;

    private LodBoundaryFade() {}

    public record Distances(float fadeStart, float fadeEnd) {
        public boolean enabled() { return this.fadeEnd > this.fadeStart; }
    }

    /**
     * 1.46.0: the band metric of util/band.glsl, camera-relative: Sodium/Embeddium's section distance test (vanilla's
     * cylindrical fog shape), so the band follows where vanilla terrain ends at every camera height.
     */
    public static double metric(double dx, double dy, double dz) {
        return Math.max(Math.sqrt(dx * dx + dz * dz), Math.abs(dy));
    }

    public static Distances getDistances() {
        VoxyConfig config = VoxyConfig.CONFIG;
        Minecraft minecraft = Minecraft.getInstance();
        int renderDistance = minecraft.options.getEffectiveRenderDistance();
        var camera = minecraft.gameRenderer.getMainCamera();
        //1.48.0 (L7): asked once per camera setup, which makes a new position object each frame. The fluid check walks the
        // near plane and was, with about ten calls a frame, more than half of all garbage NeoVoxy made
        var position = camera.getPosition();
        if (position != fluidCheckedAt) {
            submergedNow = camera.getFluidInCamera() != FogType.NONE;
            fluidCheckedAt = position;
        }
        boolean submerged = submergedNow;
        boolean detachedCamera = minecraft.player != null
                && position.distanceToSqr(minecraft.player.position()) > 64.0;
        boolean shaders = IrisUtil.irisShaderPackEnabled();

        if (renderDistance == cachedRenderDistance
                && config.enableLodBoundaryFade == cachedEnabled
                && config.lodBoundaryFadeLength == cachedLength
                && config.lodBoundaryInset == cachedInset
                && submerged == cachedSubmerged
                && detachedCamera == cachedDetachedCamera
                && shaders == cachedShaders) return cachedDistances;

        cachedRenderDistance = renderDistance;
        cachedEnabled = config.enableLodBoundaryFade;
        cachedLength = config.lodBoundaryFadeLength;
        cachedInset = config.lodBoundaryInset;
        cachedSubmerged = submerged;
        cachedDetachedCamera = detachedCamera;
        cachedShaders = shaders;

        float vanillaDistance = renderDistance * 16.0f;
        if (!config.enableLodBoundaryFade || submerged || detachedCamera || shaders) {
            return cachedDistances = new Distances(vanillaDistance, vanillaDistance);
        }
        float fadeEnd = Math.max(MIN_VANILLA_RADIUS, vanillaDistance - config.lodBoundaryInset);
        float fadeWidth = Math.min(config.lodBoundaryFadeLength,
                Math.max(0.0f, fadeEnd - MIN_VANILLA_RADIUS));
        if (fadeWidth < 1.0f) return cachedDistances = new Distances(vanillaDistance, vanillaDistance);
        return cachedDistances = new Distances(fadeEnd - fadeWidth, fadeEnd);
    }
}
