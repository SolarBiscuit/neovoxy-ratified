package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.HiZBuffer;
import net.minecraft.util.Mth;
import org.joml.*;

import java.lang.reflect.Field;

public abstract class Viewport <A extends Viewport<A>> {
    //public final HiZBuffer2 hiZBuffer = new HiZBuffer2();
    public final HiZBuffer hiZBuffer;
    public final DepthFramebuffer depthBoundingBuffer = new DepthFramebuffer();

    private static final Field planesField;
    static {
        try {
            planesField = FrustumIntersection.class.getDeclaredField("planes");
            planesField.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException(e);
        }
    }

    public int width;
    public int height;
    //Overscan of this target relative to the screen (LodFrameShaping), 1 = the screen itself
    public float overscan = 1.0f;
    public int frameId;
    public Matrix4f vanillaProjection = new Matrix4f();
    public Matrix4f projection = new Matrix4f();
    public Matrix4f modelView = new Matrix4f();
    public final FrustumIntersection frustum = new FrustumIntersection();
    public final Vector4f[] frustumPlanes;
    public double cameraX;
    public double cameraY;
    public double cameraZ;

    public final Matrix4f MVP = new Matrix4f();
    public final Vector3i section = new Vector3i();
    public final Vector3f innerTranslation = new Vector3f();

    private final RenderProperties properties;

    //Culling reuse: while nothing that affects culling changed since the last full culling pass (HiZ, traversal,
    // occlusion test, command generation), the previous frame's draw lists are redrawn instead of being rebuilt
    private static final int MAX_REUSED_FRAMES = 30;
    private static final long MAX_REUSE_NANOS = 200_000_000L;
    private final Matrix4f culledMVP = new Matrix4f();
    private double culledX, culledY, culledZ;
    private int culledWidth, culledHeight;
    private long culledStamp;
    private boolean hasCulled;
    private int reusedFrames;
    private long culledNanos;

    /** True if the last culling pass is still valid: same camera/projection/size and scene stamp, and recent enough. */
    public boolean canReuseCulling(long sceneStamp) {
        return this.hasCulled
                && this.reusedFrames < MAX_REUSED_FRAMES
                && System.nanoTime() - this.culledNanos < MAX_REUSE_NANOS
                && this.culledStamp == sceneStamp
                && this.culledWidth == this.width && this.culledHeight == this.height
                && this.culledX == this.cameraX && this.culledY == this.cameraY && this.culledZ == this.cameraZ
                && this.culledMVP.equals(this.MVP);
    }

    public void markCulled(long sceneStamp) {
        this.culledMVP.set(this.MVP);
        this.culledX = this.cameraX;
        this.culledY = this.cameraY;
        this.culledZ = this.cameraZ;
        this.culledWidth = this.width;
        this.culledHeight = this.height;
        this.culledStamp = sceneStamp;
        this.culledNanos = System.nanoTime();
        this.reusedFrames = 0;
        this.hasCulled = true;
    }

    public void markCullingReused() {
        this.reusedFrames++;
    }

    public void invalidateCulling() {
        this.hasCulled = false;
    }

    protected Viewport(RenderProperties properties) {
        Vector4f[] planes = null;
        try {
             planes = (Vector4f[]) planesField.get(this.frustum);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
        this.frustumPlanes = planes;

        this.properties = properties;
        this.hiZBuffer = new HiZBuffer(properties);
    }

    public final void delete() {
        this.delete0();
    }

    protected void delete0() {
        this.hiZBuffer.free();
        this.depthBoundingBuffer.free();
    }

    public A setVanillaProjection(Matrix4fc projection) {
        this.vanillaProjection.set(projection);
        return (A) this;
    }

    public A setProjection(Matrix4f projection) {
        this.projection = projection;
        return (A) this;
    }

    public A setModelView(Matrix4fc modelView) {
        this.modelView.set(modelView);
        return (A) this;
    }

    public A setCamera(double x, double y, double z) {
        this.cameraX = x;
        this.cameraY = y;
        this.cameraZ = z;
        return (A) this;
    }

    public A setScreenSize(int width, int height) {
        this.width = width;
        this.height = height;
        return (A) this;
    }

    public A update() {
        //MVP
        this.projection.mul(this.modelView, this.MVP);

        //Update the frustum
        this.frustum.set(this.MVP, false);

        //Translation vectors
        int sx = Mth.floor(this.cameraX)>>5;
        int sy = Mth.floor(this.cameraY)>>5;
        int sz = Mth.floor(this.cameraZ)>>5;
        this.section.set(sx, sy, sz);

        this.innerTranslation.set(
                (float) (this.cameraX-(sx<<5)),
                (float) (this.cameraY-(sy<<5)),
                (float) (this.cameraZ-(sz<<5)));

        if (this.depthBoundingBuffer.resize(this.width, this.height)) {
            this.depthBoundingBuffer.clear(this.properties.inverseClearDepth());
        }

        return (A) this;
    }

    public abstract GlBuffer getRenderList();
}
