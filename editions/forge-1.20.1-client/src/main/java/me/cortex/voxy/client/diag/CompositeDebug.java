package me.cortex.voxy.client.diag;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.common.MinecraftForge;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL11C.GL_RGBA;
import static org.lwjgl.opengl.GL11C.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL11C.glReadPixels;
import static org.lwjgl.opengl.GL30C.GL_READ_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30C.GL_READ_FRAMEBUFFER_BINDING;
import static org.lwjgl.opengl.GL30C.glBindFramebuffer;

/**
 * Vanilla-to-LOD composite diagnostics (/voxy debug composite, /voxy debug handoff compare).
 * <ul>
 * <li>bias: overrides the handoff depth bias of both composites (blocks), to test whether vanilla water draws over LOD
 * water in the transition band.</li>
 * <li>view: tints the LOD refresh-rate composite (red rejected behind vanilla, yellow alpha &lt; 1, cyan depth off).</li>
 * <li>compare: renders the band fully vanilla, then fully LOD, and reports the mean colour of a box around the
 * crosshair in both, so the remaining colour difference between near and LOD water/terrain can be measured.</li>
 * </ul>
 * Nothing is saved.
 */
public final class CompositeDebug {
    private static final float DEFAULT_BIAS = 0.1f;
    private static final int BOX = 64;
    private static final int SETTLE_FRAMES = 4;

    /** Handoff depth bias override in blocks, negative = default. */
    public static volatile float biasOverride = -1.0f;
    public static volatile boolean view;
    /** Band coverage forced by the compare, negative = normal. */
    public static volatile float coverageOverride = -1.0f;

    private static boolean listening;
    private static int phase;//0 idle, 1 vanilla, 2 LOD
    private static int frames;
    private static double[] vanillaMean;

    private CompositeDebug() {
    }

    public static float handoffBias() {
        float bias = biasOverride;
        return bias >= 0.0f ? bias : DEFAULT_BIAS;
    }

    public static int viewFlag() {
        //1.44.4: also from the config file (debug_composite_view, not in the screen), for scripted test runs
        return view || me.cortex.voxy.client.config.VoxyConfig.CONFIG.debugCompositeView ? 1 : 0;
    }

    public static void startCompare() {
        if (!listening) {
            MinecraftForge.EVENT_BUS.addListener(CompositeDebug::onRenderStage);
            listening = true;
        }
        phase = 1;
        frames = 0;
        coverageOverride = 0.0f;
        say("handoff compare: aim the crosshair at the transition band and keep still...");
    }

    private static void onRenderStage(RenderLevelStageEvent event) {
        if (phase == 0 || event.getStage() != RenderLevelStageEvent.Stage.AFTER_WEATHER) return;
        if (++frames < SETTLE_FRAMES) return;
        double[] mean = readBox();
        if (phase == 1) {
            vanillaMean = mean;
            phase = 2;
            frames = 0;
            coverageOverride = 1.0f;
            return;
        }
        phase = 0;
        coverageOverride = -1.0f;
        report(vanillaMean, mean);
    }

    private static double[] readBox() {
        var target = Minecraft.getInstance().getMainRenderTarget();
        int x = Math.max(0, target.width / 2 - BOX / 2);
        int y = Math.max(0, target.height / 2 - BOX / 2);
        int w = Math.min(BOX, target.width - x);
        int h = Math.min(BOX, target.height - y);
        ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
        int oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
            glReadPixels(x, y, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            double r = 0, g = 0, b = 0;
            for (int i = 0; i < w * h; i++) {
                r += pixels.get(i * 4) & 0xFF;
                g += pixels.get(i * 4 + 1) & 0xFF;
                b += pixels.get(i * 4 + 2) & 0xFF;
            }
            int n = Math.max(1, w * h);
            return new double[]{r / n, g / n, b / n};
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
            MemoryUtil.memFree(pixels);
        }
    }

    private static void report(double[] vanilla, double[] lod) {
        var mc = Minecraft.getInstance();
        String where = "";
        if (mc.player != null) {
            HitResult hit = mc.player.pick(512, 1.0f, true);
            if (hit.getType() != HitResult.Type.MISS) {
                var cam = mc.gameRenderer.getMainCamera().getPosition();
                var at = hit.getLocation();
                double distance = me.cortex.voxy.client.core.rendering.LodBoundaryFade.metric(at.x - cam.x, at.y - cam.y, at.z - cam.z);//1.46.0: band metric
                var band = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances();
                where = String.format(" (crosshair %.0f blocks, band %.0f-%.0f)", distance, band.fadeStart(), band.fadeEnd());
            }
        }
        say(String.format("handoff compare%s, mean RGB of the %dx%d box:", where, BOX, BOX));
        say(String.format("  vanilla %.1f %.1f %.1f | LOD %.1f %.1f %.1f | LOD-vanilla %+.1f %+.1f %+.1f",
                vanilla[0], vanilla[1], vanilla[2], lod[0], lod[1], lod[2],
                lod[0] - vanilla[0], lod[1] - vanilla[1], lod[2] - vanilla[2]));
    }

    private static void say(String text) {
        var gui = Minecraft.getInstance().gui;
        if (gui != null) gui.getChat().addMessage(Component.literal(text));
    }
}
