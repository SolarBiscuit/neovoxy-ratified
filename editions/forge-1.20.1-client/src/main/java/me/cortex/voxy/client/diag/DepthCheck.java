package me.cortex.voxy.client.diag;

import me.cortex.voxy.client.core.rendering.LodBoundaryFade;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.function.Consumer;

import static org.lwjgl.opengl.GL11C.GL_DEPTH_COMPONENT;
import static org.lwjgl.opengl.GL11C.GL_FLOAT;
import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_PACK_BUFFER;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_PACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL45C.glGetTextureSubImage;

/**
 * {@code /voxy debug depthcheck}: on the next frame, reads the vanilla depth at the screen centre exactly where the
 * handoff ownership pass reads it, reconstructs the camera distance the way the pass does (and the way 1.40.0 did),
 * and compares both with a ray cast through the crosshair.
 */
public final class DepthCheck {
    private static volatile String label;
    private static Consumer<String> sink;

    private DepthCheck() {
    }

    public static void request(String requestLabel, Consumer<String> resultSink) {
        sink = resultSink;
        label = requestLabel == null ? "" : requestLabel;
    }

    public static boolean pending() {
        return label != null;
    }

    /** Render thread, inside the ownership setup; {@code inverseVanillaMvp} is the matrix the shader receives. */
    public static void run(int depthTexture, int width, int height, int srcWidth, int srcHeight, Matrix4fc inverseVanillaMvp, boolean clipZeroToOne,
                           LodBoundaryFade.Distances band) {
        String name = label;
        Consumer<String> out = sink;
        label = null;
        sink = null;
        String line;
        try {
            float depth;
            int boundPack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer pixel = stack.callocFloat(1);
                //Same texel the ownership pass samples at the centre (UV * width/srcWidth), kept inside the source texture
                int x = Math.max(0, Math.min(width / 2, srcWidth - 1));
                int y = Math.max(0, Math.min(height / 2, srcHeight - 1));
                glGetTextureSubImage(depthTexture, 0, x, y, 0, 1, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, pixel);
                depth = pixel.get(0);
            } finally {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, boundPack);
            }

            var mc = Minecraft.getInstance();
            var camera = mc.gameRenderer.getMainCamera().getPosition();
            String ray = "no player";
            double rayDistance = -1;
            if (mc.player != null) {
                HitResult hit = mc.player.pick(1024.0, mc.getFrameTime(), false);
                if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
                    rayDistance = hit.getLocation().distanceTo(camera);
                    ray = String.format(Locale.ROOT, "%.1f (%s)", rayDistance,
                            net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(
                                    mc.level.getBlockState(blockHit.getBlockPos()).getBlock()).getPath());
                } else {
                    ray = "miss";
                }
            }

            if (depth >= 1.0f - 1e-5f) {
                line = String.format(Locale.ROOT, "depth check%s: vanilla drew nothing at the centre (depth %.6f), ray %s",
                        name.isEmpty() ? "" : " " + name, depth, ray);
            } else {
                double now = distance(inverseVanillaMvp, clipZeroToOne ? depth : depth * 2.0f - 1.0f);
                double old = distance(inverseVanillaMvp, depth);
                double metric = metric(inverseVanillaMvp, clipZeroToOne ? depth : depth * 2.0f - 1.0f);
                String owner;
                if (!band.enabled() || metric <= band.fadeStart()) owner = "vanilla";
                else if (metric >= band.fadeEnd()) owner = "LOD (guarded)";
                else owner = "band (dithered, guarded)";
                String verdict = rayDistance < 0 ? "" : Math.abs(now - rayDistance) <= Math.max(1.0, rayDistance * 0.02)
                        ? ", matches ray" : ", DOES NOT match ray";
                line = String.format(Locale.ROOT,
                        "depth check%s: depth %.7f, clip %s, distance %.1f (1.40.0 read %.1f), ray %s%s; band %.0f-%.0f -> %s",
                        name.isEmpty() ? "" : " " + name, depth, clipZeroToOne ? "0..1" : "-1..1", now, old, ray, verdict,
                        band.fadeStart(), band.fadeEnd(), owner);
            }
        } catch (Throwable t) {
            line = "depth check failed: " + t;
            Logger.error("Voxy depth check failed", t);
        }
        Logger.info(line);
        HandoffDiagnostics.say(line);
        if (out != null) out.accept(line);
    }

    /** 1.46.0: band metric of the centre pixel (LodBoundaryFade.metric). */
    private static double metric(Matrix4fc inverseMvp, float ndcDepth) {
        Vector4f p = new Vector4f(0.0f, 0.0f, ndcDepth, 1.0f).mul(inverseMvp);
        p.div(p.w);
        return me.cortex.voxy.client.core.rendering.LodBoundaryFade.metric(p.x, p.y, p.z);
    }

    private static double distance(Matrix4fc inverseMvp, float ndcDepth) {
        Vector4f p = new Vector4f(0.0f, 0.0f, ndcDepth, 1.0f).mul(inverseMvp);
        p.div(p.w);
        return Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z);
    }
}
