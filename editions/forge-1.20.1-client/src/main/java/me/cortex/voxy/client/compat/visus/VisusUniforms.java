package me.cortex.voxy.client.compat.visus;

import dev.visus.api.lod.FloatArraySource;
import dev.visus.api.lod.UniformSink;
import dev.visus.api.lod.UpdateFrequency;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.VoxyLodValues;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.function.IntSupplier;

/** What NeoVoxy gives every pack program through Visus: the vx* uniforms (and the dh* ones when impersonating) and the depth samplers. */
final class VisusUniforms {
    private VisusUniforms() {
    }

    private enum Source {
        MVP, MODEL_VIEW, PROJECTION
    }

    private enum Mode {
        PLAIN, INVERSE, PREVIOUS
    }

    /**
     * One matrix uniform. The scratch matrices belong to the uniform (one set per program, as the previous-frame state of
     * the plain-Oculus path), so a call allocates nothing. Without a viewport the value is the identity, as before.
     */
    private static final class MatrixSource implements FloatArraySource {
        private final Source source;
        private final Mode mode;
        private final Matrix4f scratch = new Matrix4f();
        private final Matrix4f previous = new Matrix4f();

        MatrixSource(Source source, Mode mode) {
            this.source = source;
            this.mode = mode;
        }

        @Override
        public void write(float[] dst) {
            var viewport = VoxyLodValues.viewport();
            Matrix4fc matrix = null;
            if (viewport != null) {
                matrix = switch (this.source) {
                    case MVP -> viewport.MVP;
                    case MODEL_VIEW -> viewport.modelView;
                    case PROJECTION -> viewport.projection;
                };
            }
            switch (this.mode) {
                case PLAIN -> {
                    this.load(matrix);
                    this.scratch.get(dst);
                }
                case INVERSE -> {
                    this.load(matrix);
                    this.scratch.invert();
                    this.scratch.get(dst);
                }
                case PREVIOUS -> {
                    //The value of the previous call, then remember this one
                    this.previous.get(dst);
                    if (matrix == null) {
                        this.previous.identity();
                    } else {
                        this.previous.set(matrix);
                    }
                }
            }
        }

        private void load(Matrix4fc matrix) {
            if (matrix == null) {
                this.scratch.identity();
            } else {
                this.scratch.set(matrix);
            }
        }
    }

    private static void matrices(UniformSink sink, String plain, String inverse, String previous, Source source) {
        sink.mat4(plain, UpdateFrequency.PER_FRAME, new MatrixSource(source, Mode.PLAIN));
        sink.mat4(inverse, UpdateFrequency.PER_FRAME, new MatrixSource(source, Mode.INVERSE));
        sink.mat4(previous, UpdateFrequency.PER_FRAME, new MatrixSource(source, Mode.PREVIOUS));
    }

    static void add(UniformSink sink) {
        sink.int1("vxRenderDistance", UpdateFrequency.PER_FRAME, VoxyLodValues::vxRenderDistance);
        sink.float1("vxFarPlane", UpdateFrequency.PER_FRAME, VoxyLodValues::dhFarPlane);
        matrices(sink, "vxViewProj", "vxViewProjInv", "vxViewProjPrev", Source.MVP);
        matrices(sink, "vxModelView", "vxModelViewInv", "vxModelViewPrev", Source.MODEL_VIEW);
        matrices(sink, "vxProj", "vxProjInv", "vxProjPrev", Source.PROJECTION);

        if (IrisShaderPatch.impersonateDistantHorizons()) {
            sink.float1("dhNearPlane", UpdateFrequency.PER_FRAME, VoxyLodValues::dhNearPlane);
            sink.float1("dhFarPlane", UpdateFrequency.PER_FRAME, VoxyLodValues::dhFarPlane);
            sink.int1("dhRenderDistance", UpdateFrequency.PER_FRAME, VoxyLodValues::dhRenderDistanceBlocks);
            matrices(sink, "dhProjection", "dhProjectionInverse", "dhPreviousProjection", Source.PROJECTION);
        }
    }

    static void addSamplers(UniformSink sink) {
        IntSupplier opaque = () -> VoxyLodValues.depthTexture(VisusPath.currentData(), false);
        IntSupplier translucent = () -> VoxyLodValues.depthTexture(VisusPath.currentData(), true);
        for (String name : VoxyLodValues.opaqueDepthNames()) {
            sink.sampler(name, opaque);
        }
        for (String name : VoxyLodValues.translucentDepthNames()) {
            sink.sampler(name, translucent);
        }
    }
}
