package me.cortex.voxy.client.core.util;

import com.mojang.blaze3d.platform.GlStateManager;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL13C.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13C.glActiveTexture;
import static org.lwjgl.opengl.GL14C.glBlendFuncSeparate;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;

/**
 * 1.48.0 (M2): puts the driver back to what GlStateManager has cached, after a pass that used raw GL in the middle of
 * vanilla's rendering. Vanilla skips calls it believes redundant, so its cache is what the driver has to match, and
 * reading it costs nothing; asking the driver took about 25 queries, each of which waits for a threaded driver.
 */
public final class VanillaGlState {
    private VanillaGlState() {
    }

    /** Blend, depth and cull state, plus the 2D textures of {@code units} (all below 12) without sampler objects. */
    public static void apply(int[] units) {
        set(GL_BLEND, GlStateManager.BLEND.mode.enabled);
        glBlendFuncSeparate(GlStateManager.BLEND.srcRgb, GlStateManager.BLEND.dstRgb,
                GlStateManager.BLEND.srcAlpha, GlStateManager.BLEND.dstAlpha);
        set(GL_DEPTH_TEST, GlStateManager.DEPTH.mode.enabled);
        glDepthFunc(GlStateManager.DEPTH.func);
        glDepthMask(GlStateManager.DEPTH.mask);
        set(GL_CULL_FACE, GlStateManager.CULL.enable.enabled);
        for (int unit : units) {
            glBindTextureUnit(unit, GlStateManager.TEXTURES[unit].binding);
            glBindSampler(unit, 0);
        }
        glActiveTexture(GlStateManager._getActiveTexture());
    }

    private static void set(int capability, boolean enabled) {
        if (enabled) glEnable(capability); else glDisable(capability);
    }
}
