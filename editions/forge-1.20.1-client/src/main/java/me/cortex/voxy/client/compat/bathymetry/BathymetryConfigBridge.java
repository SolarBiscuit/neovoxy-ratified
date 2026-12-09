package me.cortex.voxy.client.compat.bathymetry;

import me.cortex.voxy.common.Logger;

import java.lang.reflect.Method;

/** Reads Bathymetry {@code LeafyConfig} without a compile dependency. */
public final class BathymetryConfigBridge {
    private static final String CONFIG = "me.zipestudio.bathymetry.config.LeafyConfig";
    // Initialised once under the class lock by ensureInit (mesh workers race on the first call); initAttempted
    // is volatile and written last, so a thread that sees it true also sees present and every Method.
    private static volatile Method getInstance;
    private static volatile Method isModEnabled;
    private static volatile Method getIntensity;
    private static volatile Method getShallowDepth;
    private static volatile Method getDeepDepth;
    private static volatile Method getShallowTint;
    private static volatile Method getDeepTint;
    private static volatile Method isSmoothEdges;
    private static volatile Method getSmoothingRadius;
    private static volatile boolean initAttempted;
    private static volatile boolean present;
    // Render thread only (pollConfigChange)
    private static boolean meshFingerprintSeen;
    private static int lastMeshFingerprint;

    public record Snapshot(
            boolean active,
            float intensity,
            float shallowDepth,
            float deepDepth,
            int shallowTintRgb,
            int deepTintRgb,
            boolean smoothEdges,
            int smoothingRadius
    ) {
        public static final Snapshot INACTIVE = new Snapshot(false, 0, 3, 23, 0xFFFFFF, 0xFFFFFF, false, 0);

        public int fingerprint() {
            return (active ? 1 : 0)
                    ^ Float.floatToIntBits(intensity)
                    ^ Float.floatToIntBits(shallowDepth)
                    ^ Float.floatToIntBits(deepDepth)
                    ^ shallowTintRgb
                    ^ deepTintRgb
                    ^ (smoothEdges ? 1 : 0)
                    ^ (smoothingRadius * 31);
        }

        /** Only the settings LodWaterColumnSampler bakes into meshes; tint and intensity are shader uniforms. */
        public int meshFingerprint() {
            int bits = (active ? 1 : 0)
                    | (smoothEdges ? 2 : 0)
                    | (sodiumSliceClip() ? 4 : 0)
                    | (smoothingRadius << 3);
            // the thickness cap follows deepDepth (and shallowDepth through max(deep, shallow + 1))
            return bits * 31 + Float.floatToIntBits(Math.max(deepDepth, shallowDepth + 1.0f));
        }
    }

    private BathymetryConfigBridge() {
    }

    private static volatile Boolean sodiumSliceClip;

    /**
     * Whether vanilla water is meshed by a Sodium-family renderer (Sodium, Embeddium, Rubidium, Xenon). Bathymetry then
     * scans its depth columns through Sodium's WorldSlice, which only holds the chunk section plus 2 blocks around it
     * (air beyond), so near water never measures deeper than 2 blocks under its own 16-block section.
     */
    public static boolean sodiumSliceClip() {
        Boolean clip = sodiumSliceClip;
        if (clip == null) {
            var mods = net.minecraftforge.fml.ModList.get();
            clip = mods != null && (mods.isLoaded("embeddium") || mods.isLoaded("rubidium")
                    || mods.isLoaded("sodium") || mods.isLoaded("xenon"));
            sodiumSliceClip = clip;
        }
        return clip;
    }

    public static boolean isPresent() {
        ensureInit();
        return present;
    }

    // Read every frame (uniforms, config poll) and per mesh; the 9 reflective calls are cached briefly.
    private static volatile Snapshot cached;
    private static volatile long cachedAt;

    public static Snapshot snapshot() {
        long now = System.nanoTime();
        Snapshot snap = cached;
        if (snap != null && now - cachedAt < 500_000_000L) {
            return snap;
        }
        snap = readSnapshot();
        cached = snap;
        cachedAt = now;
        return snap;
    }

    private static Snapshot readSnapshot() {
        ensureInit();
        if (!present) {
            return Snapshot.INACTIVE;
        }
        try {
            Object cfg = getInstance.invoke(null);
            boolean enabled = (boolean) isModEnabled.invoke(cfg);
            float intensity = (float) getIntensity.invoke(cfg);
            int shallow = (int) getShallowTint.invoke(cfg);
            int deep = (int) getDeepTint.invoke(cfg);
            boolean active = enabled && intensity > 0 && !(shallow == 0xFFFFFF && deep == 0xFFFFFF);
            return new Snapshot(
                    active,
                    intensity,
                    ((Number) getShallowDepth.invoke(cfg)).floatValue(),
                    ((Number) getDeepDepth.invoke(cfg)).floatValue(),
                    shallow,
                    deep,
                    (boolean) isSmoothEdges.invoke(cfg),
                    //At most 31: LodWaterColumnSampler's margin indexes one neighbouring 32-wide grid per side
                    Math.max(0, Math.min(31, (int) getSmoothingRadius.invoke(cfg)))
            );
        } catch (Throwable t) {
            Logger.warn("Bathymetry config read failed", t);
            return Snapshot.INACTIVE;
        }
    }

    /** Render thread only. Mesh-baked settings changed: loaded sections must be remeshed to pick them up. */
    public static void pollConfigChange() {
        Snapshot snap = snapshot();
        int fp = snap.meshFingerprint();
        if (meshFingerprintSeen && fp != lastMeshFingerprint) {
            BathymetryRampManager.INSTANCE.onConfigChanged();
        }
        meshFingerprintSeen = true;
        lastMeshFingerprint = fp;
    }

    private static void ensureInit() {
        if (initAttempted) {
            return;
        }
        ensureInitLocked();
    }

    private static synchronized void ensureInitLocked() {
        if (initAttempted) {
            return;
        }
        try {
            Class<?> clz = Class.forName(CONFIG);
            getInstance = clz.getMethod("getInstance");
            isModEnabled = clz.getMethod("isModEnabled");
            getIntensity = clz.getMethod("getIntensity");
            getShallowDepth = clz.getMethod("getShallowDepth");
            getDeepDepth = clz.getMethod("getDeepDepth");
            getShallowTint = clz.getMethod("getShallowTint");
            getDeepTint = clz.getMethod("getDeepTint");
            isSmoothEdges = clz.getMethod("isSmoothEdges");
            getSmoothingRadius = clz.getMethod("getSmoothingRadius");
            present = true;
        } catch (Throwable ignored) {
            present = false;
        }
        initAttempted = true;
    }
}
