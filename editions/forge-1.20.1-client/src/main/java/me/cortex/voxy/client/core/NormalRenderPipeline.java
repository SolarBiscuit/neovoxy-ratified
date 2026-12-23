package me.cortex.voxy.client.core;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.util.GPUTiming;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11C.GL_BLEND;
import static org.lwjgl.opengl.GL11C.GL_COLOR;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_COMPONENT;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_NEAREST;
import static org.lwjgl.opengl.GL11C.GL_ONE;
import static org.lwjgl.opengl.GL11C.GL_ONE_MINUS_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_RGBA8;
import static org.lwjgl.opengl.GL11C.GL_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_MAG_FILTER;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_MIN_FILTER;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL14C.glBlendFuncSeparate;
import static org.lwjgl.opengl.GL20C.glUniform4f;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL43.GL_DEPTH_STENCIL_TEXTURE_MODE;
import static org.lwjgl.opengl.GL42C.GL_FRAMEBUFFER_BARRIER_BIT;
import static org.lwjgl.opengl.GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT;
import static org.lwjgl.opengl.GL42C.GL_TEXTURE_FETCH_BARRIER_BIT;
import static org.lwjgl.opengl.GL42C.glMemoryBarrier;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;
import static org.lwjgl.opengl.GL45C.glClearNamedFramebufferfv;
import static org.lwjgl.opengl.GL45C.glTextureParameterf;

public class NormalRenderPipeline extends AbstractRenderPipeline {
    private static final float[] CLEAR_COLOUR = {0.0f, 0.0f, 0.0f, 0.0f};
    private GlTexture colourTex;
    private GlTexture colourSSAOTex;
    private final GlFramebuffer fbSSAO = new GlFramebuffer();

    private final FullscreenBlit finalBlit;
    //Ownership composite (LOD render scale / refresh rate): vanilla depth copy and the composite that reads it
    private FullscreenBlit ownershipBlit;
    private FullscreenBlit vanillaDepthCopyBlit;
    private GlTexture vanillaDepthCopy;
    private final GlFramebuffer vanillaDepthCopyFb = new GlFramebuffer();
    //Per-pixel composite: where LOD translucents drew over vanilla geometry in the band (R8, LOD image space), and the
    // smooth water blend after vanilla translucents that reads it
    private GlTexture translucentMask;
    private final GlFramebuffer maskFb = new GlFramebuffer();
    private FullscreenBlit maskBlit;
    private FullscreenBlit waterBlendBlit;
    private boolean waterBlendPending;
    private Viewport<?> waterBlendViewport;
    private int waterBlendTarget, waterBlendWidth, waterBlendHeight;
    //1.46.0: the frame before vanilla translucents (after the composite), what lies under the vanilla water for the water
    // blend (lod_water_blend.frag composites LOD water over nothing onto it instead of onto the vanilla water)
    private GlTexture underWaterCopy;
    private final GlFramebuffer underWaterCopyFb = new GlFramebuffer();
    private final int linearColourSampler = org.lwjgl.opengl.GL45C.glCreateSamplers();
    private final Matrix4f scratchMatrix = new Matrix4f();
    private static final long MATRIX_SCRATCH = org.lwjgl.system.MemoryUtil.nmemAlloc(4 * 4 * 4);

    private final SSAO ssao;//null when SSAO is off: no full-screen pass, translucents and the composite use colourTex
    private final Matrix4f targetTransform = new Matrix4f();

    protected NormalRenderPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        super(properties, nodeManager, nodeCleaner, traversal, frexSupplier, false);
        FullscreenBlit finalBlit = null;
        try {
            finalBlit = fogBlit(properties, "voxy:post/blit_texture_depth_cutout.frag", "USE_ENV_FOG", "EMIT_COLOUR");


            this.ssao = SSAO.createSSAO(properties, VoxyConfig.CONFIG.getSSAOMode());
        } catch (Throwable e) {
            //The pipeline is never handed out, so free() will never be called on it, release what was created here and in super
            if (finalBlit != null) {
                finalBlit.delete();
            }
            this.fbSSAO.free();
            this.vanillaDepthCopyFb.free();
            this.underWaterCopyFb.free();
            this.maskFb.free();
            org.lwjgl.opengl.GL33C.glDeleteSamplers(this.linearColourSampler);
            super.free0();
            throw e;
        }
        this.finalBlit = finalBlit;
    }

    @Override
    protected int setup(Viewport<?> viewport, int sourceFB, int srcWidth, int srcHeight) {
        if (this.colourTex == null || this.colourTex.getHeight() != viewport.height || this.colourTex.getWidth() != viewport.width) {
            if (this.colourTex != null) {
                this.colourTex.free();
                if (this.colourSSAOTex != null) this.colourSSAOTex.free();
                this.colourSSAOTex = null;
                this.translucentMask.free();
            }
            this.fb.resize(viewport.width, viewport.height);
            this.translucentMask = new GlTexture().store(org.lwjgl.opengl.GL30C.GL_R8, 1, viewport.width, viewport.height);
            this.maskFb.bind(this.fb.getDepthAttachmentType(), this.fb.getDepthTex()).bind(GL_COLOR_ATTACHMENT0, this.translucentMask).verify();
            glClearNamedFramebufferfv(this.maskFb.id, GL_COLOR, 0, CLEAR_COLOUR);

            this.colourTex = new GlTexture().store(GL_RGBA8, 1, viewport.width, viewport.height);
            this.fb.framebuffer.bind(GL_COLOR_ATTACHMENT0, this.colourTex).verify();
            glTextureParameterf(this.colourTex.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameterf(this.colourTex.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);

            //1.46.0: the SSAO target only exists with SSAO on (a full-screen RGBA8 nothing read before)
            if (this.ssao != null) {
                this.colourSSAOTex = new GlTexture().store(GL_RGBA8, 1, viewport.width, viewport.height);
                this.fbSSAO.bind(this.fb.getDepthAttachmentType(), this.fb.getDepthTex()).bind(GL_COLOR_ATTACHMENT0, this.colourSSAOTex).verify();
                glTextureParameterf(this.colourSSAOTex.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTextureParameterf(this.colourSSAOTex.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            }
            glTextureParameterf(this.fb.getDepthTex().id, GL_DEPTH_STENCIL_TEXTURE_MODE, GL_DEPTH_COMPONENT);
        }

        glClearNamedFramebufferfv(this.fb.framebuffer.id, GL_COLOR, 0, CLEAR_COLOUR);
        this.initDepthStencil(viewport, sourceFB, this.fb.framebuffer.id,
                viewport.width, viewport.height, viewport.width, viewport.height);

        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer) {
        GPUTiming.INSTANCE.marker("ao");
        if (this.ssao == null) {
            glBindFramebuffer(GL_FRAMEBUFFER, this.fb.framebuffer.id);
            return;
        }
        this.ssao.computeSSAO(viewport, this.colourSSAOTex, this.colourTex, this.fb.getDepthTex(), this.sourceDepthTexture(sourceFrameBuffer));
        glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT
                | GL_FRAMEBUFFER_BARRIER_BIT
                | GL_TEXTURE_FETCH_BARRIER_BIT);
        glBindFramebuffer(GL_FRAMEBUFFER, this.fbSSAO.id);
    }

    /** API 4: the composite shaders get the extensions' fog function (LodShaderExtensions.fogGlsl). */
    private static <T extends me.cortex.voxy.client.core.gl.shader.Shader> me.cortex.voxy.client.core.gl.shader.Shader.Builder<T>
            withExtensionFog(me.cortex.voxy.client.core.gl.shader.Shader.Builder<T> builder) {
        String fog = me.cortex.voxy.client.api.ext.LodShaderExtensions.fogGlsl();
        if (!fog.isEmpty()) {
            builder.define("VOXY_EXT_FOG").replace("//@VOXY_EXT_FOG", fog);
        }
        return builder;
    }

    /**
     * A composite blit with the extensions' fog function. If the fog code does not compile, the blit is built without it
     * and the extensions' fog stays off until the next rebuild request (1.45.1: before, the exception left the whole
     * pipeline unbuilt and LOD rendering off).
     */
    private static FullscreenBlit fogBlit(RenderProperties properties, String fragId, String... defines) {
        boolean fog = me.cortex.voxy.client.api.ext.LodShaderExtensions.hasFog();
        if (fog) {
            try {
                return new FullscreenBlit(properties, fragId, b -> {
                    for (String define : defines) b.define(define);
                    withExtensionFog(b);
                });
            } catch (RuntimeException e) {
                me.cortex.voxy.client.api.ext.LodShaderExtensions.reportFogCompileFailure(e);
            }
        }
        return new FullscreenBlit(properties, fragId, b -> {
            for (String define : defines) b.define(define);
        });
    }

    /**
     * API 4: the extensions' fog parameters (locations 40-47) for the bound composite shader. Uploaded whenever the blit
     * was compiled with fog code (location 40 exists), even when the terrain shaders later lost their extension code:
     * fog code that reads an array nobody filled would see zeros (AtmospheraLib's chain then turned NeoVoxy's own LOD
     * fog off).
     */
    private static void applyExtensionFog(FullscreenBlit blit) {
        if (blit != null && blit.hasUniform(40)) {
            org.lwjgl.opengl.GL20C.glUniform4fv(40, me.cortex.voxy.client.api.ext.LodShaderExtensions.fogData());
        }
    }

    /** Fog uniforms (locations 4-9, and 23 where the shader kept it) for the bound composite shader. */
    private void applyFogUniforms(FullscreenBlit blit) {
        var vrs = IGetVoxyRenderSystem.getNullable();
        float fogStart = vrs != null ? vrs.getCapturedFogStart() : RenderSystem.getShaderFogStart();
        float fogEnd   = vrs != null ? vrs.getCapturedFogEnd()   : RenderSystem.getShaderFogEnd();
        float[] fogColor = vrs != null ? vrs.getCapturedFogColor() : RenderSystem.getShaderFogColor();
        boolean requiredFog = vrs != null && vrs.isCapturedFogRequired();
        //1.45.1: another mod closed the terrain fog in: the LODs fog exactly like the vanilla terrain (its start and
        // end, linear, full strength), whatever NeoVoxy's own optional fog settings are. 1.46.1: extensions can no longer
        // scale it through builtIn (the vanilla terrain keeps it too), and a mild close-in never gets here: MixinFogRenderer
        // releases it (biome fog is clear air)
        boolean closedInFog = !requiredFog && vrs != null && vrs.isCapturedFogClosedIn();

        boolean optionalFog = VoxyConfig.CONFIG.useEnvironmentalFog && VoxyConfig.CONFIG.fogIntensity > 0.0f;
        float optionalEnd = Math.max(16.0f, VoxyConfig.CONFIG.skyFogDistance * 16.0f
                * (VoxyConfig.CONFIG.fogDistancePercent / 100.0f));
        float intensity = Math.max(0.0f, Math.min(1.0f, VoxyConfig.CONFIG.fogIntensity));
        float density = Math.max(0.0f, Math.min(1.0f, VoxyConfig.CONFIG.fogDensity));
        if (!requiredFog && !closedInFog && optionalFog) {
            fogEnd = optionalEnd;
            fogStart = fogEnd * 0.5f;
        }
        //1.48.0 (H9): while a closed-in fog is being released, NeoVoxy's own fog fades in with it. It started at full
        // strength in the frame the release completed, so the LODs' haze popped as weather eased in or out
        if (blit.hasUniform(24)) {
            boolean fading = closedInFog && optionalFog;
            org.lwjgl.opengl.GL20C.glUniform4f(24, optionalEnd * 0.5f, optionalEnd,
                    fading ? intensity * vrs.getCapturedCloseInRelease() : 0.0f, density);
        }
        float fogRange = Math.abs(fogEnd - fogStart);
        boolean useFog = requiredFog || closedInFog ? fogRange > 1.0e-4f : optionalFog && fogRange > 1.0f;
        if (useFog) {
            boolean exact = requiredFog || closedInFog;
            glUniform2f(4, fogStart, fogEnd);
            glUniform4f(5, fogColor[0], fogColor[1], fogColor[2], 1.0f);
            glUniform1i(6, RenderSystem.getShaderFogShape().getIndex());
            glUniform1f(7, exact ? 1.0f : intensity);
            glUniform1f(8, exact ? 0.0f : density);
            //1.46.1: linearFog for every exact fog, closed-in included: linear like vanilla's, and the shaders let no
            // extension scale it away (builtIn). A haze provider that owns the LOD fog switched a closed-in fog off on the
            // LODs only, while vanilla terrain kept it: a fog-coloured ring at the hand-over
            glUniform1i(9, exact ? 1 : 0);
            //1.46.0: vanilla's own fog (required or closed in) at the LODs' true distance, as on the vanilla terrain
            if (blit.hasUniform(23)) glUniform1i(23, exact ? 1 : 0);
        } else {
            glUniform2f(4, 0, 0);
            glUniform4f(5, 0, 0, 0, 0);
            glUniform1i(6, 0);
            glUniform1f(7, 0);
            glUniform1f(8, 0);
            glUniform1i(9, 0);
            if (blit.hasUniform(23)) glUniform1i(23, 0);
        }
    }

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        this.waterBlendPending = false;
        this.waterBlendViewport = null;
        //Per-pixel composite: the refresh rate (reprojected image) and the circular transition (current image)
        if (this.ownershipMode() || this.perPixelComposite()) {
            this.finishOwnership(viewport, sourceFrameBuffer, srcWidth, srcHeight);
            return;
        }
        this.finalBlit.bind();
        this.applyFogUniforms(this.finalBlit);
        applyExtensionFog(this.finalBlit);

        glBindTextureUnit(3, this.ssao == null ? this.colourTex.id : this.colourSSAOTex.id);

        glEnable(GL_BLEND);
        //The LOD colour is premultiplied (translucents blended over a 0 clear): SRC_ALPHA multiplied translucent texels
        // over nothing a second time, and the refresh-rate composite (which un-premultiplies) showed them differently
        glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        //Circular handoff: LOD pixels in the transition band replace the vanilla terrain they were given, so the blit
        // must not depth-test against it (the stencil/depth setup already decided which pixels the LOD owns), and the
        // written depth is pulled slightly forward so vanilla water is rejected where the LOD drew its own water
        boolean circularHandoff = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances().enabled();
        if (circularHandoff) glDepthFunc(GL_ALWAYS);
        AbstractRenderPipeline.transformBlitDepth(this.finalBlit, this.fb.getDepthTex().id,
                sourceFrameBuffer, viewport,
                this.targetTransform.set(viewport.vanillaProjection).mul(viewport.modelView),
                circularHandoff ? me.cortex.voxy.client.diag.CompositeDebug.handoffBias() : 0.0f);
        if (circularHandoff) glDepthFunc(this.properties.closerEqualDepthCompare());
        glDisable(GL_BLEND);
        //glBlitNamedFramebuffer(this.fbSSAO.id, sourceFrameBuffer, 0,0, viewport.width, viewport.height, 0,0, viewport.width, viewport.height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    }

    /**
     * Per-pixel composite (refresh rate, or the circular transition with the current image): copies the vanilla depth, then maps every screen pixel into the LOD
     * image (which may be smaller, overscanned and from a slightly older camera) and decides vanilla/LOD ownership per
     * screen pixel (post/lod_composite.frag).
     */
    private void finishOwnership(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        //Both blits checked: if the second failed to compile the first frame, set up again instead of using a null blit
        if (this.ownershipBlit == null || this.vanillaDepthCopyBlit == null) {
            if (this.ownershipBlit == null) {
                this.ownershipBlit = fogBlit(this.properties, "voxy:post/lod_composite.frag");
            }
            this.vanillaDepthCopyBlit = new FullscreenBlit(this.properties, "voxy:post/vanilla_depth_copy.frag");
            org.lwjgl.opengl.GL33C.glSamplerParameteri(this.linearColourSampler, GL_TEXTURE_MIN_FILTER, org.lwjgl.opengl.GL11C.GL_LINEAR);
            org.lwjgl.opengl.GL33C.glSamplerParameteri(this.linearColourSampler, GL_TEXTURE_MAG_FILTER, org.lwjgl.opengl.GL11C.GL_LINEAR);
            org.lwjgl.opengl.GL33C.glSamplerParameteri(this.linearColourSampler, org.lwjgl.opengl.GL11C.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
            org.lwjgl.opengl.GL33C.glSamplerParameteri(this.linearColourSampler, org.lwjgl.opengl.GL11C.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
        }
        if (this.vanillaDepthCopy == null || this.vanillaDepthCopy.getWidth() != srcWidth || this.vanillaDepthCopy.getHeight() != srcHeight) {
            if (this.vanillaDepthCopy != null) this.vanillaDepthCopy.free();
            this.vanillaDepthCopy = new GlTexture().store(org.lwjgl.opengl.GL30C.GL_R32F, 1, srcWidth, srcHeight);
            this.vanillaDepthCopyFb.bind(GL_COLOR_ATTACHMENT0, this.vanillaDepthCopy).verify();
        }
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        org.lwjgl.opengl.GL11C.glViewport(0, 0, srcWidth, srcHeight);

        //1: vanilla depth -> R32F copy (the composite writes the vanilla depth buffer, so it cannot sample it directly)
        int vanillaDepth = this.sourceDepthTexture(sourceFrameBuffer);
        glBindFramebuffer(GL_FRAMEBUFFER, this.vanillaDepthCopyFb.id);
        this.vanillaDepthCopyBlit.bind();
        glBindTextureUnit(0, vanillaDepth);
        org.lwjgl.opengl.GL33C.glBindSampler(0, 0);
        this.vanillaDepthCopyBlit.blit();
        //1.46.0: no memory barrier: a raster write followed by a texture read in a later draw is ordered by GL already
        // (barriers are for image stores and buffer writes from shaders)

        //2: composite into the Minecraft framebuffer; ownership is decided in the shader, depth always written
        glBindFramebuffer(GL_FRAMEBUFFER, sourceFrameBuffer);
        this.ownershipBlit.bind();
        //Water in the band is left to vanilla here and mixed back in after vanilla translucents (renderWaterBlend)
        //1.44.3: with water-shading extensions the band keeps vanilla's water alone (lodWaterSwitchWithExtensions)
        //1.45.0 (API 5): only extensions that shade water (REQUIRE_SHADES_WATER); API 4 ones by having fragment code
        //1.46.0: off by default (config file only): the water blend no longer stacks two water layers
        boolean switchWater = me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodWaterSwitchWithExtensions
                && me.cortex.voxy.client.api.ext.LodShaderExtensions.shadesWater();
        //1.48.0 (H5): one decision for both passes. The composite leaves band water to vanilla when it is blended back in
        // later or when vanilla keeps it (switch), also with the blend option off: the switch then did nothing and band
        // water was dithered
        boolean band = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances().enabled();
        this.waterBlendPending = band && !switchWater && me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodWaterBlend;
        this.waterToVanilla = this.waterBlendPending || (band && switchWater);
        this.waterBlendViewport = this.waterBlendPending ? viewport : null;
        this.waterBlendTarget = sourceFrameBuffer;
        this.waterBlendWidth = srcWidth;
        this.waterBlendHeight = srcHeight;
        this.bindCompositeUniforms(this.ownershipBlit, viewport);

        glEnable(GL_BLEND);
        //1.46.0: premultiplied output (the shader no longer un-premultiplies, see lod_composite.frag)
        glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glEnable(GL_DEPTH_TEST);
        org.lwjgl.opengl.GL11C.glDepthFunc(org.lwjgl.opengl.GL11C.GL_ALWAYS);
        org.lwjgl.opengl.GL11C.glDepthMask(true);
        this.ownershipBlit.blit();
        org.lwjgl.opengl.GL11C.glDepthFunc(this.properties.closerEqualDepthCompare());
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        if (this.waterBlendPending) {
            this.copyUnderWater(sourceFrameBuffer, srcWidth, srcHeight);
        }
        org.lwjgl.opengl.GL33C.glBindSampler(3, 0);
        org.lwjgl.opengl.GL11C.glViewport(0, 0, viewport.width, viewport.height);
    }

    /** 1.46.0: copies the frame before vanilla translucents (composite included) for the water blend. */
    private void copyUnderWater(int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.underWaterCopy == null || this.underWaterCopy.getWidth() != srcWidth || this.underWaterCopy.getHeight() != srcHeight) {
            if (this.underWaterCopy != null) this.underWaterCopy.free();
            this.underWaterCopy = new GlTexture().store(GL_RGBA8, 1, srcWidth, srcHeight);
            this.underWaterCopyFb.bind(GL_COLOR_ATTACHMENT0, this.underWaterCopy).verify();
        }
        org.lwjgl.opengl.GL45C.glBlitNamedFramebuffer(sourceFrameBuffer, this.underWaterCopyFb.id,
                0, 0, srcWidth, srcHeight, 0, 0, srcWidth, srcHeight, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    }

    /** Textures and uniforms of composite_common.glsl, for the bound composite or water blend shader. */
    private void bindCompositeUniforms(FullscreenBlit blit, Viewport<?> viewport) {
        this.applyFogUniforms(blit);
        applyExtensionFog(blit);
        glBindTextureUnit(0, this.fb.getDepthTex().id);
        org.lwjgl.opengl.GL33C.glBindSampler(0, 0);
        glBindTextureUnit(3, this.ssao == null ? this.colourTex.id : this.colourSSAOTex.id);
        org.lwjgl.opengl.GL33C.glBindSampler(3, this.linearColourSampler);
        glBindTextureUnit(4, this.vanillaDepthCopy.id);
        org.lwjgl.opengl.GL33C.glBindSampler(4, 0);

        this.scratchMatrix.set(viewport.vanillaProjection).mul(viewport.modelView);
        this.scratchMatrix.getToAddress(MATRIX_SCRATCH);
        if (blit.hasUniform(2)) org.lwjgl.opengl.GL20C.nglUniformMatrix4fv(2, 1, false, MATRIX_SCRATCH);//current vanilla view-projection
        this.scratchMatrix.invert().getToAddress(MATRIX_SCRATCH);
        if (blit.hasUniform(1)) org.lwjgl.opengl.GL20C.nglUniformMatrix4fv(1, 1, false, MATRIX_SCRATCH);
        this.imageMvp.getToAddress(MATRIX_SCRATCH);
        if (blit.hasUniform(3)) org.lwjgl.opengl.GL20C.nglUniformMatrix4fv(3, 1, false, MATRIX_SCRATCH);
        this.imageMvp.invert(this.scratchMatrix).getToAddress(MATRIX_SCRATCH);
        if (blit.hasUniform(12)) org.lwjgl.opengl.GL20C.nglUniformMatrix4fv(12, 1, false, MATRIX_SCRATCH);
        if (blit.hasUniform(10)) org.lwjgl.opengl.GL20C.glUniform1i(10, clipZeroToOne());

        var boundary = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances();
        boolean circularHandoff = boundary.enabled();
        if (blit.hasUniform(11)) org.lwjgl.opengl.GL20C.glUniform1f(11, circularHandoff ? me.cortex.voxy.client.diag.CompositeDebug.handoffBias() : 0.0f);
        if (blit.hasUniform(13)) org.lwjgl.opengl.GL20C.glUniform3f(13, (float) (this.imageCameraX - viewport.cameraX),
                (float) (this.imageCameraY - viewport.cameraY), (float) (this.imageCameraZ - viewport.cameraZ));
        if (blit.hasUniform(14)) org.lwjgl.opengl.GL20C.glUniform1f(14, circularHandoff ? boundary.fadeStart() : 0.0f);
        if (blit.hasUniform(15)) org.lwjgl.opengl.GL20C.glUniform1f(15, circularHandoff ? boundary.fadeEnd() : 0.0f);
        int cameraBlockX = (int) Math.floor(viewport.cameraX);
        int cameraBlockY = (int) Math.floor(viewport.cameraY);
        int cameraBlockZ = (int) Math.floor(viewport.cameraZ);
        if (blit.hasUniform(16)) org.lwjgl.opengl.GL20C.glUniform3i(16, cameraBlockX, cameraBlockY, cameraBlockZ);
        if (blit.hasUniform(17)) org.lwjgl.opengl.GL20C.glUniform3f(17, (float) (viewport.cameraX - cameraBlockX),
                (float) (viewport.cameraY - cameraBlockY), (float) (viewport.cameraZ - cameraBlockZ));
        if (blit.hasUniform(18)) org.lwjgl.opengl.GL20C.glUniform1f(18, me.cortex.voxy.client.diag.CompositeDebug.coverageOverride);
        if (blit.hasUniform(19)) org.lwjgl.opengl.GL20C.glUniform1i(19, me.cortex.voxy.client.diag.CompositeDebug.viewFlag());
        if (blit.hasUniform(20)) org.lwjgl.opengl.GL20C.glUniform1i(20, this.waterToVanilla ? 1 : 0);
        if (blit.hasUniform(21)) org.lwjgl.opengl.GL20C.glUniform1i(21, this.ownershipMode() ? 1 : 0);//refresh rate: the image may be stale
        if (blit.hasUniform(22)) org.lwjgl.opengl.GL20C.glUniform1i(22, me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodLandBlend ? 1 : 0);
        glBindTextureUnit(5, this.translucentMask != null ? this.translucentMask.id : 0);
        org.lwjgl.opengl.GL33C.glBindSampler(5, 0);
    }

    @Override
    protected boolean supportsOwnershipComposite() {
        return true;
    }

    @Override
    protected boolean perPixelComposite() {
        return me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances().enabled();
    }

    /** Fills the translucent mask from the stencil (LOD translucent over vanilla geometry in the band). */
    @Override
    protected void afterTranslucent(Viewport<?> viewport) {
        if (!this.marksTranslucentStencil() || this.translucentMask == null) {
            return;
        }
        if (this.maskBlit == null) {
            this.maskBlit = new FullscreenBlit(this.properties, "voxy:post/mask_one.frag");
        }
        glBindFramebuffer(GL_FRAMEBUFFER, this.maskFb.id);
        glClearNamedFramebufferfv(this.maskFb.id, GL_COLOR, 0, CLEAR_COLOUR);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glEnable(GL_STENCIL_TEST);
        int bits = STENCIL_VANILLA_IN_BAND | STENCIL_LOD_TRANSLUCENT;
        org.lwjgl.opengl.GL11C.glStencilFunc(org.lwjgl.opengl.GL11C.GL_EQUAL, bits, bits);
        org.lwjgl.opengl.GL11C.glStencilOp(org.lwjgl.opengl.GL11C.GL_KEEP, org.lwjgl.opengl.GL11C.GL_KEEP, org.lwjgl.opengl.GL11C.GL_KEEP);
        org.lwjgl.opengl.GL11C.glStencilMask(0x00);
        this.maskBlit.blit();
        org.lwjgl.opengl.GL11C.glStencilMask(0xFF);
        org.lwjgl.opengl.GL11C.glStencilFunc(org.lwjgl.opengl.GL11C.GL_EQUAL, 1, STENCIL_DRAW_MASK);
        glEnable(GL_DEPTH_TEST);
        //1.46.0: no memory barrier after a raster pass (see finishOwnership)
    }

    private boolean waterToVanilla;//this frame's composite leaves the band's water to vanilla

    /** Drops a water blend queued by an earlier frame (called before each LOD frame). */
    public void cancelWaterBlend() {
        this.waterBlendPending = false;
        this.waterBlendViewport = null;
    }

    /** Water blend queued by this frame's composite (vanilla translucents still to come). */
    public boolean waterBlendPending() {
        return this.waterBlendPending;
    }

    /**
     * After vanilla translucent terrain: mixes the LOD water over the band water the composite left to vanilla
     * (post/lod_water_blend.frag). The caller saves and restores GL state.
     */
    public void renderWaterBlend() {
        this.waterBlendPending = false;
        var viewport = this.waterBlendViewport;
        this.waterBlendViewport = null;
        if (viewport == null || this.vanillaDepthCopy == null || this.translucentMask == null || this.underWaterCopy == null) {
            return;
        }
        if (this.waterBlendBlit == null) {
            this.waterBlendBlit = fogBlit(this.properties, "voxy:post/lod_water_blend.frag");
        }
        glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER, this.waterBlendTarget);//the read binding stays the caller's
        org.lwjgl.opengl.GL11C.glViewport(0, 0, this.waterBlendWidth, this.waterBlendHeight);
        glDisable(GL_STENCIL_TEST);
        this.waterBlendBlit.bind();
        this.bindCompositeUniforms(this.waterBlendBlit, viewport);
        glBindTextureUnit(6, this.underWaterCopy.id);
        org.lwjgl.opengl.GL33C.glBindSampler(6, 0);
        glEnable(GL_BLEND);
        //1.46.0: premultiplied, opaque LOD water mixed over the vanilla pixel by coverage
        glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glEnable(GL_DEPTH_TEST);
        org.lwjgl.opengl.GL11C.glDepthFunc(org.lwjgl.opengl.GL11C.GL_LEQUAL);//vanilla's depth convention
        org.lwjgl.opengl.GL11C.glDepthMask(false);
        this.waterBlendBlit.blit();
        glBindTextureUnit(6, 0);
    }

    @Override
    protected boolean supportsImageReuse() {
        return true;//finish() only reads colourSSAOTex (colourTex with SSAO off) and the LOD depth, which persist between frames
    }

    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        this.fb.bind();
    }

    @Override
    public void setupAndBindTranslucent(Viewport<?> viewport) {
        glBindFramebuffer(GL_FRAMEBUFFER, this.ssao == null ? this.fb.framebuffer.id : this.fbSSAO.id);
    }

    @Override
    public void free() {
        this.finalBlit.delete();
        if (this.ssao != null) this.ssao.free();
        this.fbSSAO.free();
        if (this.ownershipBlit != null) this.ownershipBlit.delete();
        if (this.maskBlit != null) this.maskBlit.delete();
        if (this.waterBlendBlit != null) this.waterBlendBlit.delete();
        if (this.translucentMask != null) this.translucentMask.free();
        this.maskFb.free();
        if (this.vanillaDepthCopyBlit != null) this.vanillaDepthCopyBlit.delete();
        if (this.vanillaDepthCopy != null) this.vanillaDepthCopy.free();
        this.vanillaDepthCopyFb.free();
        if (this.underWaterCopy != null) this.underWaterCopy.free();
        this.underWaterCopyFb.free();
        org.lwjgl.opengl.GL33C.glDeleteSamplers(this.linearColourSampler);
        if (this.colourTex != null) {
            this.colourTex.free();
            if (this.colourSSAOTex != null) this.colourSSAOTex.free();
        }
        super.free0();
    }

    @Override
    public void addDebug(List<String> debug) {
        super.addDebug(debug);
        if (this.ssao != null) this.ssao.addDebugInfo(debug);
    }
}
