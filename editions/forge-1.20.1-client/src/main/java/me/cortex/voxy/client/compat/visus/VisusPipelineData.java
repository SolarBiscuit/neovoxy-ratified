package me.cortex.voxy.client.compat.visus;

import dev.visus.api.lod.PackSampler;
import dev.visus.api.lod.PackSamplers;
import dev.visus.api.lod.PackUniform;
import dev.visus.api.lod.PackUniforms;
import dev.visus.api.lod.PipelineView;
import dev.visus.api.lod.UniformKind;
import me.cortex.voxy.client.core.rendering.util.LightMapHelper;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.ImageSet;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.UType;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.UniformWritingHolder;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;

/**
 * Builds NeoVoxy's pipeline data for one pack pipeline from the Visus API ({@link PipelineView}) alone: uniforms,
 * samplers, shader storage buffers and draw targets. The plain-Oculus counterpart is
 * {@code IrisVoxyRenderPipelineData.buildPipeline}, which reads Oculus internals. Setup code, run once per pipeline.
 */
final class VisusPipelineData {
    private VisusPipelineData() {
    }

    static IrisVoxyRenderPipelineData build(PipelineView view, IrisShaderPatch patch, int textureBase,
                                            int storageBase, int storageCount) {
        List<UniformWritingHolder> uniforms = createUniforms(view, patch);
        ImageSet images = createImageSet(view, patch, textureBase);
        var ssbos = patch.getSSBOs();
        int bufferCount = ssbos.size() - (ssbos.containsKey(-1) ? 1 : 0);
        if (bufferCount > 0 && (storageBase < 0 || bufferCount > storageCount)) {
            throw new IllegalStateException("voxy.json declares " + bufferCount + " shader storage buffers, but NeoVoxy holds "
                    + (storageBase < 0 ? "no storage bindings" : storageCount + " storage bindings") + " from Visus");
        }
        var ssboSet = IrisVoxyRenderPipelineData.createSSBOLayouts(ssbos, view::storageBuffer, storageBase);
        int[] opaque = drawTextures(view, patch.getOpqaueTargets());
        int[] translucent = drawTextures(view, patch.getTranslucentTargets());

        var data = IrisVoxyRenderPipelineData.create(patch, opaque, translucent, uniforms,
                patch.createBlendSetup(VisusPath.INDEXED_BLEND), images, ssboSet);
        data.blockStateIds = new VisusBlockStateIds(view);
        //Contributed samplers (vxDepthTex*) carry no sampler object, so the depth textures filter by NEAREST themselves
        data.nearestDepth = true;
        return data;
    }

    private static int[] drawTextures(PipelineView view, int[] targets) {
        int[] textures = new int[targets.length];
        for (int i = 0; i < targets.length; i++) {
            textures[i] = view.colorTarget(targets[i]).drawTexture();
        }
        return textures;
    }

    // ---- uniforms ------------------------------------------------------------------------------------------------

    private static UType type(UniformKind kind) {
        return switch (kind) {
            case INT -> UType.INT;
            case FLOAT -> UType.FLOAT;
            case VEC2 -> UType.VEC2;
            case VEC2I -> UType.VEC2I;
            case VEC3 -> UType.VEC3;
            case VEC3I -> UType.VEC3I;
            case VEC4 -> UType.VEC4;
            case VEC4I -> UType.VEC4I;
            case MAT3 -> UType.MAT3;
            case MAT4 -> UType.MAT4;
        };
    }

    private static UniformWritingHolder holder(PackUniform uniform) {
        UType type = type(uniform.kind());
        if (type == UType.MAT3) {
            //The API writes 9 tight floats; the std140 block gives each column of a mat3 a 16 byte slot
            return new UniformWritingHolder(uniform.name(), type, offset -> {
                ByteBuffer tight = ByteBuffer.allocateDirect(9 * 4).order(ByteOrder.nativeOrder());
                long source = MemoryUtil.memAddress(tight);
                return ptr -> {
                    uniform.write(source);
                    for (int column = 0; column < 3; column++) {
                        MemoryUtil.memCopy(source + column * 12L, ptr + offset + column * 16L, 12L);
                    }
                };
            });
        }
        return new UniformWritingHolder(uniform.name(), type, offset -> ptr -> uniform.write(ptr + offset));
    }

    private static List<UniformWritingHolder> createUniforms(PipelineView view, IrisShaderPatch patch) {
        Set<String> names = new LinkedHashSet<>(List.of(patch.getUniformList()));
        PackUniforms found = view.packUniforms(names);
        List<UniformWritingHolder> uniforms = new ArrayList<>();
        for (PackUniform uniform : found.found()) {
            uniforms.add(holder(uniform));
        }
        Set<String> missing = new LinkedHashSet<>(found.missing());
        if (missing.remove("taaOffsetVX")) {
            uniforms.add(new UniformWritingHolder("taaOffsetVX", UType.VEC2, offset -> ptr -> {
                MemoryUtil.memPutFloat(ptr + offset, 0.0f);
                MemoryUtil.memPutFloat(ptr + offset + 4, 0.0f);
            }));
            Logger.warn("Custom TAA offset is unavailable; Voxy will provide a zero-valued compatibility uniform");
        }
        for (String name : missing) {
            uniforms.add(IrisVoxyRenderPipelineData.zeroStubUniform(name));
            Logger.warn("Uniform '" + name + "' is unavailable; Voxy will provide a zero-valued compatibility uniform");
        }
        return uniforms;
    }

    // ---- samplers ------------------------------------------------------------------------------------------------

    private static ImageSet createImageSet(PipelineView view, IrisShaderPatch patch, int textureBase) {
        Map<String, String> declared = patch.getSamplerSet();
        if (declared == null || declared.isEmpty()) return null;
        PackSamplers samplers = view.packSamplers(new LinkedHashSet<>(declared.keySet()));
        List<PackSampler> found = samplers.found();
        if (!samplers.missing().isEmpty()) {
            Logger.error("Did not find all requested samplers. Found " + found.size() + ", missing " + samplers.missing() + ", expected " + declared.keySet());
        }
        StringBuilder layout = new StringBuilder();
        int lightmap = -1;
        for (int i = 0; i < found.size(); i++) {
            String name = found.get(i).name();
            layout.append("layout(binding=(BASE_SAMPLER_BINDING_INDEX+").append(i).append(")) uniform ")
                    .append(declared.get(name)).append(" ").append(name).append(";\n");
            if (name.equals("lightmap")) {
                lightmap = i;
            }
        }

        final int lightmapIndex = lightmap;
        IntConsumer binding = base -> {
            samplers.bind(base);
            if (lightmapIndex >= 0) {
                //NeoVoxy's own view of the lightmap and no sampler object, as on plain Oculus
                glBindTextureUnit(base + lightmapIndex, LightMapHelper.getLightmapTextureId());
                glBindSampler(base + lightmapIndex, 0);
            }
        };
        return new ImageSet(layout.toString(), binding, textureBase);
    }
}
