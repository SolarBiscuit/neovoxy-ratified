package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.common.Logger;

import java.util.Arrays;

/**
 * Sizes Voxy's large GPU allocations from the GPU's memory so 4-8GB cards and integrated GPUs (which share system RAM)
 * are not saturated by fixed-size buffers. Cards above 8GB keep the previous sizing.
 * <p>
 * Memory is read through GL_NVX_gpu_memory_info (NVIDIA, exact) or GL_ATI_meminfo (AMD and Mesa, total estimated
 * from the free amount at startup). Intel and other drivers expose neither, so the tier comes from the renderer name.
 */
public final class VramBudget {
    public enum Tier {
        LOW,     //<= ~4.5GB, or an integrated GPU with unknown memory
        MID,     //<= ~6.5GB, or a dedicated GPU with unknown memory
        STANDARD,//<= ~8.5GB
        HIGH
    }

    private static final long MB = 1024L * 1024L;
    private static final long GB = 1024L * MB;

    //LOD memory budget slider steps (MB); 0 = automatic. Only steps up to maxBudgetBytes() are offered
    private static final int[] BUDGET_STEPS_MB = {0, 384, 512, 768, 1024, 1536, 2048, 3072, 4096};

    private static Tier tier;
    private static boolean integrated;

    private VramBudget() {
    }

    public static synchronized Tier tier() {
        if (tier == null) {
            var caps = Capabilities.INSTANCE;
            String renderer = caps.rendererName;
            //Integrated GPUs share system RAM: Intel UHD/Iris (Arc is dedicated), AMD APUs ("Radeon(TM) Graphics",
            // "Radeon 780M Graphics", "Vega 8 Graphics"; dedicated cards are "Radeon RX ..." / "Radeon Pro ...")
            integrated = (caps.isIntel && !renderer.contains("arc"))
                    || (caps.isAmdVendor && renderer.contains("graphics") && !renderer.contains(" rx ") && !renderer.contains(" pro "))
                    || (!caps.isIntel && !caps.isAmdVendor && !caps.isNvidia);//Unknown vendors (Qualcomm, ARM, ...): assume shared memory
            long total = caps.canQueryGpuMemory ? caps.totalDedicatedMemory : -1;
            if (total > 0) {
                if (total <= 4608 * MB) {
                    tier = Tier.LOW;
                } else if (total <= 6656 * MB) {
                    tier = Tier.MID;
                } else if (total <= 8704 * MB) {
                    tier = Tier.STANDARD;
                } else {
                    tier = Tier.HIGH;
                }
                if (integrated && tier.ordinal() > Tier.MID.ordinal()) {
                    tier = Tier.MID;//Large UMA carve-outs are still system RAM bandwidth
                }
            } else if (integrated) {
                tier = Tier.LOW;
            } else if (caps.isIntel) {
                tier = Tier.STANDARD;//Intel Arc without a memory query: 8-16GB cards
            } else {
                tier = Tier.MID;//Dedicated GPU whose driver does not report memory
            }
            Logger.info("VRAM tier " + tier + (integrated ? " (integrated GPU)" : "") + ": "
                    + (total > 0 ? (total / MB) + "MB" + (caps.totalMemoryIsEstimate ? " estimated" : "") : "memory not reported")
                    + ", renderer '" + renderer + "'");
        }
        return tier;
    }

    public static boolean isIntegrated() {
        tier();
        return integrated;
    }

    public static boolean isLowVram() {
        var t = tier();
        return t == Tier.LOW || t == Tier.MID;
    }

    /** Automatic geometry buffer cap for this GPU, Long.MAX_VALUE when the previous sizing applies. */
    public static long autoGeometryCap() {
        return switch (tier()) {
            case LOW -> 640 * MB;
            case MID -> GB;
            case STANDARD -> 1536 * MB;
            default -> Long.MAX_VALUE;
        };
    }

    /** The largest geometry buffer the renderer can address (single shader storage binding, 32-bit offsets). */
    public static long addressableGeometryBytes() {
        long ssbo = Math.max(1, Capabilities.INSTANCE.ssboMaxSize);
        long max = Math.min((1L << (64 - Long.numberOfLeadingZeros(ssbo - 1))) << 1, 1L << 32) - MB;
        if (Capabilities.INSTANCE.isAmdVendor) {
            //AMD: never past the driver's max shader storage block (2047MB on RDNA3 / Adrenalin 26.x). The whole buffer is
            // one SSBO binding and reading/writing past the reported block size is undefined; a 3GB budget did exactly that
            max = Math.min(max, Math.min(2 * GB, ssbo) & ~(MB - 1));
        }
        return max;
    }

    /**
     * Largest LOD memory budget that may be selected: what the renderer can address, and when the GPU's memory is known,
     * its total minus headroom for textures, framebuffers and shaders (1GB on smaller cards, 1.5GB otherwise).
     */
    public static long maxBudgetBytes() {
        long max = addressableGeometryBytes();
        var caps = Capabilities.INSTANCE;
        if (caps.canQueryGpuMemory && caps.totalDedicatedMemory > 0) {
            long headroom = isLowVram() ? GB : 1536 * MB;
            max = Math.min(max, caps.totalDedicatedMemory - headroom);
        } else {
            max = Math.min(max, isIntegrated() ? GB : 2 * GB);//Unknown memory: stay where the old fallback sizing was
        }
        return Math.max(384 * MB, max);
    }

    /** Budget slider steps (MB, 0 = auto) this GPU may select. */
    public static int[] selectableBudgetStepsMb() {
        long max = maxBudgetBytes();
        return Arrays.stream(BUDGET_STEPS_MB).filter(mb -> mb == 0 || mb * MB <= max).toArray();
    }

    /** User-chosen LOD memory budget in bytes (clamped to what this GPU allows), or -1 for automatic. */
    public static long configuredGeometryBudget() {
        int mb = VoxyConfig.CONFIG.lodMemoryBudgetMb;
        return mb > 0 ? Math.min(Math.max(256L, mb) * MB, maxBudgetBytes()) : -1;
    }

    /**
     * Section slots for a geometry buffer of this size. Section metadata (32B), section visibility (4B) and the slot
     * bitset scale with it; 1 slot per 2KB of geometry is well above the average non-empty section size.
     */
    public static int maxSectionCount(long geometryCapacity) {
        long wanted = Long.highestOneBit(Math.max(1, geometryCapacity / 2048));
        return (int) Math.max(1L << 17, Math.min(1L << 20, wanted));
    }

    public static long uploadStreamBytes() {
        return isLowVram() ? 1L << 25 : 1L << 26;//32MB : 64MB
    }

    public static long downloadStreamBytes() {
        return isLowVram() ? 1L << 24 : 1L << 25;//16MB : 32MB
    }

    /** Initial model atlas rows (256 models each); the atlas grows as models bake. */
    public static int initialAtlasRows() {
        return isLowVram() ? 8 : 16;
    }
}
