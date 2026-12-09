package me.cortex.voxy.client.diag;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** {@code /voxy debug record}: one CSV row per second with the F3 Voxy lines, frame rate and camera. */
public final class DiagRecorder {
    private static BufferedWriter out;
    private static Path file;
    private static int ticks;
    private static long startNanos;

    private DiagRecorder() {
    }

    public static boolean active() {
        return out != null;
    }

    public static Path start(String label) {
        stop();
        String safe = label == null || label.isEmpty() ? "" : "-" + label.replaceAll("[^A-Za-z0-9_.-]", "_");
        file = DiagState.logDir().resolve("record-" + DiagState.stamp() + safe + ".csv");
        try {
            out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
            out.write("seconds,fps,x,y,z,yaw,pitch,view,fadeActive,fadeStart,fadeEnd,ingestSections,ingestAirNoLight,ingestBlocksNoSky,voxyF3");
            out.newLine();
            startNanos = System.nanoTime();
            ticks = 0;
        } catch (Exception e) {
            Logger.error("Could not open " + file, e);
            out = null;
            file = null;
            return null;
        }
        DiagTicker.ensureRegistered();
        return file;
    }

    public static Path stop() {
        Path done = file;
        if (out != null) {
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
        out = null;
        file = null;
        return done;
    }

    static void onTick() {
        if (out == null || ++ticks % 20 != 0) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null) return;
        List<String> lines = new ArrayList<>();
        try {
            var instance = VoxyCommon.getInstance();
            if (instance != null) instance.addDebug(lines);
            var wr = mc.levelRenderer;
            var rs = wr == null ? null : ((IGetVoxyRenderSystem) wr).voxy$getRenderSystem();
            if (rs != null) rs.addDebugInfo(lines);
        } catch (Throwable t) {
            lines.add("debug lines failed: " + t);
        }
        StringBuilder f3 = new StringBuilder();
        for (String line : lines) {
            if (f3.length() > 0) f3.append(" | ");
            f3.append(ChatFormatting.stripFormatting(line));
        }
        var cam = mc.gameRenderer.getMainCamera();
        var band = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances();
        try {
            out.write(String.format(java.util.Locale.ROOT, "%.1f,%d,%.1f,%.1f,%.1f,%.1f,%.1f,%s,%b,%.0f,%.0f,%d,%d,%d,\"%s\"",
                    (System.nanoTime() - startNanos) / 1e9, mc.getFps(), cam.getPosition().x, cam.getPosition().y,
                    cam.getPosition().z, cam.getYRot(), cam.getXRot(), DiagState.VIEW_NAMES[DiagState.view],
                    band.enabled(), band.fadeStart(), band.fadeEnd(),
                    me.cortex.voxy.common.world.service.VoxelIngestService.DIAG_SECTIONS.get(),
                    me.cortex.voxy.common.world.service.VoxelIngestService.DIAG_AIR_NO_LIGHT.get(),
                    me.cortex.voxy.common.world.service.VoxelIngestService.DIAG_BLOCKS_NO_SKY.get(),
                    f3.toString().replace("\"", "'")));
            out.newLine();
            out.flush();
        } catch (Exception e) {
            Logger.error("Could not write " + file, e);
            stop();
        }
    }
}
