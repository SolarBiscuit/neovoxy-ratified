package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.GPUTiming;

import java.util.Locale;

/**
 * LOD GPU budget (option): keeps the LOD pipeline's GPU time per frame near a target by coarsening distant LODs at
 * runtime. Only frames that drew LODs count (reused images would make any detail look free while standing still).
 * Detail drops quickly when over budget and recovers slowly, and only while the mesh backlog is small, so it does not
 * oscillate.
 * <p>
 * 1.44.2 (far-first): until 1.44.1 the budget multiplied the render precision itself, so near and mid LODs coarsened
 * as much as the horizon, and a long view from a mountain looked like a low precision setting. Now the precision stays
 * as configured and the budget raises the traversal's distance falloff instead ({@link #extraFalloff()}): the area a
 * node must cover before it refines grows with the squared distance fraction, so nodes near the camera keep their
 * detail (a quarter of the LOD range out: about 1.3x at the most) and the far edge coarsens by as much as the global
 * scaling did. {@link #detailScale()} keeps its meaning (the coarsening at the far edge, as a size factor).
 */
public final class LodGpuBudget {
    private static final long ADJUST_INTERVAL_NANOS = 500_000_000L;
    private static final float MAX_SCALE = 8.0f;

    //Benchmarks set the precision themselves
    public static volatile boolean suspended;

    private static float detailScale = 1.0f;
    private static float averageMs = -1.0f;
    private static int seenSeq;
    private static long lastAdjust;
    private static boolean enabledTiming;

    private LodGpuBudget() {
    }

    /** Multiplier on the render precision size (1 = as configured, larger = coarser). */
    public static float detailScale() {
        return detailScale;
    }

    /** Render precision the traversal uses this frame: the configured one (1.44.2; the budget acts on the falloff). */
    public static float effectiveSubdivisionSize() {
        return VoxyConfig.CONFIG.subDivisionSize;
    }

    /**
     * Extra distance-falloff exponent from the budget (1.44.2), added to {@code 2 x lodFalloffLevels}: the far edge's
     * refine area grows by {@code detailScale^2}, the same as the old global size factor gave there.
     */
    public static float extraFalloff() {
        return detailScale <= 1.0f ? 0.0f : (float) (2.0 * Math.log(detailScale) / Math.log(2.0));
    }

    /** New renderer (shader pack toggled, reload): timings from the old pipeline say nothing about this one. */
    public static void reset() {
        detailScale = 1.0f;
        averageMs = -1.0f;
        seenSeq = GPUTiming.INSTANCE.lodFrameSeq;
    }

    /** Render thread, once per frame after GPUTiming.tick. */
    public static void update(boolean meshBacklogSmall) {
        float budget = VoxyConfig.CONFIG.lodGpuBudgetMs;
        var timing = GPUTiming.INSTANCE;
        if (budget <= 0.0f) {
            detailScale = 1.0f;
            averageMs = -1.0f;
            if (enabledTiming) {
                enabledTiming = false;
                timing.setEnabled(false);
            }
            return;
        }
        if (!timing.isEnabled() && !suspended) {
            timing.setEnabled(true);//cheap timestamp queries; the measurement this needs
            enabledTiming = true;
        }
        if (suspended) {
            averageMs = -1.0f;
            return;
        }
        int seq = timing.lodFrameSeq;
        if (seq != seenSeq) {
            seenSeq = seq;
            float ms = timing.lastLodFrameMs;
            if (ms > 0.0f) {
                averageMs = averageMs < 0.0f ? ms : averageMs * 0.95f + ms * 0.05f;
            }
        }
        long now = System.nanoTime();
        if (averageMs < 0.0f || now - lastAdjust < ADJUST_INTERVAL_NANOS) {
            return;
        }
        lastAdjust = now;
        if (averageMs > budget * 1.1f) {
            detailScale = Math.min(detailScale * 1.15f, MAX_SCALE);
        } else if (averageMs < budget * 0.7f && detailScale > 1.0f && meshBacklogSmall) {
            detailScale = Math.max(1.0f, detailScale / 1.08f);
        }
    }

    public static String debugLine() {
        float budget = VoxyConfig.CONFIG.lodGpuBudgetMs;
        if (budget <= 0.0f) return null;
        if (suspended) return "LOD GPU budget: paused (benchmark)";
        return String.format(Locale.ROOT, "LOD GPU budget: %.0f ms, average %.2f ms, far LODs x%.2f coarser (precision %.0f near)",
                budget, averageMs, detailScale, effectiveSubdivisionSize());
    }
}
