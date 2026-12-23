package me.cortex.voxy.client.core;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.LodBoundaryFade;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.util.TrackedObject;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11C.GL_ALWAYS;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_EQUAL;
import static org.lwjgl.opengl.GL11C.GL_KEEP;
import static org.lwjgl.opengl.GL11C.GL_REPLACE;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.glColorMask;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL11C.glStencilFunc;
import static org.lwjgl.opengl.GL11C.glStencilMask;
import static org.lwjgl.opengl.GL11C.glStencilOp;
import static org.lwjgl.opengl.GL30C.GL_DEPTH24_STENCIL8;
import static org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30C.glBindFramebuffer;
import static org.lwjgl.opengl.GL42.GL_LEQUAL;
import static org.lwjgl.opengl.GL42.GL_NOTEQUAL;
import static org.lwjgl.opengl.GL42.glDepthFunc;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL45.glClearNamedFramebufferfi;
import static org.lwjgl.opengl.GL45.glTextureParameteri;
import static org.lwjgl.opengl.GL43C.GL_DEPTH_STENCIL_TEXTURE_MODE;
import static org.lwjgl.opengl.GL43C.glCopyImageSubData;
import static org.lwjgl.opengl.GL45.glGetNamedFramebufferAttachmentParameteri;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;
import static org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE;
import static org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;

public abstract class AbstractRenderPipeline extends TrackedObject {
    public final RenderProperties properties;
    private final BooleanSupplier frexStillHasWork;

    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;

    protected AbstractSectionRenderer<?,?> sectionRenderer;

    private final FullscreenBlit depthStencilSetup;
    //Stencil setup and boundary guard in one full-screen pass (stencil reference from the shader); null without
    // GL_ARB_shader_stencil_export (NVIDIA), which keeps the two passes
    private final FullscreenBlit combinedStencilSetup;

    public final DepthFramebuffer fb = new DepthFramebuffer(GL_DEPTH24_STENCIL8);

    protected final boolean deferTranslucency;

    private static final int DEPTH_SAMPLER = glGenSamplers();
    static {
        glSamplerParameteri(DEPTH_SAMPLER, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(DEPTH_SAMPLER, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    }

    protected AbstractRenderPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier, boolean deferTranslucency) {
        this.properties = properties;
        this.frexStillHasWork = frexSupplier;
        this.nodeManager = nodeManager;
        this.nodeCleaner = nodeCleaner;
        this.traversal = traversal;
        this.deferTranslucency = deferTranslucency;

        try {
            this.depthStencilSetup = new FullscreenBlit(properties, "voxy:post/fullscreen2.vert", "voxy:post/setup_stencil_depth.frag");
        } catch (Throwable e) {
            //The pipeline is never handed out, so free() will never be called on it
            this.fb.free();
            super.free0();
            throw e;
        }
        FullscreenBlit combined = null;
        if (org.lwjgl.opengl.GL.getCapabilities().GL_ARB_shader_stencil_export) {
            try {
                combined = new FullscreenBlit(properties, "voxy:post/fullscreen2.vert", "voxy:post/setup_stencil_depth.frag",
                        b -> b.define("COMBINED_GUARD"));
            } catch (Throwable e) {
                me.cortex.voxy.common.Logger.warn("Combined stencil/guard pass unavailable, using two passes: " + e);
            }
        }
        this.combinedStencilSetup = combined;
    }

    //Allows pipelines to configure model baking system
    public void setupExtraModelBakeryData(ModelBakerySubsystem modelService) {}

    public final void setSectionRenderer(AbstractSectionRenderer<?,?> sectionRenderer) {//Stupid java ordering not allowing something pre super
        if (this.sectionRenderer != null) throw new IllegalStateException();
        this.sectionRenderer = sectionRenderer;
    }

    //Called before the pipeline starts running, used to update uniforms etc
    public void preSetup(Viewport<?> viewport) {

    }

    protected abstract int setup(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight);
    protected abstract void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer);
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        glDisable(GL_STENCIL_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER, sourceFrameBuffer);
    }

    private boolean imageReuseDecided, imageReuseDecision;

    /**
     * Decides (once per frame, before runPipeline) whether this frame only composites the last LOD image, so the caller
     * can skip work only the full render reads (the chunk-bound depth). runPipeline follows the same decision.
     */
    public boolean decideImageReuse(Viewport<?> viewport) {
        this.imageReuseDecision = this.shouldReuseImage(viewport);
        this.imageReuseDecided = true;
        return this.imageReuseDecision;
    }

    private boolean shouldReuseImage(Viewport<?> viewport) {
        if (this.ownershipMode()) {
            return this.canReprojectImage(viewport);
        }
        //Pending node/geometry results are only checked, never applied here: applying them before the opaque pass would
        // draw the last cull's lists over freed/reallocated geometry. The full path applies them after drawing, as always
        return this.canReuseImage(viewport) && !this.nodeManager.hasPendingResults();
    }

    /** Pipelines that can composite with LodFrameShaping (render scale / refresh rate): the non-shader-pack one. */
    protected boolean supportsOwnershipComposite() {
        return false;
    }

    /** This frame composites through the ownership composite (render scale or refresh rate active). */
    public final boolean ownershipMode() {
        return this.supportsOwnershipComposite() && me.cortex.voxy.client.core.rendering.LodFrameShaping.active();
    }

    public void runPipeline(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        this.imageFrames++;
        boolean reuseImage = this.imageReuseDecided ? this.imageReuseDecision : this.shouldReuseImage(viewport);
        this.imageReuseDecided = false;
        //Stencil/depth setup for the ownership composite: the LOD target field of view relative to the screen (overscan),
        // and no vanilla-owned pixels (the LOD draws behind vanilla so reprojected frames always have content)
        this.setupOwnership = this.ownershipMode();
        this.setupPerPixel = !this.setupOwnership && this.perPixelComposite();
        this.lodToScreenScale = this.setupOwnership ? me.cortex.voxy.client.core.rendering.LodFrameShaping.overscanFactor() : 1.0f;
        if (reuseImage) {
            //Keep download callbacks (traversal request batches, cleaner results) flowing so streaming does not stall
            DownloadStream.INSTANCE.tick();
            //Nothing that feeds the LOD image changed: composite last frame's LOD colour/depth again
            this.lastFrameCulled = false;
            this.imageReusedFrames++;
            this.finishWithCallbacks(viewport, sourceFrameBuffer, srcWidth, srcHeight);
            return;
        }
        //1.45.1: the image's age counts from the start of its frame, not from after its LOD draw, so a reuse interval of
        // N ms redraws every N ms instead of every N ms plus the LOD render time rounded up to whole frames
        this.frameStartNanos = System.nanoTime();
        GPUTiming.INSTANCE.marker("ST");
        int depthTexture = this.setup(viewport, sourceFrameBuffer, srcWidth, srcHeight);

        var rs = ((AbstractSectionRenderer)this.sectionRenderer);
        GPUTiming.INSTANCE.marker("RO");
        rs.renderOpaque(viewport);
        var occlusionDebug = VoxyClient.getOcclusionDebugState();
        boolean culled = occlusionDebug != 0;
        if (occlusionDebug==0) {
            GPUTiming.INSTANCE.marker("I");
            culled = this.innerPrimaryWork(viewport, depthTexture);
            GPUTiming.INSTANCE.marker("PR");
        }
        this.lastFrameCulled = culled;

        //On reused frames the draw lists from the last culling pass are still valid: renderOpaque above already drew every
        // visible section, and there is nothing newly visible for the temporal pass
        if (culled) {
            if (occlusionDebug<=1) {
                TimingStatistics.G.start();
                rs.buildDrawCalls(viewport);
                TimingStatistics.G.stop();
            }

            GPUTiming.INSTANCE.marker("TP");
            rs.renderTemporal(viewport);
        }

        rs.postOpaquePreperation(viewport);

        me.cortex.voxy.client.compat.LodPipelineHooks.beforeTranslucent(
                this, viewport, this.properties.closerEqualDepthCompare());

        this.postOpaquePreTranslucent(viewport, sourceFrameBuffer);
        GPUTiming.INSTANCE.marker("RT");

        if (!this.deferTranslucency) {
            rs.renderTranslucent(viewport);
            this.afterTranslucent(viewport);
        }
        GPUTiming.INSTANCE.marker("FC");

        this.recordImage(viewport);//before finish: the ownership composite maps the screen into this image
        this.finishWithCallbacks(viewport, sourceFrameBuffer, srcWidth, srcHeight);
        glBindFramebuffer(GL_FRAMEBUFFER, sourceFrameBuffer);
    }

    /** API 5: the composite between the extensions' beforeComposite and afterComposite (GPU timers). */
    private void finishWithCallbacks(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        me.cortex.voxy.client.api.ext.LodShaderExtensions.beforeComposite();
        try {
            this.finish(viewport, sourceFrameBuffer, srcWidth, srcHeight);
        } finally {
            me.cortex.voxy.client.api.ext.LodShaderExtensions.afterComposite();
        }
    }

    private float lodToScreenScale = 1.0f;
    private boolean setupOwnership;
    private boolean setupPerPixel;

    /**
     * The composite decides vanilla/LOD ownership per screen pixel at the current frame too (circular transition on, no
     * refresh rate): every band pixel gets the guard depth and the LOD draws there, so the composite can hand water to
     * vanilla and blend it (see NormalRenderPipeline).
     */
    protected boolean perPixelComposite() {
        return false;
    }

    /** This frame's LOD translucents mark stencil bit 8 (the per-pixel composites read it through a mask). */
    public final boolean marksTranslucentStencil() {
        return this.setupOwnership || this.setupPerPixel;
    }

    /** LOD translucents just drew (full LOD frames only, before the image is recorded and composited). */
    protected void afterTranslucent(Viewport<?> viewport) {
    }

    // ---- LOD image reuse ("Reuse LODs while still") -------------------------------------------------------------
    //Bumped on every vanilla section upload (MixinRenderSectionManager): the stencil/depth ownership depends on it
    public static volatile int vanillaTerrainEpoch;
    //Diagnostics/benchmarks that must measure real LOD rendering switch reuse off while they run
    public static volatile boolean imageReuseSuspended;
    private static final long MAX_IMAGE_AGE_NANOS = 50_000_000L;//refresh >= 20 Hz: light, time of day, animated water
    private boolean imageValid;
    private int imageWidth, imageHeight, imageEpoch;
    private long imageNanos, imageStamp;
    private long frameStartNanos;
    private int imageFrames, imageReusedFrames;
    private long imageStatsNanos;
    private String imageStats = "";

    /** Pipelines whose finish() composites from images the LOD passes leave behind (not the Iris pipeline). */
    protected boolean supportsImageReuse() {
        return false;
    }

    private static long imageSettingsStamp() {
        var fade = LodBoundaryFade.getDistances();
        long stamp = fade.enabled() ? 1 : 0;
        stamp = stamp * 31 + Float.floatToIntBits(fade.fadeStart());
        stamp = stamp * 31 + Float.floatToIntBits(fade.fadeEnd());
        stamp = stamp * 31 + me.cortex.voxy.client.diag.DiagState.view;
        stamp = stamp * 31 + Float.floatToIntBits(me.cortex.voxy.client.VoxyCommands.perfDebugMode);
        stamp = stamp * 31 + Float.floatToIntBits(me.cortex.voxy.client.config.VoxyConfig.CONFIG.getDistantLeafCubeBlocks());
        stamp = stamp * 31 + (me.cortex.voxy.client.config.VoxyConfig.CONFIG.environmentalWaterCompatibility ? 1 : 0);
        stamp = stamp * 31 + Float.floatToIntBits(me.cortex.voxy.client.diag.CompositeDebug.coverageOverride);
        return stamp;
    }

    private boolean canReuseImage(Viewport<?> viewport) {
        return this.imageValid
                && this.reuseCulling//same camera, projection, size, vanilla section set and LOD settings
                && me.cortex.voxy.client.config.VoxyConfig.CONFIG.reuseLodImageWhenStill
                && this.supportsImageReuse()
                && !me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled()
                && VoxyClient.getOcclusionDebugState() == 0
                && this.imageWidth == viewport.width && this.imageHeight == viewport.height
                && this.imageEpoch == vanillaTerrainEpoch
                && System.nanoTime() - this.imageNanos < maxImageAgeNanos()
                && this.imageStamp == imageSettingsStamp()
                && !imageReuseSuspended
                && !me.cortex.voxy.client.compat.LodPipelineHooks.anyAnimating();//moving trains/contraptions
    }

    /**
     * Still-camera reuse limit. Animated LOD shader extensions (water shading, foliage sway) need a newer image: as often
     * as they ask ("LOD animation refresh": full; API 5 {@code animationRefreshHz}, every frame for API 4 extensions and
     * vertex motion), at most every 33 ms (capped); off keeps the old 50 ms. Never older than 50 ms.
     */
    private static long maxImageAgeNanos() {
        long wanted = me.cortex.voxy.client.api.ext.LodShaderExtensions.animationIntervalNanos();
        if (wanted < 0L) {
            return MAX_IMAGE_AGE_NANOS;
        }
        wanted = Math.min(wanted, MAX_IMAGE_AGE_NANOS);
        return switch (me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodAnimationRefresh) {
            case 1 -> Math.max(wanted, 33_000_000L);
            case 2 -> MAX_IMAGE_AGE_NANOS;
            default -> wanted;
        };
    }

    private void recordImage(Viewport<?> viewport) {
        this.imageValid = true;
        this.imageWidth = viewport.width;
        this.imageHeight = viewport.height;
        this.imageEpoch = vanillaTerrainEpoch;
        this.imageNanos = this.frameStartNanos != 0L ? this.frameStartNanos : System.nanoTime();
        this.imageStamp = imageSettingsStamp();
        this.imageMvp.set(viewport.MVP);
        this.imageCameraX = viewport.cameraX;
        this.imageCameraY = viewport.cameraY;
        this.imageCameraZ = viewport.cameraZ;
    }

    //Camera of the current LOD image (ownership composite: the screen is mapped into it, the LOD points moved from it)
    protected final Matrix4f imageMvp = new Matrix4f();
    protected double imageCameraX, imageCameraY, imageCameraZ;
    private final Matrix4f scratchInverse = new Matrix4f();
    private final org.joml.Vector4f scratchCorner = new org.joml.Vector4f();

    /**
     * Ownership mode: composite the last LOD image again (moved to the current camera) instead of rendering a new one.
     * With a refresh rate: while the image is younger than one refresh interval, the camera moved less than the edge
     * margin allows and the current view still lies inside the (overscanned) image. Without one (render scale only):
     * like the still-camera reuse, only for an unchanged camera.
     */
    private boolean canReprojectImage(Viewport<?> viewport) {
        var cfg = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        int hz = me.cortex.voxy.client.core.rendering.LodFrameShaping.refreshHz();
        if (!this.imageValid
                || VoxyClient.getOcclusionDebugState() != 0
                || this.imageWidth != viewport.width || this.imageHeight != viewport.height
                || this.imageStamp != imageSettingsStamp()
                //1.44.4: as the still-camera reuse: a vanilla section built or loaded since the image was drawn makes its
                // band mask and guard stale (water handed to vanilla there by the old mask showed as LOD water)
                || this.imageEpoch != vanillaTerrainEpoch
                //Benchmarks and diagnostics suspend reuse: they must measure rendered frames, reprojected ones included
                || imageReuseSuspended
                || me.cortex.voxy.client.compat.LodPipelineHooks.anyAnimating()) {
            return false;
        }
        long age = System.nanoTime() - this.imageNanos;
        if (hz <= 0) {
            return cfg.reuseLodImageWhenStill && !imageReuseSuspended && this.reuseCulling
                    && age < maxImageAgeNanos() && !this.nodeManager.hasPendingResults();
        }
        if (age >= 1_000_000_000L / hz) {
            return false;
        }
        double dx = viewport.cameraX - this.imageCameraX;
        double dy = viewport.cameraY - this.imageCameraY;
        double dz = viewport.cameraZ - this.imageCameraZ;
        double maxShift = me.cortex.voxy.client.core.rendering.LodFrameShaping.maxReprojectionShift(viewport.vanillaProjection.m11());
        if (dx * dx + dy * dy + dz * dz > maxShift * maxShift) {
            return false;
        }
        //Every screen corner must land inside the image
        this.scratchInverse.set(viewport.vanillaProjection).mul(viewport.modelView).invert();
        for (int corner = 0; corner < 4; corner++) {
            var c = this.scratchCorner.set((corner & 1) * 2 - 1, ((corner >> 1) & 1) * 2 - 1, 1.0f, 1.0f);
            this.scratchInverse.transform(c);
            c.set(c.x / c.w, c.y / c.w, c.z / c.w, 0.0f);
            this.imageMvp.transform(c);
            if (c.w <= 0.0f || Math.abs(c.x / c.w) > 1.0f || Math.abs(c.y / c.w) > 1.0f) {
                return false;
            }
        }
        return true;
    }

    //1.46.0: depth attachment of a framebuffer other than Minecraft's main target, cached per framebuffer and main target
    // size (a glGet every frame can stall threaded drivers)
    private int cachedDepthSourceFb = -1, cachedDepthSourceWidth = -1, cachedDepthSourceHeight = -1, cachedDepthSourceTex;

    /** Depth texture of the framebuffer LODs composite into: the main target's own field, else a cached lookup. */
    protected final int sourceDepthTexture(int sourceFrameBuffer) {
        var main = net.minecraft.client.Minecraft.getInstance().getMainRenderTarget();
        if (main.frameBufferId == sourceFrameBuffer && main.getDepthTextureId() > 0) {
            return main.getDepthTextureId();
        }
        if (sourceFrameBuffer != this.cachedDepthSourceFb || main.width != this.cachedDepthSourceWidth
                || main.height != this.cachedDepthSourceHeight || this.cachedDepthSourceTex == 0) {
            this.cachedDepthSourceTex = glGetNamedFramebufferAttachmentParameteri(sourceFrameBuffer,
                    GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            this.cachedDepthSourceFb = sourceFrameBuffer;
            this.cachedDepthSourceWidth = main.width;
            this.cachedDepthSourceHeight = main.height;
        }
        return this.cachedDepthSourceTex;
    }

    protected void initDepthStencil(Viewport<?> viewport, int sourceFrameBuffer, int targetFb,
                                    int srcWidth, int srcHeight, int width, int height) {
        glClearNamedFramebufferfi(targetFb, GL_DEPTH_STENCIL, 0, this.properties.clearDepth(), 1);
        // using blit to copy depth from mismatched depth formats is not portable so instead a full screen pass is performed for a depth copy
        // the mismatched formats in this case is the d32 to d24s8
        glBindFramebuffer(GL30.GL_FRAMEBUFFER, targetFb);

        //If pixel passes, update stencil to 0 and set depth to 0
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_ALWAYS);

        glEnable(GL_STENCIL_TEST);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        glStencilFunc(GL_ALWAYS, 0, 0xFF);
        glStencilMask(0xFF);


        LodBoundaryFade.Distances boundary = LodBoundaryFade.getDistances();
        boolean combinedPass = boundary.enabled() && this.combinedStencilSetup != null;
        (combinedPass ? this.combinedStencilSetup : this.depthStencilSetup).bind();
        int depthTexture = this.sourceDepthTexture(sourceFrameBuffer);
        glBindTextureUnit(0, depthTexture);
        glBindSampler(0, DEPTH_SAMPLER);
        glUniform2f(1,((float)width)/srcWidth, ((float)height)/srcHeight);

        INVERSE_MVP.set(viewport.vanillaProjection).mul(viewport.modelView).invert().getToAddress(SCRATCH);
        nglUniformMatrix4fv(2, 1, false, SCRATCH);
        if (me.cortex.voxy.client.diag.DepthCheck.pending()) {
            me.cortex.voxy.client.diag.DepthCheck.run(depthTexture, width, height, srcWidth, srcHeight, INVERSE_MVP, clipZeroToOne() != 0, boundary);
        }
        glUniform1i(12, clipZeroToOne());
        glUniform1f(13, this.lodToScreenScale);
        glUniform1i(14, this.setupOwnership ? 1 : this.setupPerPixel ? 2 : 0);
        glUniform1f(15, me.cortex.voxy.client.diag.CompositeDebug.coverageOverride);
        glUniform1f(6, boundary.fadeStart());
        glUniform1f(7, boundary.fadeEnd());
        int cameraBlockX = (int)Math.floor(viewport.cameraX);
        int cameraBlockY = (int)Math.floor(viewport.cameraY);
        int cameraBlockZ = (int)Math.floor(viewport.cameraZ);
        glUniform3i(8, cameraBlockX, cameraBlockY, cameraBlockZ);
        glUniform3f(9, (float)(viewport.cameraX - cameraBlockX),
                (float)(viewport.cameraY - cameraBlockY),
                (float)(viewport.cameraZ - cameraBlockZ));
        if (!combinedPass) glUniform1i(10, 0);
        glDepthMask(true);
        glColorMask(false,false,false,false);
        if (combinedPass) {
            viewport.MVP.getToAddress(SCRATCH);
            nglUniformMatrix4fv(11, 1, false, SCRATCH);
            this.combinedStencilSetup.blit();
        } else if (!this.setupOwnership) {//ownership: nothing is vanilla-owned, only the guard pass below writes
            this.depthStencilSetup.blit();
        }

        if (boundary.enabled() && !combinedPass) {
            //Keep a conservative vanilla depth for the transition pixels handed to the LOD, so a missing or coarser LOD
            // sample there cannot expose caves; only stencil bit 4 is written (vanilla geometry in the band, as the
            // combined pass does)
            glStencilFunc(GL_ALWAYS, 5, 0xFF);
            glStencilMask(0x04);
            glUniform1i(10, 1);
            viewport.MVP.getToAddress(SCRATCH);
            nglUniformMatrix4fv(11, 1, false, SCRATCH);
            this.depthStencilSetup.blit();
            glUniform1i(10, 0);
            glStencilMask(0xFF);
        }
        glDepthFunc(this.properties.closerEqualDepthCompare());
        glColorMask(true,true,true,true);

        //Make voxy terrain render only where there isnt mc terrain. Low two bits only: bit 4 marks vanilla geometry in
        // the band, bit 8 LOD translucents (MDICSectionRenderer), 3 the Create replacements
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        glStencilFunc(GL_EQUAL, 1, STENCIL_DRAW_MASK);
    }

    //GL_CLIP_DEPTH_MODE is GL_ZERO_TO_ONE (1) or the default GL_NEGATIVE_ONE_TO_ONE (0); -1 until first read. Global GL
    // state that nothing in 1.20.1 changes, so read once (a glGet every frame can stall threaded drivers)
    private static int clipZeroToOne = -1;

    public static int clipZeroToOne() {
        if (clipZeroToOne < 0) {
            clipZeroToOne = glGetInteger(GL_CLIP_DEPTH_MODE) == GL_ZERO_TO_ONE ? 1 : 0;
        }
        return clipZeroToOne;
    }

    /** Stencil test mask for LOD draws (value 1 = the LOD may draw). */
    public static final int STENCIL_DRAW_MASK = 0x03;
    /** Stencil bit: vanilla geometry beyond the transition start (setup_stencil_depth.frag). */
    public static final int STENCIL_VANILLA_IN_BAND = 0x04;
    /** Stencil bit: a LOD translucent surface drew here. */
    public static final int STENCIL_LOD_TRANSLUCENT = 0x08;

    private static final long SCRATCH = MemoryUtil.nmemAlloc(4*4*4);
    private static final Matrix4f INVERSE_MVP = new Matrix4f();
    protected static void transformBlitDepth(FullscreenBlit blitShader, int srcDepthTex, int dstFB, Viewport<?> viewport, Matrix4f targetTransform) {
        transformBlitDepth(blitShader, srcDepthTex, dstFB, viewport, targetTransform, 0.0f);
    }

    //lodDepthBias: blocks the written LOD depth is pulled towards the camera (circular handoff, see the blit shader)
    protected static void transformBlitDepth(FullscreenBlit blitShader, int srcDepthTex, int dstFB, Viewport<?> viewport, Matrix4f targetTransform, float lodDepthBias) {
        // at this point the dst frame buffer doesn't have a stencil attachment so we don't need to keep the stencil test on for the blit
        // in the worst case the dstFB does have a stencil attachment causing this pass to become 'corrupted'
        glDisable(GL_STENCIL_TEST);
        glBindFramebuffer(GL30.GL_FRAMEBUFFER, dstFB);

        blitShader.bind();
        glBindTextureUnit(0, srcDepthTex);
        viewport.MVP.invert(INVERSE_MVP).getToAddress(SCRATCH);
        nglUniformMatrix4fv(1, 1, false, SCRATCH);//inverse fromProjection
        targetTransform.getToAddress(SCRATCH);//new Matrix4f(tooProjection).mul(vp.modelView).get(data);
        nglUniformMatrix4fv(2, 1, false, SCRATCH);//tooProjection
        glUniform1i(10, clipZeroToOne());
        glUniform1f(11, lodDepthBias);

        glEnable(GL_DEPTH_TEST);
        blitShader.blit();
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_DEPTH_TEST);
    }

    //Set by the render system each frame: the previous culling pass is still valid for this frame's camera and scene
    private boolean reuseCulling;
    private boolean lastFrameCulled = true;

    public void setReuseCulling(boolean reuse) {
        this.reuseCulling = reuse;
    }

    /** Whether the last runPipeline ran the culling passes (false = the previous draw lists were reused). */
    public boolean lastFrameCulled() {
        return this.lastFrameCulled;
    }

    //Returns whether culling (HiZ + traversal) ran; node/geometry updates applied this frame always force it
    protected boolean innerPrimaryWork(Viewport<?> viewport, int depthBuffer) {
        boolean runCulling = !this.reuseCulling;
        boolean hizBuilt = false;

        do {
            TimingStatistics.main.stop();
            TimingStatistics.dynamic.start();

            TimingStatistics.D.start();
            //Tick download stream
            DownloadStream.INSTANCE.tick();
            TimingStatistics.D.stop();

            if (this.nodeManager.tick(this.traversal.getNodeBuffer(), this.nodeCleaner)) {
                runCulling = true;//Nodes or geometry changed: the old draw lists may reference stale sections
            }
            //glFlush();

            this.nodeCleaner.tick(this.traversal.getNodeBuffer());//Probably do this here??

            TimingStatistics.dynamic.stop();
            TimingStatistics.main.start();

            if (!runCulling) {
                return false;
            }

            if (!hizBuilt) {
                //Compute the mip chain
                viewport.hiZBuffer.buildMipChain(depthBuffer, viewport.width, viewport.height, this.fb.framebuffer.id);
                hizBuilt = true;
                //The frame counter only advances on culled frames, so "visible last frame" in the occlusion test
                // compares against the previous culling pass rather than a skipped frame
                viewport.frameId++;
            }

            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_PIXEL_BUFFER_BARRIER_BIT);

            TimingStatistics.F.start();
            this.traversal.doTraversal(viewport);
            TimingStatistics.F.stop();
        } while (this.frexStillHasWork.getAsBoolean());
        return true;
    }

    @Override
    protected void free0() {
        me.cortex.voxy.client.compat.distant.DistantBlockShader.onPipelineFreed(this);
        this.fb.free();
        if (this.extensionDepthCopy != null) {
            this.extensionDepthCopy.free();
            this.extensionDepthCopy = null;
        }
        if (this.sectionRenderer != null) {//Null when construction failed before the section renderer was attached
            this.sectionRenderer.free();
        }
        this.depthStencilSetup.delete();
        if (this.combinedStencilSetup != null) this.combinedStencilSetup.delete();
        super.free0();
    }

    public void addDebug(List<String> debug) {
        long now = System.nanoTime();
        if (now - this.imageStatsNanos > 1_000_000_000L) {
            this.imageStats = this.imageFrames == 0 ? "" : (this.ownershipMode() ? "LOD image reprojected: " : "LOD image reused: ")
                    + this.imageReusedFrames + "/" + this.imageFrames + " frames";
            this.imageFrames = 0;
            this.imageReusedFrames = 0;
            this.imageStatsNanos = now;
        }
        if (!this.imageStats.isEmpty()) debug.add(this.imageStats);
        this.sectionRenderer.addDebug(debug);
        this.traversal.addDebug(debug);
        RenderStatistics.addDebug(debug);
    }

    private me.cortex.voxy.client.core.gl.GlTexture extensionDepthCopy;

    /**
     * LOD shader extensions (REQUIRE_OPAQUE_DEPTH): a copy of the LOD depth after the opaque pass, so the translucent
     * pass can read the terrain behind water while depth testing against the original. Called by the section renderer
     * right before the translucent draw (once per rendered frame).
     */
    public int extensionOpaqueDepthTexture() {
        var source = this.fb.getDepthTex();
        if (source == null) return 0;
        int width = source.getWidth();
        int height = source.getHeight();
        if (this.extensionDepthCopy == null || this.extensionDepthCopy.getWidth() != width || this.extensionDepthCopy.getHeight() != height) {
            if (this.extensionDepthCopy != null) this.extensionDepthCopy.free();
            this.extensionDepthCopy = new me.cortex.voxy.client.core.gl.GlTexture().store(this.fb.getFormat(), 1, width, height);
            glTextureParameteri(this.extensionDepthCopy.id, GL_DEPTH_STENCIL_TEXTURE_MODE, GL_DEPTH_COMPONENT);
            glTextureParameteri(this.extensionDepthCopy.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(this.extensionDepthCopy.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        }
        glCopyImageSubData(source.id, GL_TEXTURE_2D, 0, 0, 0, 0,
                this.extensionDepthCopy.id, GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);
        return this.extensionDepthCopy.id;
    }

    //Binds the framebuffer and any other bindings needed for rendering
    public abstract void setupAndBindOpaque(Viewport<?> viewport);
    public abstract void setupAndBindTranslucent(Viewport<?> viewport);


    public void bindUniforms() {
        this.bindUniforms(-1);
    }

    public void bindUniforms(int index) {
    }

    public boolean hasTAA() {
        return false;
    }

    //null means no function, otherwise return the taa injection function
    public String taaFunction(String functionName) {
        return this.taaFunction(-1, functionName);
    }

    public String taaFunction(int uboBindingPoint, String functionName) {
        return null;
    }

    //null means dont transform the shader
    public String patchOpaqueShader(AbstractSectionRenderer<?,?> renderer, String input) {
        return null;
    }

    //Returning null means apply the same patch as the opaque
    public String patchTranslucentShader(AbstractSectionRenderer<?,?> renderer, String input) {
        return null;
    }

    //Null means no scaling factor
    public float[] getRenderScalingFactor() {return null;}

}
