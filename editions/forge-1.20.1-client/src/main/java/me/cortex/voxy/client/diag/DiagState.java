package me.cortex.voxy.client.diag;

import net.minecraft.client.Minecraft;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Shared state of the vanilla-to-LOD handoff diagnostics (/voxy debug view|probe|handoffscan|record|suite).
 * Nothing here is saved; everything resets on restart.
 */
public final class DiagState {
    public static final int VIEW_NORMAL = 0;
    public static final int VIEW_LOD = 1;
    public static final int VIEW_LIGHT = 2;
    public static final int VIEW_GUARD = 3;
    public static final int VIEW_FULLBRIGHT = 4;
    public static final String[] VIEW_NAMES = {"normal", "lod", "light", "guard", "fullbright"};

    /** Written into the scene uniform (voxyDebug.y) every frame; the guard view is compiled into ssao.comp. */
    public static volatile int view = VIEW_NORMAL;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private DiagState() {
    }

    public static int viewByName(String name) {
        for (int i = 0; i < VIEW_NAMES.length; i++) {
            if (VIEW_NAMES[i].equals(name)) return i;
        }
        return -1;
    }

    /** {@code <game dir>/logs/voxy-diag}, created on demand. */
    public static Path logDir() {
        Path dir = Minecraft.getInstance().gameDirectory.toPath().resolve("logs").resolve("voxy-diag");
        try {
            Files.createDirectories(dir);
        } catch (Exception ignored) {
        }
        return dir;
    }

    public static String stamp() {
        return LocalDateTime.now().format(STAMP);
    }
}
