package me.cortex.voxy.client.core;

import com.mojang.blaze3d.platform.GlConst;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;

import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.ViewportSelector;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.section.IUsesMeshlets;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.compat.bathymetry.BathymetryCompat;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;

import java.util.Arrays;
import java.util.List;

import static org.lwjgl.opengl.GL11.GL_VIEWPORT;
import static org.lwjgl.opengl.GL11.glEnable;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL11.glGetIntegerv;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30.glGetIntegeri;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_BINDING_ARB;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER_BINDING;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER_SIZE;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER_START;
import static org.lwjgl.opengl.GL32C.glGetInteger64i;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_DISPATCH_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_DISPATCH_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_SIZE;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_START;
import static org.lwjgl.opengl.GL45.glGetNamedFramebufferAttachmentParameteri;
import static org.lwjgl.opengl.GL45.glGetTextureLevelParameteri;

public class VoxyRenderSystem {
    private static final int SAVED_SSBO_BINDINGS = 16;
    private static final int[] SAVED_UBO_BINDINGS = {0, 1, 7};

    //One indexed buffer binding (SSBO/UBO), restored as a range when it was bound as one
    private record IndexedBinding(int target, int index, int buffer, long start, long size) {
        static IndexedBinding save(int target, int bindingQuery, int startQuery, int sizeQuery, int index) {
            int buffer = glGetIntegeri(bindingQuery, index);
            if (buffer == 0) {//Range queries only matter for a bound buffer (each glGet is a sync on threaded drivers)
                return new IndexedBinding(target, index, 0, 0, 0);
            }
            return new IndexedBinding(target, index, buffer,
                    glGetInteger64i(startQuery, index), glGetInteger64i(sizeQuery, index));
        }

        void restore() {
            if (this.buffer != 0 && this.size > 0) {
                glBindBufferRange(this.target, this.index, this.buffer, this.start, this.size);
            } else {
                glBindBufferBase(this.target, this.index, this.buffer);
            }
        }
    }

    private static final long[] MODEL_BAKE_BUDGET_LOW_FPS = {75_000L, 150_000L, 250_000L, 450_000L, 900_000L};
    private static final long[] MODEL_BAKE_BUDGET_BUSY = {150_000L, 300_000L, 500_000L, 750_000L, 1_200_000L};
    private static final long[] MODEL_BAKE_BUDGET_IDLE = {300_000L, 550_000L, 900_000L, 1_350_000L, 2_000_000L};
    private static final int[] TOP_LEVEL_NODE_PROCESS_RATE = {4, 8, 12, 24, 40};
    private final WorldEngine worldIn;


    private final ModelBakerySubsystem modelService;
    private final RenderGenerationService renderGen;
    private final IGeometryData geometryData;
    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;


    private final RenderDistanceTracker renderDistanceTracker;
    public ChunkBoundRenderer chunkBoundRenderer;

    private ViewportSelector<?> viewportSelector;

    private AbstractRenderPipeline pipeline;
    private final RenderProperties properties;
    private Viewport<?> pendingUnpatchedIrisViewport;
    private boolean shaderPassReady = true;
    //Set when the LOD pass or an automatic pipeline rebuild threw: LODs stay off (no per-frame retry, no crash) until an
    // explicit rebuild (renderer reload, shader pack reload, debug command)
    private volatile boolean renderFailed;

    // Fog parameters captured before modification by MixinFogRenderer, for Voxy's own fog pass
    private float capturedFogStart;
    private float capturedFogEnd;
    private boolean capturedFogRequired;
    private boolean capturedFogClosedIn;
    private final float[] capturedFogColor = new float[4];
    private final int[] setupDims = new int[4];
    private final int[] renderDims = new int[4];

    public void setCapturedFog(float fogStart, float fogEnd, float[] fogColor, boolean required) {
        this.setCapturedFog(fogStart, fogEnd, fogColor, required, false);
    }

    /**
     * @param closedIn another mod closed the terrain fog in (Forge fog event, e.g. Atmosphera's rain or sandstorm): the
     *                 LOD composite then uses exactly that start and end instead of NeoVoxy's optional LOD fog distance
     */
    public void setCapturedFog(float fogStart, float fogEnd, float[] fogColor, boolean required, boolean closedIn) {
        this.capturedFogStart = fogStart;
        this.capturedFogEnd = fogEnd;
        this.capturedFogRequired = required;
        this.capturedFogClosedIn = closedIn;
        System.arraycopy(fogColor, 0, this.capturedFogColor, 0, Math.min(4, fogColor.length));
    }

    /** The captured terrain fog was closed in by another mod (see {@link #setCapturedFog(float, float, float[], boolean, boolean)}). */
    public boolean isCapturedFogClosedIn() { return this.capturedFogClosedIn; }

    //1.46.1: how far another mod closed the terrain fog in (its end / vanilla's view distance, 1 = not at all) and how
    // much of that close-in MixinFogRenderer released because it is mild (0 = honoured exactly, 1 = clear air)
    private float capturedCloseIn = 1.0f;
    private float capturedCloseInRelease = 1.0f;

    public void setCapturedCloseIn(float closeIn, float release) {
        this.capturedCloseIn = closeIn;
        this.capturedCloseInRelease = release;
    }

    public float getCapturedCloseInRelease() { return this.capturedCloseInRelease; }

    /** F3: which fog the LODs get this frame. */
    public String capturedFogMode() {
        if (this.capturedFogRequired) return "required (vanilla)";
        if (this.capturedFogClosedIn) {
            return String.format("closed in x%.2f, released %.0f%%, same fog on LODs", this.capturedCloseIn,
                    this.capturedCloseInRelease * 100.0f);
        }
        if (this.capturedCloseIn < 0.999f) return String.format("closed in x%.2f, mild: clear air", this.capturedCloseIn);
        return "clear air";
    }

    /**
     * Unbinds texture units 0-15 after a LOD pass: NeoVoxy's 0-7 and the extensions' 8-15 (1.45.1: units 12-15 and
     * non-2D targets stayed bound, so Lumis's 3D volumes leaked into other mods' draws). Raw, every target and the
     * sampler of each unit; then GlStateManager's cache (2D, units 0-11) is put in step, since extensions bind with raw
     * GL the cache does not see. Leaves unit 11 active, as before.
     */
    private static void unbindTextureUnits() {
        for (int i = 0; i < 16; i++) {
            org.lwjgl.opengl.GL45C.glBindTextureUnit(i, 0);
            glBindSampler(i, 0);
        }
        for (int i = 0; i < 12; i++) {
            GlStateManager._activeTexture(GlConst.GL_TEXTURE0+i);
            GlStateManager._bindTexture(0);
        }
    }

    /** LOD rendering stopped after an error (until an explicit rebuild). */
    public boolean isRenderFailed() { return this.renderFailed; }

    public float getCapturedFogStart() { return this.capturedFogStart; }
    public float getCapturedFogEnd()   { return this.capturedFogEnd; }
    public boolean isCapturedFogRequired() { return this.capturedFogRequired; }
    public float[] getCapturedFogColor() { return this.capturedFogColor; }

    public static boolean visionEffectPresent() {
        var minecraft = Minecraft.getInstance();
        if (minecraft.gameRenderer == null) return false;
        return minecraft.gameRenderer.getMainCamera().getEntity()
                instanceof net.minecraft.world.entity.LivingEntity living
                && (living.hasEffect(net.minecraft.world.effect.MobEffects.BLINDNESS)
                || living.hasEffect(net.minecraft.world.effect.MobEffects.DARKNESS));
    }

    private static AbstractSectionRenderer.Factory<?,? extends IGeometryData> getRenderBackendFactory() {
        //TODO: need todo a thing where selects optimal section render based on if supports the pipeline and geometry data type
        return MDICSectionRenderer.FACTORY;
    }

    public VoxyRenderSystem(WorldEngine world, ServiceManager sm) {
        //Keep the world loaded, NOTE: this is done FIRST, to keep and ensure that even if the rest of loading takes more
        // than timeout, we keep the world acquired
        world.acquireRef();
        Logger.info("Creating Voxy render system");
        me.cortex.voxy.client.core.model.LodTintCache.clear();

        if (Minecraft.getInstance().options.renderDistance().get()<3) {
            String msg = "Voxy: Having a vanilla render distance of 2 can cause rare culling near the edge of your screen issues, please use 3 or more";
            Logger.warn(msg);
            Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal(msg), false);
        }

        //Fking HATE EVERYTHING AAAAAAAAAAAAAAAA
        int[] oldBufferBindings = new int[10];
        for (int i = 0; i < oldBufferBindings.length; i++) {
            oldBufferBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        }

        //Everything is built into locals as well so a failure part way through can tear down exactly what was created,
        // MixinLevelRenderer retries creation (e.g. with shaders disabled) so anything leaked here would be leaked twice
        ModelBakerySubsystem modelService = null;
        RenderGenerationService renderGen = null;
        GlBuffer geometryBuffer = null;
        IGeometryData geometryData = null;
        AsyncNodeManager nodeManager = null;
        NodeCleaner nodeCleaner = null;
        HierarchicalOcclusionTraverser traversal = null;
        try {
            //wait for opengl to be finished, this should hopefully ensure all memory allocations are free
            glFinish();
            glFinish();

            this.worldIn = world;

            this.properties = RenderProperties.getRenderProperties();
            //A coarsened precision measured under another pipeline (e.g. a shader pack) would linger for minutes
            me.cortex.voxy.client.core.rendering.LodGpuBudget.reset();
            //1.45.3: read the LOD shader extensions' build-time answers here, on the render thread, before the model bake
            // thread and the mesh workers start asking (they only ever see these answers; a GL call from an extension
            // on their threads aborted the process in 1.45.1)
            me.cortex.voxy.client.api.ext.LodShaderExtensions.beginBuild();
            var backendFactory = getRenderBackendFactory();
            {
                this.modelService = modelService = new ModelBakerySubsystem(world.getMapper());
                this.renderGen = renderGen = new RenderGenerationService(world, modelService, sm, IUsesMeshlets.class.isAssignableFrom(backendFactory.clz()));

                geometryBuffer = RenderResourceReuse.getOrCreateGeometryBuffer();
                //Section slots (metadata, visibility, slot bitset) scale with the geometry budget
                this.geometryData = geometryData = new BasicSectionGeometryData(
                        me.cortex.voxy.client.core.rendering.util.VramBudget.maxSectionCount(geometryBuffer.size()), geometryBuffer);

                this.nodeManager = nodeManager = new AsyncNodeManager(1 << 21, geometryData, renderGen);
                this.nodeCleaner = nodeCleaner = new NodeCleaner(nodeManager);
                this.traversal = traversal = new HierarchicalOcclusionTraverser(nodeManager, nodeCleaner, renderGen);
            }

            this.pipeline = RenderPipelineFactory.createPipeline(this.properties, nodeManager, nodeCleaner, traversal, this::frexStillHasWork);
            if (this.pipeline == null) {
                this.shaderPassReady = false;
            } else {
                this.pipeline.setupExtraModelBakeryData(modelService);//Configure the model service

                //Late stage traversal compile for shaders with taa
                traversal.lateStageCompile(this.pipeline);


                var sectionRenderer = backendFactory.create(this.pipeline, modelService.getStore(), geometryData);
                this.pipeline.setSectionRenderer(sectionRenderer);
                this.viewportSelector = new ViewportSelector<>(sectionRenderer::createViewport);
                this.shaderPassReady = true;
            }

            {
                int minSec = Minecraft.getInstance().level.getMinSection() >> 5;
                int maxSec = (Minecraft.getInstance().level.getMaxSection() - 1) >> 5;

                //Do some very cheeky stuff for MiB
                if (VoxyCommon.IS_MINE_IN_ABYSS) {//TODO: make this somehow configurable
                    minSec = -8;
                    maxSec = 7;
                }

                this.renderDistanceTracker = new RenderDistanceTracker(this.getTopLevelNodeProcessRate(),
                        minSec,
                        maxSec,
                        nodeManager::addTopLevel,
                        nodeManager::removeTopLevel);

                this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);
            }

            this.chunkBoundRenderer = this.pipeline == null ? null : new ChunkBoundRenderer(this.pipeline);
            if (this.chunkBoundRenderer != null) {
                this.chunkBoundRenderer.seedFromSodium();
            }

            //Only hook into the world and start the worker once nothing above can fail anymore
            world.setDirtyCallback(nodeManager::worldEvent);

            //Register the callback before taking the snapshot so a biome registered in between is not lost (duplicates are tolerated)
            world.getMapper().setBiomeCallback(modelService::addBiome);
            Arrays.stream(world.getMapper().getBiomeEntries()).forEach(modelService::addBiome);

            nodeManager.start();

            Logger.info("Voxy render system created with " + geometryData.getMaxCapacity() + " geometry capacity, using pipeline '" + (this.pipeline == null ? "pending" : this.pipeline.getClass().getSimpleName()) + "'");
        } catch (Throwable e) {
            //Tear down whatever was created in reverse order, then release the world last
            this.freeShaderPipelineObjects();
            releaseCoreComponents(world, modelService, renderGen, nodeManager, nodeCleaner, traversal, geometryData, geometryBuffer);
            world.releaseRef();
            throw e;
        }

        for (int i = 0; i < oldBufferBindings.length; i++) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, oldBufferBindings[i]);
        }

        unbindTextureUnits();
    }

    public void detachIrisTargets() {
        this.pendingUnpatchedIrisViewport = null;
        this.shaderPassReady = false;
        this.freeShaderPipelineObjects();
    }

    public void rebuildShaderPipeline() {
        this.renderFailed = false;//explicit rebuild: allow LODs again
        this.pendingUnpatchedIrisViewport = null;
        long[] sections = this.chunkBoundRenderer != null ? this.chunkBoundRenderer.snapshotSections() : null;
        this.freeShaderPipelineObjects();
        try {
            this.buildShaderPipeline(sections);
        } catch (Throwable t) {
            //A half-built pipeline (e.g. a shader pack's patched GLSL failed to compile) must not stay published. Never
            // rethrow: callers include Oculus's pipeline constructor, commands and tick handlers
            this.shaderPassReady = false;
            this.freeShaderPipelineObjects();
            this.disableAfterFailure("rebuilding the shader pipeline", t);
        }
    }

    private void buildShaderPipeline(long[] sections) {
        this.pipeline = RenderPipelineFactory.createPipeline(this.properties, this.nodeManager, this.nodeCleaner, this.traversal, this::frexStillHasWork);
        if (this.pipeline == null) {
            this.shaderPassReady = false;
            return;
        }
        this.pipeline.setupExtraModelBakeryData(this.modelService);
        this.traversal.lateStageCompile(this.pipeline);
        var sectionRenderer = getRenderBackendFactory().create(this.pipeline, this.modelService.getStore(), this.geometryData);
        this.pipeline.setSectionRenderer(sectionRenderer);
        this.viewportSelector = new ViewportSelector<>(sectionRenderer::createViewport);
        this.chunkBoundRenderer = new ChunkBoundRenderer(this.pipeline);
        if (sections == null) {
            //Iris reloads detach (and free) the previous bound renderer first, so there is nothing to carry over
            this.chunkBoundRenderer.seedFromSodium();
        } else {
            for (long pos : sections) {
                this.chunkBoundRenderer.addSection(pos);
            }
        }
        if (this.renderGen.updateWaterMerging()) {
            this.nodeManager.remeshAll();
        }
        this.shaderPassReady = true;
        Logger.info("Rebuilt Voxy shader pipeline as " + this.pipeline.getClass().getSimpleName());
    }

    private void freeShaderPipelineObjects() {
        if (this.chunkBoundRenderer != null) {
            try {
                this.chunkBoundRenderer.free();
            } catch (Exception e) {
                Logger.error("Error releasing chunk bound renderer", e);
            }
            this.chunkBoundRenderer = null;
        }
        if (this.viewportSelector != null) {
            try {
                this.viewportSelector.free();
            } catch (Exception e) {
                Logger.error("Error releasing viewport selector", e);
            }
            this.viewportSelector = null;
        }
        if (this.pipeline != null) {
            try {
                this.pipeline.free();
            } catch (Exception e) {
                Logger.error("Error releasing render pipeline", e);
            }
            this.pipeline = null;
        }
    }


    public Viewport<?> setupViewport(Matrix4fc vanillaProjection, Matrix4fc modelView, double cameraX, double cameraY, double cameraZ) {
        return this.setupViewport(vanillaProjection, modelView, 0, 0, cameraX, cameraY, cameraZ);
    }

    public Viewport<?> setupViewport(Matrix4fc vanillaProjection, Matrix4fc modelView, int capturedWidth, int capturedHeight, double cameraX, double cameraY, double cameraZ) {
        if (this.pipeline == null || this.viewportSelector == null || !this.shaderPassReady) {
            return null;
        }
        var viewport = this.getViewport();
        if (viewport == null) {
            return null;
        }

        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (((int)Math.floor(cameraX)>>4)+512)>>10;
            cameraX -= sector<<14;//10+4
            cameraY += (16+(256-32-sector*30))*16;
        }

        //cameraY += 100;
        me.cortex.voxy.client.core.rendering.LodFrameShaping.updateEngagement();
        var voxyProjection = computeProjectionMat(this.properties, vanillaProjection);
        //LOD refresh rate: the LOD image covers a slightly wider view so turning between refreshes stays inside it
        float overscan = this.lodFrameShapingActive() ? me.cortex.voxy.client.core.rendering.LodFrameShaping.overscanFactor() : 1.0f;
        if (overscan != 1.0f) {
            voxyProjection.scaleLocal(1.0f / overscan, 1.0f / overscan, 1.0f);//1.45.0: no scratch matrix
        }

        int width = capturedWidth;
        int height = capturedHeight;
        if (width <= 0 || height <= 0) {
            int[] dims = this.setupDims;//1.45.0: reused (render thread)
            glGetIntegerv(GL_VIEWPORT, dims);
            width = dims[2];
            height = dims[3];
            //1.45.1: cached by (FBO, viewport); this is the per-frame Embeddium path, it did 4 attachment glGets a frame.
            // The viewport and binding stay live queries: Oculus and Embeddium set both with raw GL calls.
            int[] fbSize = this.cachedColorAttachmentSize(GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), width, height);
            if (fbSize != null) {
                width = fbSize[0];
                height = fbSize[1];
            }
        }

        {//Apply render scaling factor
            var factor = this.pipeline.getRenderScalingFactor();
            if (factor != null) {
                width = (int) (width*factor[0]);
                height = (int) (height*factor[1]);
            }
        }
        if (width <= 0 || height <= 0) {
            // Oculus briefly exposes a zero-sized target while rebuilding it.
            return null;
        }
        boolean shaping = this.lodFrameShapingActive();
        if (shaping) {//same LOD target size as renderOpaqueNow, so buffers are not resized twice a frame
            float scale = me.cortex.voxy.client.core.rendering.LodFrameShaping.targetScale();
            width = Math.max(16, Math.round(width * scale));
            height = Math.max(16, Math.round(height * scale));
        }
        viewport.overscan = overscan;

        viewport
                .setVanillaProjection(vanillaProjection)
                .setProjection(voxyProjection)
                .setModelView(modelView)//copies it
                .setCamera(cameraX, cameraY, cameraZ)
                .setScreenSize(width, height)
                .update();

        //frameId is advanced by the pipeline only on frames that actually run culling (see AbstractRenderPipeline)

        return viewport;
    }

    public void renderOpaque(Viewport<?> viewport) {
        if (this.pipeline instanceof NormalRenderPipeline normal) {
            normal.cancelWaterBlend();
        }
        // Blindness and darkness deliberately remove distant terrain. Rendering
        // LOD behind vanilla's collapsed fog makes both effects ineffective.
        if (visionEffectPresent()) {
            this.pendingUnpatchedIrisViewport = null;
            return;
        }
        if (viewport == null) {
            return;
        }
        if (viewport.width <= 0 || viewport.height <= 0) {
            return;//Only render on valid viewport
        }
        if (this.renderFailed) {
            return;
        }
        if (!this.shaderPassReady || this.pipeline == null) {
            if (!IrisUtil.irisShaderPackEnabled()) {
                try {
                    this.rebuildShaderPipeline();
                } catch (Throwable t) {
                    this.disableAfterFailure("rebuilding the shader pipeline", t);
                    return;
                }
            }
        }
        if (this.pipeline == null || !this.shaderPassReady) {
            this.pendingUnpatchedIrisViewport = null;
            return;
        }
        if (IrisUtil.irisShaderPackEnabled() && this.pipeline instanceof NormalRenderPipeline) {
            this.pendingUnpatchedIrisViewport = viewport;
            return;
        }
        this.pendingUnpatchedIrisViewport = null;
        this.renderOpaqueNowContained(viewport);
    }

    private void renderOpaqueNowContained(Viewport<?> viewport) {
        me.cortex.voxy.client.diag.GlErrorCounter.enter();
        //Under Visus the raw GL of the LOD pass runs in a Visus GL scope, which puts back the state Minecraft and the
        // pack track whatever the pass did (#29). On plain Oculus this is false and the pass's own restore is all there is
        boolean glScope = IrisUtil.openGlScope();
        try {
            this.renderOpaqueNow(viewport);
        } catch (Throwable t) {
            this.disableAfterFailure("rendering LODs", t);
        } finally {
            if (glScope) {
                IrisUtil.closeGlScope();
            }
            me.cortex.voxy.client.diag.GlErrorCounter.exit("LOD frame");
        }
    }

    private void disableAfterFailure(String what, Throwable t) {
        this.renderFailed = true;
        this.shaderPassReady = false;
        this.pendingUnpatchedIrisViewport = null;
        //The failed frame unwound with timing samplers still running; resetSamplers would throw on every later frame
        TimingStatistics.abortAll();
        Logger.error("Voxy failed while " + what + "; LOD rendering is off until the renderer or shader pack reloads", t);
        try {
            var mc = Minecraft.getInstance();
            if (mc.gui != null) {
                mc.gui.getChat().addMessage(net.minecraft.network.chat.Component.literal(
                        "\u00a7cVoxy LOD rendering stopped after an error (see latest.log); reload the renderer (F3+A) to retry"));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Packs without {@code voxy.json} skip the gbuffer pass (shader fog would hide LODs)
     * and blit after Iris finishes, onto the Minecraft main target.
     */
    public void renderUnpatchedIrisFallback(Matrix4fc projection, Matrix4fc modelView, double cameraX, double cameraY, double cameraZ) {
        if (this.pendingUnpatchedIrisViewport == null || this.pipeline == null
                || !(this.pipeline instanceof NormalRenderPipeline) || !this.shaderPassReady) {
            this.pendingUnpatchedIrisViewport = null;
            return;
        }
        this.pendingUnpatchedIrisViewport = null;
        var main = Minecraft.getInstance().getMainRenderTarget();
        if (main == null || main.width <= 0 || main.height <= 0) {
            return;
        }
        main.bindWrite(false);
        Viewport<?> viewport = this.setupViewport(projection, modelView, cameraX, cameraY, cameraZ);
        if (viewport == null) {
            return;
        }
        this.renderOpaqueNowContained(viewport);
    }

    private void renderOpaqueNow(Viewport<?> viewport) {
        BathymetryCompat.clientTick();

        TimingStatistics.resetSamplers();

        TimingStatistics.all.start();
        GPUTiming.INSTANCE.marker("pre");//Start marker (state save)
        TimingStatistics.main.start();

        //TODO: optimize
        //Everything Voxy's pass rebinds is restored exactly (range included): SSBO 0-9 (own passes), 10+ (Iris pack SSBO
        // set) and 13-15 (bathymetry, translucent sort), UBO 0/1/7 and the indirect/parameter buffers. Leaving Voxy's
        // buffers there let a shader pack or AMDium run its next pass against them
        IndexedBinding[] oldBufferBindings = new IndexedBinding[SAVED_SSBO_BINDINGS + SAVED_UBO_BINDINGS.length];
        for (int i = 0; i < SAVED_SSBO_BINDINGS; i++) {
            oldBufferBindings[i] = IndexedBinding.save(GL_SHADER_STORAGE_BUFFER, GL_SHADER_STORAGE_BUFFER_BINDING,
                    GL_SHADER_STORAGE_BUFFER_START, GL_SHADER_STORAGE_BUFFER_SIZE, i);
        }
        for (int i = 0; i < SAVED_UBO_BINDINGS.length; i++) {
            oldBufferBindings[SAVED_SSBO_BINDINGS + i] = IndexedBinding.save(GL_UNIFORM_BUFFER, GL_UNIFORM_BUFFER_BINDING,
                    GL_UNIFORM_BUFFER_START, GL_UNIFORM_BUFFER_SIZE, SAVED_UBO_BINDINGS[i]);
        }
        int oldDrawIndirect = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        int oldDispatchIndirect = glGetInteger(GL_DISPATCH_INDIRECT_BUFFER_BINDING);
        int oldParameterBuffer = glGetInteger(GL_PARAMETER_BUFFER_BINDING_ARB);


        int oldFB = GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int boundFB = oldFB;

        int[] dims = this.renderDims;//1.45.0: reused (render thread)
        glGetIntegerv(GL_VIEWPORT, dims);
        try {
        int[] fbSize = this.cachedColorAttachmentSize(boundFB, dims[2], dims[3]);
        int drawW = fbSize != null ? fbSize[0] : dims[2];
        int drawH = fbSize != null ? fbSize[1] : dims[3];
        if (drawW <= 0 || drawH <= 0) {
            drawW = viewport.width;
            drawH = viewport.height;
        }
        //LOD refresh rate: the LOD passes run at the overscanned target size; the ownership composite maps it back onto
        // the drawW x drawH screen
        int lodW = drawW;
        int lodH = drawH;
        if (this.lodFrameShapingActive()) {
            float scale = me.cortex.voxy.client.core.rendering.LodFrameShaping.targetScale();
            lodW = Math.max(16, Math.round(drawW * scale));
            lodH = Math.max(16, Math.round(drawH * scale));
        }
        if (viewport.width != lodW || viewport.height != lodH) {
            viewport.setScreenSize(lodW, lodH).update();
        }

        glViewport(0, 0, lodW, lodH);

        //var target = DefaultTerrainRenderPasses.CUTOUT.getTarget();
        //boundFB = ((net.minecraft.client.texture.GlTexture) target.getColorAttachment()).getOrCreateFramebuffer(((GlBackend) RenderSystem.getDevice()).getFramebufferManager(), target.getDepthAttachment());
        if (boundFB == 0) {
            return;//Cannot source from the default framebuffer: skip the frame (state is restored below)
        }

        //this.autoBalanceSubDivSize();

        this.pipeline.preSetup(viewport);

        TimingStatistics.E.start();
        boolean chunkBounds = this.chunkBoundRenderer != null && (!VoxyClient.disableSodiumChunkRender())&&!IrisUtil.irisShadowActive()
                && !me.cortex.voxy.client.core.rendering.CullingDebug.disableChunkBoundMask;
        if (chunkBounds) {
            this.chunkBoundRenderer.update(viewport);//CPU side first: it feeds the culling stamp below
        }
        TimingStatistics.E.stop();


        GPUTiming.INSTANCE.marker("CB");
        //The entire rendering pipeline
        this.modelService.drainBlendPalette();
        //Standing still (same camera, projection, size, vanilla terrain and LOD data) the previous culling pass is reused:
        // HiZ, traversal, occlusion test and command generation are skipped and the last draw lists are redrawn
        long sceneStamp = this.cullingSceneStamp();
        boolean reuse = !VoxyClient.isFrexActive() && !me.cortex.voxy.client.core.rendering.CullingDebug.disableCullingReuse
                && viewport.canReuseCulling(sceneStamp);
        this.pipeline.setReuseCulling(reuse);
        //A reused LOD image only gets composited again: nothing reads the chunk-bound depth then, so skip drawing it
        if (!this.pipeline.decideImageReuse(viewport)) {
            TimingStatistics.E.start();
            if (chunkBounds) {
                this.chunkBoundRenderer.raster(viewport);
            } else {
                viewport.depthBoundingBuffer.clear(this.properties.inverseClearDepth());
            }
            TimingStatistics.E.stop();
        }
        if (chunkBounds) {
            this.chunkBoundRenderer.finishFrame();
        }
        this.pipeline.runPipeline(viewport, boundFB, drawW, drawH);
        if (this.pipeline.lastFrameCulled()) {
            viewport.markCulled(sceneStamp);
        } else {
            viewport.markCullingReused();
        }
        GPUTiming.INSTANCE.marker("post");


        TimingStatistics.main.stop();
        TimingStatistics.postDynamic.start();

        PrintfDebugUtil.tick();

        //As much dynamic runtime stuff here
        {
            //Tick upload stream (this is ok to do here as upload ticking is just memory management)
            UploadStream.INSTANCE.tick();

            this.nodeManager.flushDeferredRemeshes();
            this.renderDistanceTracker.setProcessRate(this.getTopLevelNodeProcessRate());
            while (this.renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ) && VoxyClient.isFrexActive());//While FF is active, run until everything is processed
            TimingStatistics.H.start();
            //Done here as is allows less gl state resetup
            do { this.modelService.tick(this.getModelBakeBudgetNanos()); } while (VoxyClient.isFrexActive() && !this.modelService.areQueuesEmpty());
            if (this.modelService.factory.consumeRemeshRequest()) {
                this.nodeManager.remeshAll();//Blended biome colours are baked into meshes
            }
            TimingStatistics.H.stop();
        }
        GPUTiming.INSTANCE.marker();
        TimingStatistics.postDynamic.stop();

        GPUTiming.INSTANCE.tick();
        me.cortex.voxy.client.core.rendering.LodGpuBudget.update(this.renderGen.getTaskCount() < 300);
        } finally {

        glBindFramebuffer(GlConst.GL_FRAMEBUFFER, oldFB);
        glViewport(dims[0], dims[1], dims[2], dims[3]);

        {//Reset state manager stuffs
            glUseProgram(0);
            glEnable(GL_DEPTH_TEST);
            glDisable(GL_STENCIL_TEST);

            GlStateManager._glBindVertexArray(0);//Clear binding

            unbindTextureUnits();

            IrisUtil.clearIrisSamplers();//Thanks iris (sigh)

            for (var binding : oldBufferBindings) {
                binding.restore();
            }
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, oldDrawIndirect);
            glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, oldDispatchIndirect);
            glBindBuffer(GL_PARAMETER_BUFFER_ARB, oldParameterBuffer);
        }

            //((SodiumShader) Iris.getPipelineManager().getPipelineNullable().getSodiumPrograms().getProgram(DefaultTerrainRenderPasses.CUTOUT).getInterface()).setupState(DefaultTerrainRenderPasses.CUTOUT, fogParameters);
        }

        TimingStatistics.all.stop();

        //TimingStatistics.I.start();
        //glFlush();
        //TimingStatistics.I.stop();

        /*
        TimingStatistics.F.start();
        this.postProcessing.setup(viewport.width, viewport.height, boundFB);
        TimingStatistics.F.stop();

        this.renderer.renderFarAwayOpaque(viewport, this.chunkBoundRenderer.getDepthBoundTexture());


        TimingStatistics.F.start();
        //Compute the SSAO of the rendered terrain, TODO: fix it breaking depth or breaking _something_ am not sure what
        this.postProcessing.computeSSAO(viewport.MVP);
        TimingStatistics.F.stop();

        TimingStatistics.G.start();
        //We can render the translucent directly after as it is the furthest translucent objects
        this.renderer.renderFarAwayTranslucent(viewport, this.chunkBoundRenderer.getDepthBoundTexture());
        TimingStatistics.G.stop();


        TimingStatistics.F.start();
        this.postProcessing.renderPost(viewport, matrices.projection(), boundFB);
        TimingStatistics.F.stop();
         */
    }

    /**
     * After vanilla translucent terrain (Sodium translucent pass): the smooth water handoff of the circular transition
     * (NormalRenderPipeline.renderWaterBlend). Every piece of GL state it touches is restored.
     */
    public void afterTranslucentTerrain() {
        if (!(this.pipeline instanceof NormalRenderPipeline normal) || !normal.waterBlendPending()
                || this.renderFailed || IrisUtil.irisShaderPackEnabled()) {
            return;
        }
        int program = glGetInteger(org.lwjgl.opengl.GL20C.GL_CURRENT_PROGRAM);
        int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int drawFb = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int[] viewportDims = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewportDims);
        boolean blend = glIsEnabled(GL_BLEND);
        int blendSrcRgb = glGetInteger(org.lwjgl.opengl.GL14C.GL_BLEND_SRC_RGB);
        int blendDstRgb = glGetInteger(org.lwjgl.opengl.GL14C.GL_BLEND_DST_RGB);
        int blendSrcAlpha = glGetInteger(org.lwjgl.opengl.GL14C.GL_BLEND_SRC_ALPHA);
        int blendDstAlpha = glGetInteger(org.lwjgl.opengl.GL14C.GL_BLEND_DST_ALPHA);
        boolean depthTest = glIsEnabled(GL_DEPTH_TEST);
        int depthFunc = glGetInteger(GL_DEPTH_FUNC);
        boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean stencil = glIsEnabled(GL_STENCIL_TEST);
        boolean cull = glIsEnabled(GL_CULL_FACE);
        int activeTexture = glGetInteger(org.lwjgl.opengl.GL13C.GL_ACTIVE_TEXTURE);
        int[] units = {0, 3, 4, 5};
        int[] textures = new int[units.length];
        int[] samplers = new int[units.length];
        for (int i = 0; i < units.length; i++) {
            org.lwjgl.opengl.GL13C.glActiveTexture(org.lwjgl.opengl.GL13C.GL_TEXTURE0 + units[i]);
            textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
            samplers[i] = glGetInteger(org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING);
        }
        int elementBuffer = glGetInteger(org.lwjgl.opengl.GL15C.GL_ELEMENT_ARRAY_BUFFER_BINDING);
        me.cortex.voxy.client.diag.GlErrorCounter.enter();
        try {
            glDisable(GL_CULL_FACE);
            normal.renderWaterBlend();
        } catch (Throwable t) {
            this.disableAfterFailure("blending LOD water", t);
        } finally {
            for (int i = 0; i < units.length; i++) {
                org.lwjgl.opengl.GL45C.glBindTextureUnit(units[i], textures[i]);
                glBindSampler(units[i], samplers[i]);
            }
            org.lwjgl.opengl.GL13C.glActiveTexture(activeTexture);
            glUseProgram(program);
            glBindVertexArray(vao);
            org.lwjgl.opengl.GL15C.glBindBuffer(org.lwjgl.opengl.GL15C.GL_ELEMENT_ARRAY_BUFFER, elementBuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFb);
            glViewport(viewportDims[0], viewportDims[1], viewportDims[2], viewportDims[3]);
            if (blend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            org.lwjgl.opengl.GL14C.glBlendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
            if (depthTest) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            glDepthFunc(depthFunc);
            glDepthMask(depthMask);
            if (stencil) glEnable(GL_STENCIL_TEST); else glDisable(GL_STENCIL_TEST);
            if (cull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            me.cortex.voxy.client.diag.GlErrorCounter.exit("water blend");
        }
    }

    //Everything outside the camera and the node manager that changes culling results
    private boolean lodFrameShapingActive() {
        return this.pipeline != null && this.pipeline.ownershipMode();
    }

    private long cullingSceneStamp() {
        var cfg = VoxyConfig.CONFIG;
        long stamp = this.chunkBoundRenderer != null ? this.chunkBoundRenderer.getChangeStamp() : 0;
        stamp = stamp * 31 + Float.floatToIntBits(me.cortex.voxy.client.core.rendering.LodGpuBudget.effectiveSubdivisionSize());
        //1.45.1: since 1.44.2 the budget acts through the distance falloff; a budget step must re-cull (and end reuse)
        stamp = stamp * 31 + Float.floatToIntBits(me.cortex.voxy.client.core.rendering.LodGpuBudget.extraFalloff());
        stamp = stamp * 31 + Float.floatToIntBits(cfg.sectionRenderDistance);
        stamp = stamp * 31 + cfg.lodDistanceFalloff;
        stamp = stamp * 31 + cfg.hiddenLodCoarsening;
        stamp = stamp * 31 + (me.cortex.voxy.client.core.rendering.CullingDebug.disableChunkBoundMask ? 1 : 0);
        return stamp;
    }

    private long getModelBakeBudgetNanos() {
        int pressure = VoxyConfig.CONFIG.getRenderPressureLevel();
        int fps = Minecraft.getInstance().getFps();
        if (fps <= 0) fps = 60;
        //Meshes that hit an unbaked model are requeued until it uploads, so a big mesh backlog plus pending bakes means
        // the bakery is the bottleneck: step the budget up instead of down (cutting it here starved first-join meshing)
        boolean meshesWaitingOnModels = this.renderGen.getTaskCount() > 0 && !this.modelService.areQueuesEmpty();
        if (fps < 40) return meshesWaitingOnModels ? MODEL_BAKE_BUDGET_BUSY[pressure] : MODEL_BAKE_BUDGET_LOW_FPS[pressure];
        if (fps < 55) return meshesWaitingOnModels ? MODEL_BAKE_BUDGET_IDLE[pressure] : MODEL_BAKE_BUDGET_BUSY[pressure];
        return MODEL_BAKE_BUDGET_IDLE[pressure];
    }

    private int getTopLevelNodeProcessRate() {
        return TOP_LEVEL_NODE_PROCESS_RATE[VoxyConfig.CONFIG.getRenderPressureLevel()];
    }



    private void autoBalanceSubDivSize() {
        //only increase quality while there are very few mesh queues, this stops,
        // e.g. while flying and is rendering alot of low quality chunks
        boolean canDecreaseSize = this.renderGen.getTaskCount() < 300;
        int MIN_FPS = 55;
        int MAX_FPS = 65;
        float INCREASE_PER_SECOND = 60;
        float DECREASE_PER_SECOND = 30;
        //Auto fps targeting
        if (Minecraft.getInstance().getFps() < MIN_FPS) {
            VoxyConfig.CONFIG.subDivisionSize = Math.min(VoxyConfig.CONFIG.subDivisionSize + INCREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), VoxyConfig.MAX_SUBDIVISION_SIZE);
        }

        if (MAX_FPS < Minecraft.getInstance().getFps() && canDecreaseSize) {
            VoxyConfig.CONFIG.subDivisionSize = Math.max(VoxyConfig.CONFIG.subDivisionSize - DECREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), VoxyConfig.MIN_SUBDIVISION_SIZE);
        }
    }

    public static float getRenderDistance() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance()*16;
    }

    /*
    private static float getGameFoV() {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        return gameRenderer.getMainCamera().getFov();
    }

    private static Matrix4f makeProjectionMatrix(float near, float far) {
        //TODO: use the existing projection matrix use mulLocal by the inverse of the projection and then mulLocal our projection

        var projection = new Matrix4f();
        var client = Minecraft.getInstance();
        projection.setPerspective(getGameFoV() * 0.01745329238474369f,
                (float) client.getWindow().getWidth() / (float)client.getWindow().getHeight(),
                near, far);
        return projection;
    }

    //TODO: Make a reverse z buffer
    private static Matrix4f computeProjectionMat(Matrix4fc base) {
        //THis is a wild and insane problem to have
        // at short render distances the vanilla terrain doesnt end up covering the 16f near plane voxy uses
        // meaning that it explodes (due to near plane clipping).. _badly_ with the rastered culling being wrong in rare cases for the immediate
        // sections rendered after the vanilla render distance
        float nearVoxy = getRenderDistance()<=32.0f?8f:16f;
        nearVoxy = VoxyClient.disableSodiumChunkRender()?0.1f:nearVoxy;

        return base.mulLocal(
                Minecraft.getInstance().gameRenderer.getGameRenderState().levelRenderState.cameraRenderState.projectionMatrix.invert(new Matrix4f()),
                new Matrix4f()
        ).mulLocal(makeProjectionMatrix(nearVoxy, 16*3000));
    }*/

    private static final Matrix4f PROJECTION_SCRATCH = new Matrix4f();
    private static Matrix4f computeProjectionMat(RenderProperties properties, Matrix4fc base) {

        //this jank is to capture the extra crap they inject like viewbobbing
        var rawMCProj = RenderSystem.getProjectionMatrix();
        var extraProjection = rawMCProj.invert(new Matrix4f()).mul(base);

        float near = getRenderDistance()<=32.0f?8f:16f;
        near = VoxyClient.disableSodiumChunkRender()?0.1f:near;

        float far = 16*3000;

        /* jank way of just modifying the base raw
        if (true) {
            return new Matrix4f(base)
                    .m22((far + near) / (near - far))
                    .m32((far+far) * near / (near - far));
        }*/

        //Flip near and far on reverse depth
        if (properties.isReverseZ()) {
            float tmp = near;
            near = far;
            far = tmp;
        }

        //The temporary is a render-thread scratch; the result stays a fresh matrix (Viewport keeps the reference)
        return extraProjection.mulLocal(
                PROJECTION_SCRATCH.set(rawMCProj)
                .m22((properties.isZero2One()?far:(far+near)) / (near - far))
                .m32((properties.isZero2One()?far:(far+far)) * near / (near - far))
        );
    }

    private boolean frexStillHasWork() {
        if (!VoxyClient.isFrexActive()) {
            return false;
        }
        //If frex is running we must tick everything to ensure correctness
        UploadStream.INSTANCE.tick();
        //Done here as is allows less gl state resetup
        this.modelService.tick(100_000_000);
        GL11.glFinish();
        return this.nodeManager.hasWork() || this.nodeManager.hasDeferredRemeshes() || this.renderGen.getTaskCount()!=0 || !this.modelService.areQueuesEmpty();
    }

    public void setRenderDistance(float renderDistance) {
        this.renderDistanceTracker.setRenderDistance((int) Math.ceil(renderDistance+1));//the +1 is to cover the outer ring of chunks when rendering a circle
    }

    public Viewport<?> getViewport() {
        if (this.viewportSelector == null || IrisUtil.irisShadowActive()) {
            return null;
        }
        return this.viewportSelector.getViewport();
    }

    //Last framebuffer size lookup (4 glGets): a resize changes the viewport too, so the key includes it
    private int sizeCacheFb = -1, sizeCacheVpW = -1, sizeCacheVpH = -1;
    private int[] sizeCacheResult;

    private int[] cachedColorAttachmentSize(int framebuffer, int viewportWidth, int viewportHeight) {
        if (framebuffer != this.sizeCacheFb || viewportWidth != this.sizeCacheVpW || viewportHeight != this.sizeCacheVpH) {
            this.sizeCacheResult = colorAttachmentSize(framebuffer);
            this.sizeCacheFb = framebuffer;
            this.sizeCacheVpW = viewportWidth;
            this.sizeCacheVpH = viewportHeight;
        }
        return this.sizeCacheResult;
    }

    private static int[] colorAttachmentSize(int framebuffer) {
        if (framebuffer == 0) {
            return null;
        }
        try {
            int type = glGetNamedFramebufferAttachmentParameteri(framebuffer, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            if (type != GL_TEXTURE) {
                return null;
            }
            int tex = glGetNamedFramebufferAttachmentParameteri(framebuffer, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            if (tex == 0) {
                return null;
            }
            int width = glGetTextureLevelParameteri(tex, 0, GL_TEXTURE_WIDTH);
            int height = glGetTextureLevelParameteri(tex, 0, GL_TEXTURE_HEIGHT);
            if (width <= 0 || height <= 0) {
                return null;
            }
            return new int[]{width, height};
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Remesh every loaded LOD section without touching baked models. */
    public int debugRemeshAll() {
        return this.nodeManager.remeshAll();
    }

    /** Debug: write the LOD model atlas and the bakery's block-atlas snapshot to PNGs. */
    public String debugDumpModels(java.nio.file.Path dir) throws java.io.IOException {
        return this.modelService.factory.debugDump(dir);
    }

    public void addDebugInfo(List<String> debug) {
        debug.add("Buf/Tex [#/Mb]: [" + GlBuffer.getCount() + "/" + (GlBuffer.getTotalSize()/1_000_000) + "],[" + GlTexture.getCount() + "/" + (GlTexture.getEstimatedTotalSize()/1_000_000)+"]");
        {
            this.modelService.addDebugData(debug);
            this.renderGen.addDebugData(debug);
            this.nodeManager.addDebug(debug);
            if (this.pipeline != null) {
                this.pipeline.addDebug(debug);
            }
        }
        {
            TimingStatistics.update();
            debug.add("Voxy frame runtime (millis): " + TimingStatistics.dynamic.pVal() + ", " + TimingStatistics.main.pVal()+ ", " + TimingStatistics.postDynamic.pVal()+ ", " + TimingStatistics.all.pVal());
            debug.add("Extra time: " + TimingStatistics.A.pVal() + ", " + TimingStatistics.B.pVal() + ", " + TimingStatistics.C.pVal() + ", " + TimingStatistics.D.pVal());
            debug.add("Extra 2 time: " + TimingStatistics.E.pVal() + ", " + TimingStatistics.F.pVal() + ", " + TimingStatistics.G.pVal() + ", " + TimingStatistics.H.pVal() + ", " + TimingStatistics.I.pVal());
        }
        debug.add("Voxy fog: " + this.capturedFogMode());
        debug.add(GPUTiming.INSTANCE.getDebug());
        String budgetLine = me.cortex.voxy.client.core.rendering.LodGpuBudget.debugLine();
        if (budgetLine != null) debug.add(budgetLine);
        PrintfDebugUtil.addToOut(debug);
    }

    public void shutdown() {
        this.pendingUnpatchedIrisViewport = null;
        me.cortex.voxy.client.core.model.LodTintCache.clear();
        Logger.info("Flushing download stream");
        runTeardownStep("flushing download stream", DownloadStream.INSTANCE::flushWaitClear);
        Logger.info("Shutting down rendering");
        releaseCoreComponents(this.worldIn, this.modelService, this.renderGen, this.nodeManager, this.nodeCleaner, this.traversal, this.geometryData, null);

        Logger.info("Shutting down render pipeline");
        this.freeShaderPipelineObjects();//Chunk bound renderer, viewport selector and pipeline, each guarded individually



        Logger.info("Flushing download stream");
        runTeardownStep("flushing download stream", DownloadStream.INSTANCE::flushWaitClear);

        //Release hold on the world
        runTeardownStep("releasing world ref", this.worldIn::releaseRef);
        Logger.info("Render shutdown completed");
    }

    //Tears down the core (non pipeline) components, shared by shutdown() and a failed constructor, so any argument may be null.
    // Each step is isolated so one failure doesn't leak everything after it
    private static void releaseCoreComponents(WorldEngine world, ModelBakerySubsystem modelService, RenderGenerationService renderGen,
                                              AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal,
                                              IGeometryData geometryData, GlBuffer looseGeometryBuffer) {
        //Stop world events feeding new work in first
        runTeardownStep("clearing world dirty callback", () -> world.setDirtyCallback(null));
        runTeardownStep("clearing mapper biome callback", () -> world.getMapper().setBiomeCallback(null));
        runTeardownStep("clearing mapper state callback", () -> world.getMapper().setStateCallback(null));

        //Join the mesh workers BEFORE stopping the node manager, so no worker can submit a result into a stopped manager
        if (renderGen != null) runTeardownStep("shutting down render generation service", renderGen::shutdown);
        if (nodeManager != null) runTeardownStep("stopping async node manager", nodeManager::stop);
        //Mesher threads queue model bakes, so the model service goes after them
        if (modelService != null) runTeardownStep("shutting down model bakery", modelService::shutdown);
        if (traversal != null) runTeardownStep("releasing traversal", traversal::free);
        if (nodeCleaner != null) runTeardownStep("releasing node cleaner", nodeCleaner::free);
        if (geometryData != null) {
            runTeardownStep("releasing geometry data", () -> {
                geometryData.free();
                if (((BasicSectionGeometryData)geometryData).isExternalGeometryBuffer) {
                    RenderResourceReuse.giveBackGeometryBuffer(((BasicSectionGeometryData)geometryData).getGeometryBuffer());
                }
            });
        } else if (looseGeometryBuffer != null) {//Geometry data construction failed after the buffer was handed out
            RenderResourceReuse.giveBackGeometryBuffer(looseGeometryBuffer);
        }
        //Ramp grids belong to the geometry's sections, so they go with it (not with the rebuildable shader pipeline)
        runTeardownStep("releasing bathymetry ramps", me.cortex.voxy.client.compat.bathymetry.BathymetryRampManager.INSTANCE::free);
    }

    private static void runTeardownStep(String what, Runnable step) {
        try {
            step.run();
        } catch (Exception e) {
            Logger.error("Error " + what, e);
        }
    }

    public WorldEngine getEngine() {
        return this.worldIn;
    }

    public ModelBakerySubsystem getModelService() {
        return this.modelService;
    }

    public me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager getNodeManager() {
        return this.nodeManager;
    }
}
