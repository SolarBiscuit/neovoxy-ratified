package me.cortex.voxy.client.compat;

import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;

public final class LodPipelineHooks {
    public interface Renderer {
        /**
         * Called every frame before anything else: false when {@link #render} would draw nothing. When no renderer has
         * work the GL state is not touched either.
         */
        default boolean prepare(Viewport<?> viewport) {
            return true;
        }

        void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc);

        /** True while the last render drew moving content, so the LOD image must be redrawn every frame. */
        default boolean animating() {
            return false;
        }
    }

    public static boolean anyAnimating() {
        for (Renderer renderer : RENDERERS) {
            if (renderer.animating()) return true;
        }
        return false;
    }

    private static final List<Renderer> RENDERERS = new CopyOnWriteArrayList<>();
    private static final List<Renderer> READY = new java.util.ArrayList<>();//Render thread, this frame's
    private static final java.util.Set<Renderer> FAILED = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private LodPipelineHooks() {}

    public static void register(Renderer renderer) {
        RENDERERS.add(renderer);
    }

    public static void beforeTranslucent(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (RENDERERS.isEmpty()) return;
        var ready = READY;
        ready.clear();
        for (Renderer renderer : RENDERERS) {
            try {
                if (renderer.prepare(viewport)) ready.add(renderer);
            } catch (Throwable e) {
                failed(renderer, e);
            }
        }
        if (ready.isEmpty()) return;
        for (int i = 0; i < ready.size(); i++) {
            Renderer renderer = ready.get(i);
            try {
                renderer.render(pipeline, viewport, depthFunc);
            } catch (Throwable e) {
                failed(renderer, e);
            }
        }
        ready.clear();
        restorePipelineState(depthFunc);
    }

    private static void failed(Renderer renderer, Throwable e) {
        //1.48.0 (M26): once per renderer. One flag for all of them kept every later renderer's failure out of the log
        if (FAILED.add(renderer)) {
            Logger.error("LOD compatibility renderer " + renderer.getClass().getSimpleName() + " failed (logged once)", e);
        }
    }

    /**
     * The state the LOD pipeline runs in at this point, whatever the renderers did. 1.48.0 (M26): set, not read before
     * and put back: 13 driver queries a frame for values the pipeline itself had just set.
     */
    private static void restorePipelineState(int depthFunc) {
        glUseProgram(0);
        glBindVertexArray(0);
        glBindTextureUnit(0, 0);
        glBindTextureUnit(1, 0);
        glBindSampler(0, 0);
        glBindSampler(1, 0);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(true);
        glEnable(GL_CULL_FACE);
        glDisable(GL_BLEND);
    }
}
