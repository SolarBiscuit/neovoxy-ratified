package me.cortex.voxy.client.diag;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.CullingDebug;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import java.io.BufferedWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code /voxy debug hizbench [cycles]}: A/B of the HiZ window-depth fix at the current view. Each cycle runs both
 * modes (order alternates per cycle): switch + 2 s warm-up, 5 s still, 4 s 360° yaw sweep. Samples fps, Voxy GPU time
 * and the traversal/draw counters every tick, takes matching screenshots of both modes (still, and half-way through
 * the sweep) so over-culling shows up as a pixel difference, then restores everything. Results in logs/voxy-diag.
 */
public final class HizBench {
    private static final int WARM_TICKS = 40;
    private static final int STILL_TICKS = 100;
    private static final int SWEEP_TICKS = 80;
    private static final float SWEEP_DEGREES_PER_TICK = 360.0f / SWEEP_TICKS;

    private enum Phase {WARM, STILL, SWEEP}

    private record Sample(int cycle, boolean fix, Phase phase, int fps, float gpuMs, long quads, long visible,
                          long rendered, long traversed) {
    }

    private static boolean running;
    private static int cycles;
    private static int cycle;
    private static int slot;//0 or 1 within the cycle
    private static Phase phase;
    private static int tick;
    private static final List<Sample> samples = new ArrayList<>();
    private static String stamp;
    private static String folder;
    // restored at the end
    private static float startYaw, startPitch;
    private static boolean startFix, startStats, startHideGui, startGpuTiming, startReuseOff;

    private HizBench() {
    }

    public static boolean running() {
        return running;
    }

    public static void start(int cycleCount) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || renderSystem() == null) {
            HandoffDiagnostics.say("hizbench: no active Voxy renderer");
            return;
        }
        if (DiagTicker.busy()) {
            HandoffDiagnostics.say("hizbench: already running (or the suite is), /voxy debug hizbench stop");
            return;
        }
        DiagTicker.ensureRegistered();
        cycles = cycleCount;
        cycle = 0;
        slot = 0;
        samples.clear();
        stamp = DiagState.stamp();
        folder = "voxy-diag/hizbench-" + stamp;
        new File(mc.gameDirectory, "screenshots/" + folder).mkdirs();
        startYaw = mc.player.getYRot();
        startPitch = mc.player.getXRot();
        startFix = CullingDebug.hizWindowDepth;
        startStats = RenderStatistics.enabled;
        startGpuTiming = GPUTiming.INSTANCE.isEnabled();
        startReuseOff = CullingDebug.disableCullingReuse;
        //Measure real culling and rendering every frame, not reused frames
        CullingDebug.disableCullingReuse = true;
        me.cortex.voxy.client.core.AbstractRenderPipeline.imageReuseSuspended = true;
        me.cortex.voxy.client.core.rendering.LodFrameShaping.suspended = true;//every frame a real LOD render
        startHideGui = mc.options.hideGui;
        RenderStatistics.enabled = true;//compiled in; the first mode switch rebuilds the shader pipeline
        GPUTiming.INSTANCE.setEnabled(true);
        running = true;
        beginSlot();
        HandoffDiagnostics.say("hizbench started: " + cycles + " cycles, about " + (cycles * 2 * (WARM_TICKS + STILL_TICKS + SWEEP_TICKS) / 20)
                + " s. Don't touch the mouse; /voxy debug hizbench stop to abort.");
    }

    public static void stop() {
        if (!running) return;
        finish(true);
    }

    private static boolean currentFix() {
        //alternate the order per cycle so warm-up/streaming drift does not favour one mode
        return (slot == 0) == (cycle % 2 == 1);
    }

    private static void beginSlot() {
        var mc = Minecraft.getInstance();
        mc.player.setYRot(startYaw);
        mc.player.yRotO = startYaw;
        mc.player.setXRot(startPitch);
        mc.player.xRotO = startPitch;
        CullingDebug.hizWindowDepth = currentFix();
        var rs = renderSystem();
        if (rs != null) rs.rebuildShaderPipeline();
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
                }
            }
            case STILL -> {
                sample(Phase.STILL);
                if (tick == STILL_TICKS - 2) mc.options.hideGui = true;
                if (tick == STILL_TICKS) {
                    shot("still");
                } else if (tick > STILL_TICKS) {
                    mc.options.hideGui = startHideGui;
                    phase = Phase.SWEEP;
                    tick = 0;
                }
            }
            case SWEEP -> {
                sample(Phase.SWEEP);
                float yaw = mc.player.getYRot();
                mc.player.yRotO = yaw;
                mc.player.setYRot(yaw + SWEEP_DEGREES_PER_TICK);
                if (tick == SWEEP_TICKS / 2 - 1) mc.options.hideGui = true;
                if (tick == SWEEP_TICKS / 2) shot("sweep");
                if (tick == SWEEP_TICKS / 2 + 1) mc.options.hideGui = startHideGui;
                if (tick >= SWEEP_TICKS) {
                    if (++slot > 1) {
                        slot = 0;
                        cycle++;
                    }
                    if (cycle >= cycles) {
                        finish(false);
                    } else {
                        beginSlot();
                    }
                }
            }
        }
    }

    private static void sample(Phase p) {
        var mc = Minecraft.getInstance();
        samples.add(new Sample(cycle, CullingDebug.hizWindowDepth, p, mc.getFps(), GPUTiming.INSTANCE.lastTotalMs,
                sum(RenderStatistics.quadCount), sum(RenderStatistics.visibleSections),
                sum(RenderStatistics.hierarchicalRenderSections), sum(RenderStatistics.hierarchicalTraversalCounts)));
    }

    private static long sum(int[] values) {
        long total = 0;
        for (int v : values) total += v;
        return total;
    }

    private static void shot(String what) {
        if (cycle != 0) return;//one matched pair per view is enough
        var mc = Minecraft.getInstance();
        Screenshot.grab(mc.gameDirectory, folder + "/" + what + "_" + (CullingDebug.hizWindowDepth ? "hizfix" : "normal") + ".png",
                mc.getMainRenderTarget(), message -> {
                });
    }

    private static void finish(boolean aborted) {
        running = false;
        var mc = Minecraft.getInstance();
        mc.options.hideGui = startHideGui;
        if (mc.player != null) {
            mc.player.setYRot(startYaw);
            mc.player.yRotO = startYaw;
            mc.player.setXRot(startPitch);
            mc.player.xRotO = startPitch;
        }
        CullingDebug.hizWindowDepth = startFix;
        CullingDebug.disableCullingReuse = startReuseOff;
        me.cortex.voxy.client.core.AbstractRenderPipeline.imageReuseSuspended = false;
        me.cortex.voxy.client.core.rendering.LodFrameShaping.suspended = false;
        RenderStatistics.enabled = startStats;
        GPUTiming.INSTANCE.setEnabled(startGpuTiming);
        var rs = renderSystem();
        if (rs != null) rs.rebuildShaderPipeline();

        Path dir = DiagState.logDir();
        Path csv = dir.resolve("hizbench-" + stamp + ".csv");
        Path summary = dir.resolve("hizbench-" + stamp + ".txt");
        List<String> lines = new ArrayList<>();
        var cam = mc.gameRenderer.getMainCamera().getPosition();
        lines.add(String.format(Locale.ROOT, "hizbench at %.1f %.1f %.1f yaw %.1f pitch %.1f, %d cycles%s, render distance %d",
                cam.x, cam.y, cam.z, startYaw, startPitch, cycles, aborted ? " (ABORTED)" : "", mc.options.getEffectiveRenderDistance()));
        lines.add("mode    phase  n    fps     gpuMs   quads       visibleSec  renderSec  traversed");
        for (Phase p : new Phase[]{Phase.STILL, Phase.SWEEP}) {
            double[] normal = means(false, p);
            double[] fix = means(true, p);
            lines.add(row("normal", p, normal));
            lines.add(row("hizfix", p, fix));
            lines.add(String.format(Locale.ROOT, "delta   %-6s      %+6.1f%%  %+6.1f%%  %+6.1f%%     %+6.1f%%     %+6.1f%%    %+6.1f%%",
                    p.name().toLowerCase(Locale.ROOT), pct(normal[1], fix[1]), pct(normal[2], fix[2]), pct(normal[3], fix[3]),
                    pct(normal[4], fix[4]), pct(normal[5], fix[5]), pct(normal[6], fix[6])));
        }
        lines.add("screenshots: screenshots/" + folder + " (still_* and sweep_*, cycle 1)");
        try (BufferedWriter out = Files.newBufferedWriter(csv, StandardCharsets.UTF_8)) {
            out.write("cycle,mode,phase,fps,gpuMs,quads,visibleSections,renderSections,traversed");
            out.newLine();
            for (Sample s : samples) {
                out.write(String.format(Locale.ROOT, "%d,%s,%s,%d,%.3f,%d,%d,%d,%d", s.cycle, s.fix ? "hizfix" : "normal",
                        s.phase.name().toLowerCase(Locale.ROOT), s.fps, s.gpuMs, s.quads, s.visible, s.rendered, s.traversed));
                out.newLine();
            }
            Files.write(summary, lines, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.error("Could not write hizbench results", e);
        }
        for (String line : lines) Logger.info(line);
        HandoffDiagnostics.say("hizbench finished: logs/voxy-diag/" + summary.getFileName());
        for (int i = 2; i < lines.size() - 1; i += 3) HandoffDiagnostics.say(lines.get(i + 2));
    }

    private static String row(String mode, Phase p, double[] m) {
        return String.format(Locale.ROOT, "%-7s %-6s %-4d %-7.1f %-7.3f %-11.0f %-11.0f %-10.0f %.0f", mode,
                p.name().toLowerCase(Locale.ROOT), (int) m[0], m[1], m[2], m[3], m[4], m[5], m[6]);
    }

    /** n, fps, gpuMs, quads, visible, rendered, traversed (GPU time only over samples that had one). */
    private static double[] means(boolean fix, Phase p) {
        double[] m = new double[7];
        int gpuN = 0;
        for (Sample s : samples) {
            if (s.fix != fix || s.phase != p) continue;
            m[0]++;
            m[1] += s.fps;
            if (s.gpuMs >= 0) {
                m[2] += s.gpuMs;
                gpuN++;
            }
            m[3] += s.quads;
            m[4] += s.visible;
            m[5] += s.rendered;
            m[6] += s.traversed;
        }
        if (m[0] > 0) {
            m[1] /= m[0];
            m[3] /= m[0];
            m[4] /= m[0];
            m[5] /= m[0];
            m[6] /= m[0];
        }
        m[2] = gpuN > 0 ? m[2] / gpuN : -1;
        return m;
    }

    private static double pct(double base, double value) {
        return base == 0 ? 0 : (value - base) / base * 100.0;
    }

    private static VoxyRenderSystem renderSystem() {
        var wr = Minecraft.getInstance().levelRenderer;
        return wr == null ? null : ((IGetVoxyRenderSystem) wr).voxy$getRenderSystem();
    }
}
