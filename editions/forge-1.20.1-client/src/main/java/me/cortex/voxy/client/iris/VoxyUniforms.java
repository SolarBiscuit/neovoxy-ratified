package me.cortex.voxy.client.iris;

import net.irisshaders.iris.gl.uniform.UniformHolder;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.function.Supplier;

import static net.irisshaders.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public class VoxyUniforms {

    private static me.cortex.voxy.client.core.rendering.Viewport<?> viewport() {
        return VoxyLodValues.viewport();
    }

    public static Matrix4f getViewProjection() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var viewport = viewport();
        return viewport == null || viewport.MVP == null ? new Matrix4f() : new Matrix4f(viewport.MVP);
    }

    public static Matrix4f getModelView() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var viewport = viewport();
        return viewport == null || viewport.modelView == null ? new Matrix4f() : new Matrix4f(viewport.modelView);
    }

    public static Matrix4f getProjection() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var viewport = viewport();
        return viewport == null || viewport.projection == null ? new Matrix4f() : new Matrix4f(viewport.projection);
    }

    //The viewport's own matrices for the uniforms below, or identity before the first LOD frame. Oculus copies the value as
    // soon as it has it (MatrixUniform.updateValue, VectorCachedUniform.setFrom), so nothing has to be allocated per call:
    // these run every frame for every matrix of every program in the pack
    private static final Matrix4f IDENTITY = new Matrix4f();

    private static Matrix4f sharedViewProjection() {
        var viewport = viewport();
        return viewport == null || viewport.MVP == null ? IDENTITY : viewport.MVP;
    }

    private static Matrix4f sharedModelView() {
        var viewport = viewport();
        return viewport == null || viewport.modelView == null ? IDENTITY : viewport.modelView;
    }

    private static Matrix4f sharedProjection() {
        var viewport = viewport();
        return viewport == null || viewport.projection == null ? IDENTITY : viewport.projection;
    }

    public static float dhNearPlane() {
        return VoxyLodValues.dhNearPlane();
    }

    public static float dhFarPlane() {
        return VoxyLodValues.dhFarPlane();
    }

    public static int dhRenderDistanceBlocks() {
        return VoxyLodValues.dhRenderDistanceBlocks();
    }

    public static void addUniforms(UniformHolder uniforms) {
        uniforms
                .uniform1i(PER_FRAME, "vxRenderDistance", VoxyLodValues::vxRenderDistance)//In chunks
                .uniform1f(PER_FRAME, "vxFarPlane", VoxyUniforms::dhFarPlane)
                .uniformMatrix(PER_FRAME, "vxViewProj", new Copied(VoxyUniforms::sharedViewProjection))
                .uniformMatrix(PER_FRAME, "vxViewProjInv", new Inverted(VoxyUniforms::sharedViewProjection))
                .uniformMatrix(PER_FRAME, "vxViewProjPrev", new PreviousMat(VoxyUniforms::sharedViewProjection))
                .uniformMatrix(PER_FRAME, "vxModelView", new Copied(VoxyUniforms::sharedModelView))
                .uniformMatrix(PER_FRAME, "vxModelViewInv", new Inverted(VoxyUniforms::sharedModelView))
                .uniformMatrix(PER_FRAME, "vxModelViewPrev", new PreviousMat(VoxyUniforms::sharedModelView))
                .uniformMatrix(PER_FRAME, "vxProj", new Copied(VoxyUniforms::sharedProjection))
                .uniformMatrix(PER_FRAME, "vxProjInv", new Inverted(VoxyUniforms::sharedProjection))
                .uniformMatrix(PER_FRAME, "vxProjPrev", new PreviousMat(VoxyUniforms::sharedProjection));

        if (IrisShaderPatch.impersonateDistantHorizons()) {
            uniforms
                    .uniform1f(PER_FRAME, "dhNearPlane", VoxyUniforms::dhNearPlane)
                    .uniform1f(PER_FRAME, "dhFarPlane", VoxyUniforms::dhFarPlane)
                    .uniform1i(PER_FRAME, "dhRenderDistance", VoxyUniforms::dhRenderDistanceBlocks)
                    .uniformMatrix(PER_FRAME, "dhProjection", new Copied(VoxyUniforms::sharedProjection))
                    .uniformMatrix(PER_FRAME, "dhProjectionInverse", new Inverted(VoxyUniforms::sharedProjection))
                    .uniformMatrix(PER_FRAME, "dhPreviousProjection", new PreviousMat(VoxyUniforms::sharedProjection));
        }
    }




    //? if 1.20.1 {
    private static final class Copied implements Supplier<Matrix4f> {
        private final Supplier<Matrix4f> parent;
        private final Matrix4f value = new Matrix4f();

        private Copied(Supplier<Matrix4f> parent) {
            this.parent = parent;
        }

        public Matrix4f get() {
            return this.value.set(this.parent.get());
        }
    }

    private static final class Inverted implements Supplier<Matrix4f> {
        private final Supplier<Matrix4f> parent;
        private final Matrix4f value = new Matrix4f();

        private Inverted(Supplier<Matrix4f> parent) {
            this.parent = parent;
        }

        public Matrix4f get() {
            return this.parent.get().invert(this.value);
        }
    }

    private static final class PreviousMat implements Supplier<Matrix4f> {
        private final Supplier<Matrix4f> parent;
        private Matrix4f previous = new Matrix4f();
        private Matrix4f returned = new Matrix4f();

        PreviousMat(Supplier<Matrix4f> parent) {
            this.parent = parent;
        }

        public Matrix4f get() {
            Matrix4f previous = this.previous;
            this.previous = this.returned.set(this.parent.get());
            this.returned = previous;
            return previous;
        }
    }
    //?} else {
        /*private record Inverted(Supplier<Matrix4fc> parent) implements Supplier<Matrix4fc> {
        private Inverted(Supplier<Matrix4fc> parent) {
            this.parent = parent;
        }

        public Matrix4fc get() {
            Matrix4f copy = new Matrix4f(this.parent.get());
            copy.invert();
            return copy;
        }

        public Supplier<Matrix4fc> parent() {
            return this.parent;
        }
    }

    private static class PreviousMat implements Supplier<Matrix4fc> {
        private final Supplier<Matrix4fc> parent;
        private Matrix4f previous;

        PreviousMat(Supplier<Matrix4fc> parent) {
            this.parent = parent;
            this.previous = new Matrix4f();
        }

        public Matrix4fc get() {
            Matrix4f previous = this.previous;
            this.previous = new Matrix4f(this.parent.get());
            return previous;
        }
    }
    *///?}
}
