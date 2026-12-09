package me.cortex.voxy.client.diag;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import static org.lwjgl.opengl.GL11C.GL_NO_ERROR;
import static org.lwjgl.opengl.GL11C.glGetError;

/**
 * /voxy debug glerrors: counts OpenGL errors raised inside NeoVoxy's own passes (the LOD frame and the water blend)
 * and, separately, errors other renderers left pending when NeoVoxy started, and reports both once a second. While
 * it is on, pending errors are drained on entry so they are not blamed on NeoVoxy (other mods' own glGetError checks
 * then miss them). Render thread only; nothing is saved.
 */
public final class GlErrorCounter {
    private static boolean enabled;
    private static int voxyErrors, otherErrors, firstVoxyError;
    private static String firstVoxyPass = "";
    private static long windowStart;

    private GlErrorCounter() {
    }

    public static void toggle() {
        enabled = !enabled;
        voxyErrors = 0;
        otherErrors = 0;
        firstVoxyError = 0;
        windowStart = System.nanoTime();
        say(enabled ? "Voxy GL error counter on: errors from NeoVoxy's passes vs errors pending from other renderers, once a second"
                : "Voxy GL error counter off");
    }

    /** Before a NeoVoxy pass: pending errors belong to whoever ran before. */
    public static void enter() {
        if (!enabled) return;
        otherErrors += drain(null);
    }

    /** After a NeoVoxy pass: anything pending now was raised inside it. */
    public static void exit(String pass) {
        if (!enabled) return;
        voxyErrors += drain(pass);
        long now = System.nanoTime();
        if (now - windowStart >= 1_000_000_000L) {
            say(String.format("GL errors last second: NeoVoxy %d%s, pending from others %d", voxyErrors,
                    voxyErrors > 0 ? String.format(" (first: 0x%x in %s)", firstVoxyError, firstVoxyPass) : "",
                    otherErrors));
            voxyErrors = 0;
            otherErrors = 0;
            firstVoxyError = 0;
            windowStart = now;
        }
    }

    private static int drain(String pass) {
        int count = 0;
        for (int error = glGetError(); error != GL_NO_ERROR && count < 64; error = glGetError()) {
            if (pass != null && firstVoxyError == 0) {
                firstVoxyError = error;
                firstVoxyPass = pass;
            }
            count++;
        }
        return count;
    }

    private static void say(String text) {
        var gui = Minecraft.getInstance().gui;
        if (gui != null) gui.getChat().addMessage(Component.literal(text));
    }
}
