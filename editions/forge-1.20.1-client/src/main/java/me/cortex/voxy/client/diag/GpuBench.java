package me.cortex.voxy.client.diag;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.CullingDebug;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code /voxy debug gpubench [cycles]}: Voxy GPU cost at the current view for the current LOD quality and the coarser
 * quality steps (render quality = subdivision size: a node is refined while it covers more than size² pixels). Each
 * variant: 3 s warm-up (culling reuse off so the new detail is selected), 4 s still, 4 s 360° yaw sweep. Logs fps,
 * Voxy GPU time per frame and per second (GPU duty), quads and sections, plus the quad census; restores everything.
 */
public final class GpuBench {
    private static final float[] PROBE_SIZES = {123, 256, 512};
    private static final int WARM_TICKS = 60;
    private static final int STILL_TICKS = 80;
    private static final int SWEEP_TICKS = 80;
    private static final float SWEEP_DEGREES_PER_TICK = 360.0f / SWEEP_TICKS;

    private enum Phase {WARM, STILL, SWEEP}

    //gpuMs and passMs: means over every frame since the previous sample (not the last frame: with LOD reprojection the
    // frames differ in cost); lodPct: share of those frames that drew LODs (the rest reprojected the last image)
    private record Sample(int cycle, int variant, Phase phase, int fps, float gpuMs, long quads, long visible, long rendered,
                          java.util.Map<String, Float> passMs, float lodPct) {
    }

    private static boolean running;
    private static float[] variants;
    private static int cycles, cycle, slot;
    private static Phase phase;
    private static int tick;
    private static final List<Sample> samples = new ArrayList<>();
    private static String stamp;
    private static float startYaw, startPitch, startSize;
    private static boolean startStats, startReuseOff, startGpuTiming;

    private GpuBench() {
    }

    public static boolean running() {
        return running;
    }

    public static void start(int cycleCount) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || renderSystem() == null) {
            HandoffDiagnostics.say("gpubench: no active Voxy renderer");
            return;
        }
        if (DiagTicker.busy()) {
            HandoffDiagnostics.say("gpubench: another bench is running (/voxy debug gpubench stop)");
            return;
        }
        DiagTicker.ensureRegistered();
        startSize = VoxyConfig.CONFIG.subDivisionSize;
        List<Float> list = new ArrayList<>();
        list.add(startSize);
        for (float size : PROBE_SIZES) {
            if (Math.abs(size - startSize) > 0.5f) list.add(size);
        }
        variants = new float[list.size()];
        for (int i = 0; i < variants.length; i++) variants[i] = list.get(i);
        cycles = cycleCount;
        cycle = 0;
        slot = 0;
        samples.clear();
        stamp = DiagState.stamp();
        startYaw = mc.player.getYRot();
        startPitch = mc.player.getXRot();
        startStats = RenderStatistics.enabled;
        startReuseOff = CullingDebug.disableCullingReuse;
        startGpuTiming = GPUTiming.INSTANCE.isEnabled();
        //Measure real rendering every frame: reused frames would make every quality look free while standing still
        me.cortex.voxy.client.core.AbstractRenderPipeline.imageReuseSuspended = true;
        me.cortex.voxy.client.core.rendering.LodGpuBudget.suspended = true;//the bench sets the precision itself
        if (!RenderStatistics.enabled) {
            RenderStatistics.enabled = true;//compiled into traversal/cmdgen
            renderSystem().rebuildShaderPipeline();
        }
        GPUTiming.INSTANCE.setEnabled(true);
        running = true;
        beginSlot();
        HandoffDiagnostics.say("gpubench started: " + variants.length + " quality steps x " + cycles + " cycles, about "
                + (cycles * variants.length * (WARM_TICKS + STILL_TICKS + SWEEP_TICKS) / 20) + " s. Don't touch the mouse; /voxy debug gpubench stop to abort.");
    }

    public static void stop() {
        if (running) finish(true);
    }

    private static int currentVariant() {
        //Odd cycles run the variants backwards so streaming drift does not favour one of them
        return cycle % 2 == 0 ? slot : variants.length - 1 - slot;
    }

    private static void beginSlot() {
        var mc = Minecraft.getInstance();
        mc.player.setYRot(startYaw);
        mc.player.yRotO = startYaw;
        mc.player.setXRot(startPitch);
        mc.player.xRotO = startPitch;
        VoxyConfig.CONFIG.subDivisionSize = variants[currentVariant()];
        CullingDebug.disableCullingReuse = true;//let the traversal pick the new detail while warming up
        phase = Phase.WARM;
        tick = 0;
    }

    static void onTick() {
        if (!running) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null) {
            finish(true);
            return;
        }
        tick++;
        switch (phase) {
            case WARM -> {
                if (tick >= WARM_TICKS) {
                    phase = Phase.STILL;
                    tick = 0;
                    GPUTiming.INSTANCE.drainAccumulated();//the first still sample covers still frames only
                }
            }
            case STILL -> {
                sample(Phase.STILL);
                if (tick >= STILL_TICKS) {
                    phase = Phase.SWEEP;
                    tick = 0;
                }
            }
            case SWEEP -> {
                sample(Phase.SWEEP);
                float yaw = mc.player.getYRot();
                mc.player.yRotO = yaw;
                mc.player.setYRot(yaw + SWEEP_DEGREES_PER_TICK);
                if (tick >= SWEEP_TICKS) {
                    if (++slot >= variants.length) {
                        slot = 0;
                        cycle++;
                    }
                    if (cycle >= cycles) finish(false);
                    else beginSlot();
                }
            }
        }
    }

    private static void sample(Phase p) {
        var acc = GPUTiming.INSTANCE.drainAccumulated();
        samples.add(new Sample(cycle, currentVariant(), p, Minecraft.getInstance().getFps(), acc.meanTotalMs(),
                sum(RenderStatistics.quadCount), sum(RenderStatistics.visibleSections), sum(RenderStatistics.hierarchicalRenderSections),
                acc.meanPassMs(), acc.frames() == 0 ? -1.0f : 100.0f * acc.lodFrames() / acc.frames()));
    }

    private static long sum(int[] values) {
        long total = 0;
        for (int v : values) total += v;
        return total;
    }

    private static void finish(boolean aborted) {
        running = false;
        var mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.setYRot(startYaw);
            mc.player.yRotO = startYaw;
            mc.player.setXRot(startPitch);
            mc.player.xRotO = startPitch;
        }
        VoxyConfig.CONFIG.subDivisionSize = startSize;
        CullingDebug.disableCullingReuse = startReuseOff;
        me.cortex.voxy.client.core.AbstractRenderPipeline.imageReuseSuspended = false;
        me.cortex.voxy.client.core.rendering.LodGpuBudget.suspended = false;
        GPUTiming.INSTANCE.setEnabled(startGpuTiming);
        if (RenderStatistics.enabled != startStats) {
            RenderStatistics.enabled = startStats;
            var rs = renderSystem();
            if (rs != null) rs.rebuildShaderPipeline();
        }

        Path dir = DiagState.logDir();
        Path csv = dir.resolve("gpubench-" + stamp + ".csv");
        Path summary = dir.resolve("gpubench-" + stamp + ".txt");
        List<String> lines = new ArrayList<>();
        var cam = mc.gameRenderer.getMainCamera().getPosition();
        var window = mc.getWindow();
        lines.add(String.format(Locale.ROOT, "gpubench at %.1f %.1f %.1f yaw %.1f pitch %.1f, %d cycles%s, %dx%d, render distance %d, LOD distance %d blocks, falloff %.2f, current quality size %.0f",
                cam.x, cam.y, cam.z, startYaw, startPitch, cycles, aborted ? " (ABORTED)" : "", window.getWidth(), window.getHeight(),
                mc.options.getEffectiveRenderDistance(), VoxyConfig.CONFIG.getLodRenderDistanceBlocks(), VoxyConfig.CONFIG.getLodFalloffLevels(), startSize));
        lines.add(String.format(Locale.ROOT, "LOD refresh %s, SSAO %s, GPU budget %s",
                VoxyConfig.CONFIG.lodRefreshRate <= 0 ? "every frame" : VoxyConfig.CONFIG.lodRefreshRate + " Hz"
                        + (me.cortex.voxy.client.core.rendering.LodFrameShaping.refreshEngaged() ? " (engaged)" : " (not engaged: FPS too close to it)"),
                VoxyConfig.CONFIG.getSSAOMode().name().toLowerCase(Locale.ROOT),
                VoxyConfig.CONFIG.lodGpuBudgetMs <= 0 ? "off" : String.format(Locale.ROOT, "%.0f ms (paused)", VoxyConfig.CONFIG.lodGpuBudgetMs)));
        lines.add("voxyGpuMs and the pass breakdown are means over every frame; lodFrames = share of frames that drew LODs (the rest reprojected the last LOD image)");
        lines.add("quality phase  n    fps     voxyGpuMs  gpuDuty  lodFrames  quads        visibleSec  renderSec");
        for (Phase p : new Phase[]{Phase.STILL, Phase.SWEEP}) {
            double[] base = means(0, p);
            for (int v = 0; v < variants.length; v++) {
                double[] m = means(v, p);
                lines.add(String.format(Locale.ROOT, "%-7.0f %-6s %-4d %-7.1f %-10.3f %-8s %-10s %-12.0f %-11.0f %.0f%s", variants[v],
                        p.name().toLowerCase(Locale.ROOT), (int) m[0], m[1], m[2],
                        m[2] < 0 ? "-" : String.format(Locale.ROOT, "%.1f%%", m[2] * m[1] / 10.0),
                        m[6] < 0 ? "-" : String.format(Locale.ROOT, "%.0f%%", m[6]), m[3], m[4], m[5],
                        v == 0 ? "  (current)" : String.format(Locale.ROOT, "  (gpu %+.0f%%, quads %+.0f%%)", pct(base[2], m[2]), pct(base[3], m[3]))));
            }
        }
        //Per pass GPU ms at each quality (mean over the samples). Passes: pre state save, CB chunk-bound mask and pipeline
        // start, ST clears + stencil/depth setup, RO opaque draw, I streaming/cleaner/HiZ/traversal, PR prep, OT occlusion
        // boxes, CG command generation, TS translucent sort, TP newly visible sections, ao SSAO, RT translucent draw,
        // FC final composite, post uploads and model baking
        lines.add("pass breakdown (ms per frame): pre CB ST RO I PR OT CG TS TP ao RT FC post");
        for (Phase p : new Phase[]{Phase.STILL, Phase.SWEEP}) {
            for (int v = 0; v < variants.length; v++) {
                lines.add(String.format(Locale.ROOT, "%-7.0f %-6s %s", variants[v], p.name().toLowerCase(Locale.ROOT), passBreakdown(v, p)));
            }
        }
        lines.add("quad census since last reset:");
        for (String line : QuadCensus.describe().split("\\R")) lines.add("  " + line);
        try (BufferedWriter out = Files.newBufferedWriter(csv, StandardCharsets.UTF_8)) {
            out.write("cycle,quality,phase,fps,voxyGpuMs,quads,visibleSections,renderSections,lodFramePct");
            out.newLine();
            for (Sample s : samples) {
                out.write(String.format(Locale.ROOT, "%d,%.0f,%s,%d,%.3f,%d,%d,%d,%.0f", s.cycle, variants[s.variant],
                        s.phase.name().toLowerCase(Locale.ROOT), s.fps, s.gpuMs, s.quads, s.visible, s.rendered, s.lodPct));
                out.newLine();
            }
            Files.write(summary, lines, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.error("Could not write gpubench results", e);
        }
        for (String line : lines) Logger.info(line);
        HandoffDiagnostics.say("gpubench finished: logs/voxy-diag/" + summary.getFileName());
    }

    /** n, fps, gpuMs (-1 if none), quads, visible, rendered, lodFrame% (-1 if none). */
    private static double[] means(int variant, Phase p) {
        double[] m = new double[7];
        int gpuN = 0;
        int lodN = 0;
        for (Sample s : samples) {
            if (s.variant != variant || s.phase != p) continue;
            m[0]++;
            m[1] += s.fps;
            if (s.gpuMs >= 0) {
                m[2] += s.gpuMs;
                gpuN++;
            }
            m[3] += s.quads;
            m[4] += s.visible;
            m[5] += s.rendered;
            if (s.lodPct >= 0) {
                m[6] += s.lodPct;
                lodN++;
            }
        }
        if (m[0] > 0) {
            m[1] /= m[0];
            m[3] /= m[0];
            m[4] /= m[0];
            m[5] /= m[0];
        }
        m[2] = gpuN > 0 ? m[2] / gpuN : -1;
        m[6] = lodN > 0 ? m[6] / lodN : -1;
        return m;
    }

    private static final String[] PASS_ORDER = {"pre", "CB", "ST", "RO", "I", "PR", "OT", "CG", "TS", "TP", "ao", "RT", "FC", "post"};

    private static String passBreakdown(int variant, Phase p) {
        double[] totals = new double[PASS_ORDER.length];
        int n = 0;
        for (Sample s : samples) {
            if (s.variant != variant || s.phase != p || s.passMs == null) continue;
            n++;
            for (int k = 0; k < PASS_ORDER.length; k++) {
                Float ms = s.passMs.get(PASS_ORDER[k]);
                if (ms != null) totals[k] += ms;
            }
        }
        if (n == 0) return "-";
        StringBuilder out = new StringBuilder();
        for (int k = 0; k < PASS_ORDER.length; k++) {
            if (k != 0) out.append(' ');
            out.append(PASS_ORDER[k]).append('=').append(String.format(Locale.ROOT, "%.3f", totals[k] / n));
        }
        return out.toString();
    }

    private static double pct(double base, double value) {
        return base <= 0 ? 0 : (value - base) / base * 100.0;
    }

    private static VoxyRenderSystem renderSystem() {
        var wr = Minecraft.getInstance().levelRenderer;
        return wr == null ? null : ((IGetVoxyRenderSystem) wr).voxy$getRenderSystem();
    }
}
