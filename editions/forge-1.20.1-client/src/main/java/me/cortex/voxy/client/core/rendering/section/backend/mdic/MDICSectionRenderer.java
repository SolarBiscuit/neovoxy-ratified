package me.cortex.voxy.client.core.rendering.section.backend.mdic;


import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.api.ext.LodShaderExtensions;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.LightMapHelper;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.compat.bathymetry.BathymetryConfigBridge;
import me.cortex.voxy.client.compat.bathymetry.BathymetryRampManager;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.glMultiDrawElementsIndirectCountARB;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.GL_ELEMENT_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL33.GL_SRC1_COLOR;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.opengl.GL45.glBindTextureUnit;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;

/** 1.20.1 Forge 的 MDIC 区段渲染器；间接命令分区必须与 compute shader 对齐。 */
public class MDICSectionRenderer extends AbstractSectionRenderer<MDICViewport, BasicSectionGeometryData> {
    public static final Factory<MDICViewport, BasicSectionGeometryData> FACTORY = AbstractSectionRenderer.Factory.create(MDICSectionRenderer.class);

    // 三类间接命令的容量和偏移由 GPU 生成器共同约定。
    public static final int OPAQUE_DRAW_COUNT = 400_000;
    public static final int TRANSLUCENT_DRAW_COUNT = 100_000;
    //Same as the opaque region: turning around (or a wide FOV) makes most of the view newly visible in one frame, and
    // commands past a 100k region were dropped, leaving parts of the distant LODs missing for that frame
    public static final int TEMPORAL_DRAW_COUNT = 400_000;
    private static final int TRANSLUCENT_OFFSET = OPAQUE_DRAW_COUNT;
    private static final int TEMPORAL_OFFSET = TRANSLUCENT_OFFSET + TRANSLUCENT_DRAW_COUNT;
    private static final int STATISTICS_BUFFER_BINDING = 8;
    private final Shader terrainShader;
    private final Shader translucentTerrainShader;
    //LOD shader extensions compiled into the terrain shaders (premultiplied translucent blending, opaque depth copy)
    private final boolean extensionsCompiled;
    private final boolean extensionOpaqueDepth;
    private final boolean extensionDualSource;
    //Translucent output is premultiplied only when an extension adds fragment code (quads.frag VOXY_EXT_FRAGMENT)
    private final boolean extensionPremultiplied;
    private static final int EXT_OPAQUE_DEPTH_UNIT = 7;
    private final Matrix4f uniformMatrix = new Matrix4f();//render thread only (uploadUniformBuffer)

    private final Shader commandGenShader = Shader.make()
            .define("TRANSLUCENT_WRITE_BASE", 1024)
            .define("TEMPORAL_OFFSET", TEMPORAL_OFFSET)
            //Region sizes so cmdgen never writes past a region (or the end of drawCallBuffer)
            .define("OPAQUE_DRAW_COUNT", OPAQUE_DRAW_COUNT)
            .define("TRANSLUCENT_DRAW_COUNT", TRANSLUCENT_DRAW_COUNT)
            .define("TEMPORAL_DRAW_COUNT", TEMPORAL_DRAW_COUNT)

            .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)
            .define("BATHYMETRY_DRAW_BINDING", 13)
            .define("BATHYMETRY_SECTION_BINDING", 14)

            .defineIf("HAS_STATISTICS", RenderStatistics.enabled)
            .defineIf("STATISTICS_BUFFER_BINDING", RenderStatistics.enabled, STATISTICS_BUFFER_BINDING)
            .defineIf("DEBUG_NO_RASTER_CULL", me.cortex.voxy.client.core.rendering.CullingDebug.disableRasterCull)

            .add(ShaderType.COMPUTE, "voxy:lod/gl46/cmdgen.comp")
            .compile();

    private final Shader prepShader = Shader.make()
            .add(ShaderType.COMPUTE, "voxy:lod/gl46/prep.comp")
            .compile();

    private final Shader cullShader;

    private final Shader prefixSumShader = Shader.make()
            //Use subgroup prefix sum if possible otherwise use dodgy... slow prefix sum
            .add(ShaderType.COMPUTE, Capabilities.INSTANCE.subgroup?"voxy:util/prefixsum/inital3.comp":"voxy:util/prefixsum/simple.comp")
            .define("IO_BUFFER", 0)
            .compile();

    private final Shader translucentGenShader = Shader.make()
            .add(ShaderType.COMPUTE, "voxy:lod/gl46/buildtranslucents.comp")
            .define("TRANSLUCENT_WRITE_BASE", 1024)//The size of the prefix sum array
            .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5)
            .define("TRANSLUCENT_OFFSET", TRANSLUCENT_OFFSET)
            .define("TRANSLUCENT_DRAW_COUNT", TRANSLUCENT_DRAW_COUNT)

            .compile();

    private static final int LEAF_ROTATIONS_OFFSET = 208;//bindings.glsl SceneUniform.leafRotations, 1536 of the 1776 bytes used
    private final GlBuffer uniform = new GlBuffer(2048).zero();
    private final GlBuffer distanceCountBuffer = new GlBuffer(1024 * 4 + TRANSLUCENT_DRAW_COUNT * 4).zero();

    // 调试统计只在开关开启时读取，但缓冲大小固定以保持 shader ABI。
    private final GlBuffer statisticsBuffer = new GlBuffer(1024).zero();

    private final AbstractRenderPipeline pipeline;
    private final float fluidDatumY;
    public MDICSectionRenderer(AbstractRenderPipeline pipeline, ModelStore modelStore, BasicSectionGeometryData geometryData) {
        super(pipeline.properties, modelStore, geometryData);
        this.pipeline = pipeline;
        LeafRotations.write(UploadStream.INSTANCE.upload(this.uniform, LEAF_ROTATIONS_OFFSET, LeafRotations.STD140_BYTES));
        UploadStream.INSTANCE.commit();
        var level = Minecraft.getInstance().level;
        this.fluidDatumY = level == null ? -1.0e9f : level.getSeaLevel() - (7.0f / 64.0f);
        //The pipeline can be used to transform the renderer in abstract ways

        //LOD shader extensions (api.ext): compiled in when active; if their code does not compile, the terrain shaders are
        // built again without them so LODs never break. Extensions without statements are left out (AMD crash guard,
        // LodShaderExtensions.glsl)
        boolean extensions = LodShaderExtensions.active() && LodShaderExtensions.hasStatements();
        Shader[] terrain;
        try {
            terrain = this.compileTerrainShaders(pipeline, extensions);
        } catch (RuntimeException e) {
            if (!extensions) throw e;
            terrain = this.compileWithoutBrokenExtensions(pipeline, e);
            extensions = terrain != null;
            if (terrain == null) {
                terrain = this.compileTerrainShaders(pipeline, false);
            }
        }
        this.terrainShader = terrain[0];
        this.translucentTerrainShader = terrain[1];
        this.extensionsCompiled = extensions;
        this.extensionOpaqueDepth = extensions && LodShaderExtensions.requires(LodShaderExtensions.REQUIRE_OPAQUE_DEPTH);
        this.extensionPremultiplied = extensions;//both hooks always run (LodShaderExtensions.addDefines)
        this.extensionDualSource = this.extensionPremultiplied && me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodExtDualSource;

        if (this.pipeline.hasTAA()) {
            this.cullShader = Shader.make()
                    .apply(this.properties::apply)
                    .addSource(ShaderType.VERTEX, ShaderLoader.parse("voxy:lod/gl46/cull/raster.vert")+"\n\n\n\n"+pipeline.taaFunction("getTAA"))
                    .define("TAA")
                    .add(ShaderType.FRAGMENT, "voxy:lod/gl46/cull/raster.frag")
                    .compile();
        } else {
            this.cullShader = Shader.make()
                    .apply(this.properties::apply)
                    .add(ShaderType.VERTEX, "voxy:lod/gl46/cull/raster.vert")
                    .add(ShaderType.FRAGMENT, "voxy:lod/gl46/cull/raster.frag")
                    .compile();
        }
    }

    /**
     * 1.45.1: the terrain shaders did not compile with every extension's code. With more than one extension, each is
     * compiled on its own and the ones that fail alone are disabled, then the rest are compiled together again. Returns
     * null (and reports the failure, which turns all extensions off until the next rebuild request) when that is not
     * enough, for example when two extensions only clash together.
     */
    private Shader[] compileWithoutBrokenExtensions(AbstractRenderPipeline pipeline, RuntimeException failure) {
        var ids = LodShaderExtensions.statementIds();
        if (ids.size() > 1) {
            for (String id : ids) {
                LodShaderExtensions.isolateForCompile(id);
                try {
                    Shader[] alone = this.compileTerrainShaders(pipeline, true);
                    alone[0].free();
                    alone[1].free();
                } catch (RuntimeException e) {
                    LodShaderExtensions.disable(id, "its LOD shader code does not compile", e);
                } finally {
                    LodShaderExtensions.isolateForCompile(null);
                }
            }
            if (LodShaderExtensions.active() && LodShaderExtensions.hasStatements()) {
                try {
                    return this.compileTerrainShaders(pipeline, true);
                } catch (RuntimeException e) {
                    failure = e;
                }
            } else if (LodShaderExtensions.statementIds().size() < ids.size()) {
                return null;//every extension with statements was disabled on its own: nothing left to compile in
            }
        }
        LodShaderExtensions.reportCompileFailure(failure);
        return null;
    }

    private Shader[] compileTerrainShaders(AbstractRenderPipeline pipeline, boolean extensions) {
        String vertex = ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
        String taa = pipeline.taaFunction("taaShift");
        if (taa != null) {
            vertex += "\n"+taa;//inject it at the end
        }
        var builder = Shader.make()
                .apply(this.properties::apply)
                .defineIf("TAA_PATCH", taa != null)
                .defineIf("DEBUG_RENDER", false)
                //SSAO off: nothing reads the metadata in the opaque alpha, write coverage 1 like ssao.comp's output
                .defineIf("OPAQUE_ALPHA_ONE", me.cortex.voxy.client.config.VoxyConfig.CONFIG.getSSAOMode() == me.cortex.voxy.client.core.SSAO.SSAOMode.OFF)

                //.defineIf("USE_NV_JANK", Capabilities.INSTANCE.isNvidia)//TODO: fix use capability to try compile the jank thing to see if it can be and use that

                //.defineIf("USE_NV_BARRY", Capabilities.INSTANCE.nvBarryCoords)

                .replace("//@VOXY_EXT_CODE", extensions ? LodShaderExtensions.glsl() : "")
                .addSource(ShaderType.VERTEX, vertex);
        boolean dualSource = me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodExtDualSource;
        if (extensions) {
            LodShaderExtensions.addDefines(builder::define, false, dualSource);
        }

        //Apply per face tinting
        addDirectionalFaceTint(builder, Minecraft.getInstance().level);

        String frag = ShaderLoader.parse("voxy:lod/gl46/quads.frag");

        String opaqueFrag = pipeline.patchOpaqueShader(this, frag);
        opaqueFrag = opaqueFrag==null?frag:opaqueFrag;

        //TODO: find a more robust/nicer way todo this
        Shader opaque = tryCompilePatchedOrNormal(builder, opaqueFrag, frag);

        String translucentFrag = pipeline.patchTranslucentShader(this, frag);
        translucentFrag = translucentFrag==null?frag:translucentFrag;

        builder.define("TRANSLUCENT");
        if (extensions) {
            LodShaderExtensions.addDefines(builder::define, true, dualSource);
        }
        try {
            return new Shader[] {opaque, tryCompilePatchedOrNormal(builder, translucentFrag, frag)};
        } catch (RuntimeException e) {
            opaque.free();
            throw e;
        }
    }

    private void uploadUniformBuffer(MDICViewport viewport) {
        //1.48.0 (M6): the leaf rotations in the middle of the block never change and are written once (constructor)
        long ptr = UploadStream.INSTANCE.upload(this.uniform, 0, LEAF_ROTATIONS_OFFSET);
        final long start = ptr;

        var mat = this.uniformMatrix.set(viewport.MVP);//1.45.0: reused (was a new matrix per upload)
        mat.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        mat.getToAddress(ptr); ptr += 4*4*4;

        viewport.section.getToAddress(ptr); ptr += 4*3;

        if (viewport.frameId<0) {
            Logger.error("Frame ID negative, this will cause things to break, wrapping around");
            viewport.frameId &= 0x7fffffff;
        }
        MemoryUtil.memPutInt(ptr, viewport.frameId&0x7fffffff); ptr += 4;
        viewport.innerTranslation.getToAddress(ptr); ptr += 4*3;
        MemoryUtil.memPutFloat(ptr, this.fluidDatumY); ptr += 4;
        var fade = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances();
        MemoryUtil.memPutFloat(ptr, fade.enabled() ? 1.0f : 0.0f); ptr += 4;
        MemoryUtil.memPutFloat(ptr, fade.fadeStart()); ptr += 4;
        MemoryUtil.memPutFloat(ptr, fade.fadeEnd()); ptr += 4;
        //blocksPerPixel: size of one target pixel one block in front of the camera, from the real FOV (zoom mods) and
        // target height; quad_util's seam padding is a fraction of a pixel through it
        float p11 = Math.abs(viewport.vanillaProjection.m11());
        MemoryUtil.memPutFloat(ptr, p11 > 1.0e-4f && viewport.height > 0 ? 2.0f / (p11 * viewport.height) : 0.0f); ptr += 4;
        int curveRatio = me.cortex.voxy.client.config.VoxyConfig.CONFIG.earthCurveRatio;
        MemoryUtil.memPutFloat(ptr, curveRatio >= 50 ? 6371000.0f / curveRatio : 0.0f); ptr += 4;
        MemoryUtil.memPutFloat(ptr, Math.max(Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0f - 16.0f, 16.0f)); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f); ptr += 4;

        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        float near = Math.max(16, Minecraft.getInstance().options.getEffectiveRenderDistance() * 16);
        float far = config.distantTrackMaxChunks == 0 ? config.getLodRenderDistanceBlocks() : config.distantTrackMaxChunks * 16;
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.compat.distant.TrackLodReplacement.enabled() ? 1 : 0); ptr += 4;
        MemoryUtil.memPutFloat(ptr, near * near); ptr += 4;
        MemoryUtil.memPutFloat(ptr, far * far); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0); ptr += 4;
        BathymetryRampManager.INSTANCE.writeUniforms(ptr, BathymetryConfigBridge.snapshot()); ptr += 3 * 16;
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.VoxyCommands.perfDebugMode); ptr += 4;
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.diag.DiagState.view); ptr += 4;//voxyDebug.y: /voxy debug view
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.shaderFlag()); ptr += 4;//voxyDebug.z: live water sprite
        float leafCubes = me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled() ? 0.0f : config.getDistantLeafCubeBlocks();
        MemoryUtil.memPutFloat(ptr, leafCubes * leafCubes); ptr += 4;//voxyDebug.w: distant leaf cubes, squared blocks (0 = off)
        if (ptr - start != LEAF_ROTATIONS_OFFSET) {
            throw new IllegalStateException("Scene uniform layout changed: the leaf rotations start at " + (ptr - start));
        }
        ptr = UploadStream.INSTANCE.upload(this.uniform, LEAF_ROTATIONS_OFFSET + LeafRotations.STD140_BYTES, 2*4*4);
        me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.writeSprite(ptr); ptr += 4*4;//liveWaterSprite
        //extProjection: voxyExt_linearDepth for LOD shader extensions
        MemoryUtil.memPutFloat(ptr, viewport.projection.m22()); ptr += 4;
        MemoryUtil.memPutFloat(ptr, viewport.projection.m32()); ptr += 4;
        MemoryUtil.memPutFloat(ptr, AbstractRenderPipeline.clipZeroToOne()); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f); ptr += 4;//extProjection.w: must stay 0 (extension crash guard, LodShaderExtensions.glsl)
        UploadStream.INSTANCE.commit();
    }


    private void bindRenderingBuffers(MDICViewport viewport) {
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getGeometryBuffer().id);
        me.cortex.voxy.client.compat.distant.TrackLodReplacement.bind();
        this.modelStore.bind(3, 4, 0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.positionScratchBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BathymetryRampManager.DRAW_SCRATCH_DRAW_BINDING, viewport.bathymetryDrawScratchBuffer.id);
        BathymetryRampManager.INSTANCE.bindForDraw();
        LightMapHelper.bind(1);
        glBindTextureUnit(2, viewport.depthBoundingBuffer.getDepthTex().id);

        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCallBuffer.id);
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, viewport.drawCountCallBuffer.id);
    }

    private void renderTerrain(MDICViewport viewport, long indirectOffset, long drawCountOffset, int maxDrawCount) {
        //RenderLayer.getCutoutMipped().startDrawing();


        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(this.properties.closerEqualDepthCompare());
        this.terrainShader.bind();
        glBindVertexArray(GlVertexArray.STATIC_VAO);//Needs to be before binding
        this.pipeline.setupAndBindOpaque(viewport);
        this.bindRenderingBuffers(viewport);
        if (this.extensionsCompiled) {
            LodShaderExtensions.beforeLodDraw(false);
            //An extension may have bound its own program or buffers: NeoVoxy's draw state wins (api.glsl, reserved bindings)
            this.terrainShader.bind();
            glBindVertexArray(GlVertexArray.STATIC_VAO);
            this.bindRenderingBuffers(viewport);
        }

        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);//Barrier everything is needed
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);

        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
        }
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, indirectOffset, drawCountOffset, maxDrawCount, 0);
        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        }
        glProvokingVertex(GL_LAST_VERTEX_CONVENTION);//GL's and vanilla's default; other mods' draws assume it (#29)
        if (this.extensionsCompiled) {
            LodShaderExtensions.afterLodDraw(false);//API 5
        }

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        glBindTextureUnit(0, 0);
        glBindSampler(1, 0);
        glBindTextureUnit(1, 0);

        //RenderLayer.getCutoutMipped().endDrawing();
    }

    @Override
    // ---- 绘制与 GPU 缓冲绑定 ------------------------------------------

    public void renderOpaque(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        this.uploadUniformBuffer(viewport);

        this.renderTerrain(viewport, 0, 4*3, Math.min((int)(this.geometryManager.getSectionCount()*4.4+128), OPAQUE_DRAW_COUNT));
    }

    @Override
    public void renderTranslucent(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        glEnable(GL_BLEND);
        if (this.extensionDualSource) {
            //Extensions: premultiplied colour plus a per-channel "keep" of what is behind (second fragment output)
            glBlendFuncSeparate(GL_ONE, GL_SRC1_COLOR, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        } else if (this.extensionPremultiplied) {
            glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);//premultiplied
        } else {
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        }

        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(this.properties.closerEqualDepthCompare());
        this.translucentTerrainShader.bind();
        glBindVertexArray(GlVertexArray.STATIC_VAO);//Needs to be before binding
        this.pipeline.setupAndBindTranslucent(viewport);
        this.bindRenderingBuffers(viewport);
        me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.bindAtlas();
        //1.47.4: copy the opaque depth once a frame. extensionOpaqueDepthTexture() is a full-screen glCopyImageSubData, and
        // the rebind after beforeLodDraw below called it a second time
        int opaqueDepthTex = this.extensionOpaqueDepth ? this.pipeline.extensionOpaqueDepthTexture() : 0;
        if (this.extensionOpaqueDepth) {
            glBindTextureUnit(EXT_OPAQUE_DEPTH_UNIT, opaqueDepthTex);
        }
        if (this.extensionsCompiled) {
            LodShaderExtensions.beforeLodDraw(true);
            this.translucentTerrainShader.bind();
            glBindVertexArray(GlVertexArray.STATIC_VAO);
            this.bindRenderingBuffers(viewport);
            me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.bindAtlas();
            if (this.extensionOpaqueDepth) {
                glBindTextureUnit(EXT_OPAQUE_DEPTH_UNIT, opaqueDepthTex);
            }
        }

        boolean markStencil = this.pipeline.marksTranslucentStencil();
        if (markStencil) {
            //Same test as the opaque pass, and stencil bit 8 where a translucent surface drew (the composite hands those
            // band pixels to vanilla water and the water blend mixes the LOD back in)
            glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
            glStencilFunc(GL_EQUAL, 1 | AbstractRenderPipeline.STENCIL_LOD_TRANSLUCENT, AbstractRenderPipeline.STENCIL_DRAW_MASK);
            glStencilMask(AbstractRenderPipeline.STENCIL_LOD_TRANSLUCENT);
        }

        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);//Barrier everything is needed
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
        //1.47.5: draw count translucentCmdCount (byte 44), not translucentDrawCount (sections; split ones have several)
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, TRANSLUCENT_OFFSET*5*4, 11*4, TRANSLUCENT_DRAW_COUNT, 0);
        glProvokingVertex(GL_LAST_VERTEX_CONVENTION);
        if (markStencil) {
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            glStencilFunc(GL_EQUAL, 1, AbstractRenderPipeline.STENCIL_DRAW_MASK);
            glStencilMask(0xFF);
        }
        if (this.extensionsCompiled) {
            LodShaderExtensions.afterLodDraw(true);//API 5, after the stencil write mask is restored
        }
        me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.unbindAtlas();
        if (this.extensionOpaqueDepth) {
            glBindTextureUnit(EXT_OPAQUE_DEPTH_UNIT, 0);
        }

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        glBindTextureUnit(0, 0);
        glBindSampler(1, 0);
        glBindTextureUnit(1, 0);

        glDisable(GL_BLEND);
    }

    @Override
    // ---- Compute 建令与时序同步 ---------------------------------------

    public void buildDrawCalls(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        BathymetryRampManager.INSTANCE.prepareForDraw();
        this.uploadUniformBuffer(viewport);
        //Can do a sneeky trick, since the sectionRenderList is a list to things to render, it invokes the culler
        // which only marks visible sections


        {//Dispatch prep
            this.prepShader.bind();
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCountCallBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.getRenderList().id);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            glDispatchCompute(1,1,1);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        }

        GPUTiming.INSTANCE.marker("OT");
        {//Test occlusion
            this.cullShader.bind();
            if (this.pipeline.hasTAA()) this.pipeline.bindUniforms();//Used for shader TAA
            if (Capabilities.INSTANCE.repFragTest) {
                glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            }
            glBindVertexArray(GlVertexArray.STATIC_VAO);
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getMetadataBuffer().id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.visibilityBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, viewport.indirectLookupBuffer.id);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(this.properties.closerEqualDepthCompare());
            glColorMask(false, false, false, false);
            glDepthMask(false);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_COMMAND_BARRIER_BIT);
            glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_BYTE, 6*4);
            glDepthMask(true);
            glColorMask(true, true, true, true);
            glDisable(GL_DEPTH_TEST);
            if (Capabilities.INSTANCE.repFragTest) {
                glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            }
        }

        GPUTiming.INSTANCE.marker("CG");

        {//Generate the commands
            this.distanceCountBuffer.zeroRange(0, 1024*4);
            this.commandGenShader.bind();
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCallBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.drawCountCallBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, this.geometryManager.getMetadataBuffer().id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, viewport.visibilityBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.indirectLookupBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, viewport.positionScratchBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 7, this.distanceCountBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, BathymetryRampManager.DRAW_SCRATCH_BINDING, viewport.bathymetryDrawScratchBuffer.id);
            BathymetryRampManager.INSTANCE.bind();

            if (RenderStatistics.enabled) {
                this.statisticsBuffer.zero();
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, STATISTICS_BUFFER_BINDING, this.statisticsBuffer.id);
            }

            glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            glDispatchComputeIndirect(0);
            glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);

            if (RenderStatistics.enabled) {
                DownloadStream.INSTANCE.download(this.statisticsBuffer, down->{
                    final int LAYERS = WorldEngine.MAX_LOD_LAYER+1;
                    for (int i = 0; i < LAYERS; i++) {
                        RenderStatistics.visibleSections[i] = MemoryUtil.memGetInt(down.address+i*4L);
                    }

                    for (int i = 0; i < LAYERS; i++) {
                        RenderStatistics.quadCount[i] = MemoryUtil.memGetInt(down.address+LAYERS*4L+i*4L);
                    }
                });
            }
        }

        GPUTiming.INSTANCE.marker("TS");
        {//Do translucency sorting
            this.prefixSumShader.bind();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, this.distanceCountBuffer.id);
            //cmdgen's writes are covered by the barrier after its dispatch
            glDispatchCompute(1,1,1);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

            this.translucentGenShader.bind();
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCallBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.drawCountCallBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, this.geometryManager.getMetadataBuffer().id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, viewport.indirectLookupBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, this.distanceCountBuffer.id);

            glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);//This isnt great but its a nice trick to bound it, even if its inefficent ;-;
            //The dispatch arguments come from cmdgen (barrier above), the sorted counts from the prefix sum (barrier above)
            glDispatchComputeIndirect(0);
            glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
        }

    }

    @Override
    public void renderTemporal(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        //Render temporal: each section can emit up to 7 commands, so cap by the region size (cmdgen clamps writes to
        // it) and let the GPU count select the real number of draws
        this.renderTerrain(viewport, TEMPORAL_OFFSET*5*4, 4*5, TEMPORAL_DRAW_COUNT);
    }

    @Override
    public void addDebug(List<String> lines) {
        super.addDebug(lines);
        //lines.add("SC/GS: " + this.geometryManager.getSectionCount() + "/" + (this.geometryManager.getGeometryUsed()/(1024*1024)));//section count/geometry size (MB)
    }

    @Override
    public MDICViewport createViewport() {
        return new MDICViewport(this.properties, this.geometryManager.getMaxSectionCount());
    }

    @Override
    // ---- 生命周期 ------------------------------------------------------

    public void free() {
        this.uniform.free();
        this.distanceCountBuffer.free();
        this.translucentTerrainShader.free();
        this.terrainShader.free();
        this.commandGenShader.free();
        this.cullShader.free();
        this.prepShader.free();
        this.translucentGenShader.free();
        this.prefixSumShader.free();
        this.statisticsBuffer.free();
        //BathymetryRampManager is freed with the core components (VoxyRenderSystem): the section renderer is rebuilt
        // with the shader pipeline while the geometry and its ramp grids live on
    }
}
