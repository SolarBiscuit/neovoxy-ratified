package me.cortex.voxy.client.diag;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.world.level.levelgen.Heightmap;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * {@code /voxy debug suite}: automated handoff capture at the current x/z. For each height it teleports there, waits
 * for LOD streaming, takes screenshots with the handoff off and on in every diagnostic view (GUI hidden), runs a
 * handoff scan, checks the reconstructed vanilla depth at the screen centre against a ray cast, and records F3
 * throughout; afterwards every setting, the view and the position are restored.
 */
public final class DiagSuite {
    private record Step(String name, Runnable action, int waitTicks, BooleanSupplier until, int timeoutTicks) {
    }

    private static final ArrayDeque<Step> steps = new ArrayDeque<>();
    private static Step current;
    private static int waited;
    private static boolean scanDone;
    private static String folder;
    private static final List<String> log = new ArrayList<>();
    // restored at the end
    private static double startX, startY, startZ;
    private static float startYaw, startPitch;
    private static boolean startFade, startHideGui;
    private static int startView;

    private DiagSuite() {
    }

    public static boolean running() {
        return current != null || !steps.isEmpty();
    }

    public static void start(int settleSeconds) {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        if (player == null || mc.level == null) return;
        if (DiagTicker.busy()) {
            HandoffDiagnostics.say("suite or a bench is already running (/voxy debug suite stop)");
            return;
        }
        DiagTicker.ensureRegistered();
        int settle = Math.max(2, settleSeconds) * 20;
        startX = player.getX();
        startY = player.getY();
        startZ = player.getZ();
        startYaw = player.getYRot();
        startPitch = player.getXRot();
        startFade = VoxyConfig.CONFIG.enableLodBoundaryFade;
        startHideGui = mc.options.hideGui;
        startView = DiagState.view;
        folder = "voxy-diag/suite-" + DiagState.stamp();
        new File(mc.gameDirectory, "screenshots/" + folder).mkdirs();
        log.clear();

        int ground = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, (int) Math.floor(startX), (int) Math.floor(startZ));
        int top = mc.level.getMaxBuildHeight() - 2;
        List<Integer> heights = new ArrayList<>();
        for (int h : new int[]{ground + 24, 111, 159, 246}) {
            h = Math.max(ground + 8, Math.min(top, h));
            if (!heights.contains(h)) heights.add(h);
        }
        log.add(String.format(Locale.ROOT, "suite at %.1f %.1f, ground %d, heights %s, settle %d s, render distance %d, falloff %d, coarsening %d",
                startX, startZ, ground, heights, settle / 20, mc.options.getEffectiveRenderDistance(),
                VoxyConfig.CONFIG.lodDistanceFalloff, VoxyConfig.CONFIG.hiddenLodCoarsening));

        add("record", () -> DiagRecorder.start("suite"), 1);
        add("hide gui", () -> mc.options.hideGui = true, 1);
        for (int h : heights) {
            String p = "y" + h;
            add("tp " + h, () -> teleport(startX, h, startZ), settle);
            add(p + " fade off", () -> setFade(false), 20);
            add(p + " shot", () -> shot(p + "_fadeoff_normal"), 2);
            add(p + " fade on", () -> setFade(true), 80);
            add(p + " shot", () -> shot(p + "_fadeon_normal"), 2);
            add(p + " depth check", () -> DepthCheck.request(p, log::add), 4);
            for (int v : new int[]{DiagState.VIEW_LOD, DiagState.VIEW_LIGHT, DiagState.VIEW_FULLBRIGHT}) {
                add(p + " view " + v, () -> DiagState.view = v, 8);
                add(p + " shot", () -> shot(p + "_fadeon_" + DiagState.VIEW_NAMES[v]), 2);
            }
            add(p + " view guard", () -> setView(DiagState.VIEW_GUARD), 60);
            add(p + " shot", () -> shot(p + "_fadeon_guard"), 2);
            add(p + " view normal", () -> setView(DiagState.VIEW_NORMAL), 40);
            steps.add(new Step(p + " scan", () -> {
                scanDone = false;
                var rs = renderSystem();
                if (rs == null) {
                    scanDone = true;
                    return;
                }
                HandoffDiagnostics.scan(rs, 4, p, summary -> {
                    log.add(p + " scan: " + (summary == null ? "failed" : summary.getFileName()));
                    scanDone = true;
                });
            }, 0, () -> scanDone, 600));
        }
        add("restore", DiagSuite::restore, 1);
        HandoffDiagnostics.say("suite started: " + heights.size() + " heights, about "
                + (heights.size() * (settle + 240) / 20) + " s. Don't move; /voxy debug suite stop to abort.");
    }

    public static void stop() {
        if (!running()) return;
        steps.clear();
        current = null;
        restore();
    }

    static void onTick() {
        if (current == null) {
            current = steps.poll();
            if (current == null) return;
            waited = 0;
            try {
                current.action.run();
            } catch (Throwable t) {
                Logger.error("Voxy diag suite step '" + current.name + "' failed", t);
                log.add("step " + current.name + " failed: " + t);
            }
            return;
        }
        waited++;
        boolean done = current.until == null ? waited >= current.waitTicks
                : (current.until.getAsBoolean() || waited >= current.timeoutTicks);
        if (done) {
            if (current.until != null && !current.until.getAsBoolean()) log.add("step " + current.name + " timed out");
            current = null;
        }
    }

    private static void add(String name, Runnable action, int waitTicks) {
        steps.add(new Step(name, action, waitTicks, null, 0));
    }

    private static VoxyRenderSystem renderSystem() {
        var wr = Minecraft.getInstance().levelRenderer;
        return wr == null ? null : ((IGetVoxyRenderSystem) wr).voxy$getRenderSystem();
    }

    private static void teleport(double x, double y, double z) {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        if (player == null) return;
        if (player.getAbilities().mayfly) {
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
        }
        player.connection.sendCommand(String.format(Locale.ROOT, "tp @s %.2f %.2f %.2f %.1f %.1f", x, y, z, startYaw, startPitch));
        log.add(String.format(Locale.ROOT, "tp to y %.0f", y));
    }

    private static void setFade(boolean on) {
        VoxyConfig.CONFIG.enableLodBoundaryFade = on;
    }

    private static void setView(int view) {
        boolean rebuild = (view == DiagState.VIEW_GUARD) != (DiagState.view == DiagState.VIEW_GUARD);
        DiagState.view = view;
        var rs = renderSystem();
        if (rebuild && rs != null) rs.rebuildShaderPipeline();
    }

    private static void shot(String name) {
        var mc = Minecraft.getInstance();
        String file = folder + "/" + name + ".png";
        Screenshot.grab(mc.gameDirectory, file, mc.getMainRenderTarget(), message -> {
        });
        var player = mc.player;
        log.add(String.format(Locale.ROOT, "%s (camera y %.1f)", file, player == null ? 0.0 : player.getEyeY()));
    }

    private static void restore() {
        var mc = Minecraft.getInstance();
        setView(startView);
        setFade(startFade);
        mc.options.hideGui = startHideGui;
        if (mc.player != null) teleport(startX, startY, startZ);
        Path record = DiagRecorder.stop();
        if (record != null) log.add("record: " + record.getFileName());
        Path summary = DiagState.logDir().resolve("suite-" + folder.substring(folder.indexOf("suite-") + 6) + ".txt");
        try {
            Files.write(summary, log, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.error("Could not write " + summary, e);
        }
        HandoffDiagnostics.say("suite finished: screenshots/" + folder + ", logs/voxy-diag/" + summary.getFileName());
    }
}
