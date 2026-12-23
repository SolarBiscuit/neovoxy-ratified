package me.cortex.voxy.client.core.model.bakery;

import me.cortex.voxy.client.core.model.ModelFactory;
import net.caffeinemc.mods.sodium.api.util.ColorABGR;
import net.caffeinemc.mods.sodium.api.util.ColorARGB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Random;

public class SoftwareRasterizer {
    private final Vector4f scratch = new Vector4f();

    private final Vector3f scratch1 = new Vector3f();
    private final Vector3f scratch2 = new Vector3f();
    private final Vector3f scratch3 = new Vector3f();
    private final Vector3f scratch4 = new Vector3f();
    //quad meta uv
    private final Vector3f qmuv1 = new Vector3f();
    private final Vector3f qmuv2 = new Vector3f();
    private final Vector3f qmuv3 = new Vector3f();
    private final Vector3f qmuv4 = new Vector3f();


    private final Vector3f scratchR1 = new Vector3f();
    private final Vector3f scratchR2 = new Vector3f();
    private final Vector3f scratchR3 = new Vector3f();
    //Attributes (meta, u, v)
    private final Vector3f a1 = new Vector3f();
    private final Vector3f a2 = new Vector3f();
    private final Vector3f a3 = new Vector3f();
    private int quadColour;

    private static final long DEPTH_MASK = ((1L<<24)-1)<<(64-24);
    private static final long CLEAR_VALUE = DEPTH_MASK;//set the depth to max value and rest of bits to 0

    private final int targetSize;
    private final long[] framebuffer;
    //Depth of the nearest opaque pass write, so translucent layers composited from behind never show through it
    private final long[] solidDepth;

    private boolean cullBackFace;
    private boolean doTheBlending;

    /** Immutable atlas snapshot; published as one object so readers never see a mismatched array/size pair. */
    // Pixels live in a direct buffer (freed by the GC once unreachable): a 16384x8192 pack atlas is 512 MB, which on
    // the Java heap pushed big packs out of memory. Only absolute reads are used, so bake threads can share it
    public record Sampler(IntBuffer pixels, int width, int height) {
        int sample(float u, float v) {
            int pu = Math.max(0, Math.min(this.width - 1, Math.round(u*this.width-0.5f)));
            int pv = Math.max(0, Math.min(this.height - 1, Math.round(v*this.height-0.5f)));
            return this.pixels.get(this.width*pv+pu);
        }

        public int get(int index) {
            return this.pixels.get(index);
        }

        //Debug dumps only, allocates the whole atlas on the heap
        public int[] copyPixels() {
            int[] out = new int[this.width*this.height];
            this.pixels.get(0, out);
            return out;
        }
    }

    //Written by the render thread (atlas snapshot), read by the bake thread
    private volatile Sampler sampler;
    //Sampler captured once at the start of a raster() call (bake thread only)
    private Sampler rasterSampler;

    public SoftwareRasterizer(int targetSize) {
        this.targetSize = targetSize;
        this.framebuffer = new long[targetSize*targetSize];
        this.solidDepth = new long[targetSize*targetSize];
    }

    public void setFaceCull(boolean isBackFaceCulling) {
        this.cullBackFace = isBackFaceCulling;
    }

    public void setBlending(boolean blending) {
        this.doTheBlending = blending;
    }

    public void setSampler(Sampler sampler) {
        if (sampler != null && sampler.pixels().capacity() != sampler.width()*sampler.height()) throw new IllegalArgumentException();
        this.sampler = sampler;
    }

    /** The current atlas snapshot (array + size read together), or null if none has been taken yet. */
    public Sampler getSampler() {
        return this.sampler;
    }

    public IntBuffer getSamplerTexture() {
        var s = this.sampler;
        return s == null ? null : s.pixels();
    }

    public int getSamplerWidth() {
        var s = this.sampler;
        return s == null ? 0 : s.width();
    }

    public int getSamplerHeight() {
        var s = this.sampler;
        return s == null ? 0 : s.height();
    }

    public int sampleAtlas(float u, float v) {
        var s = this.sampler;
        return s == null ? 0 : s.sample(u, v);
    }

    private int sampleTexture(float u, float v) {
        var s = this.rasterSampler;
        return s == null ? 0 : s.sample(u, v);
    }

    public void clear() {
        Arrays.fill(this.framebuffer, CLEAR_VALUE);
        Arrays.fill(this.solidDepth, DEPTH_MASK);
    }

    public void raster(Matrix4f mvp, ReuseVertexConsumer vertices) {
        this.raster(mvp, vertices.getAddress(), vertices.quadCount());
    }
    public void raster(Matrix4f mvp, long verticesAddr, int quadCount) {
        if (quadCount == 0) return;
        this.rasterSampler = this.sampler;//Read the published snapshot once per raster call
        for (int i = 0; i < quadCount; i++) {
            this.rasterQuad(mvp, verticesAddr+ReuseVertexConsumer.VERTEX_FORMAT_SIZE*4L*i);
        }
        //Arrays.fill(this.framebuffer, -1);
    }

    private void rasterQuad(Matrix4f transform, long addr) {
        loadTransformPos(transform, addr, 0, this.scratch1, this.qmuv1);
        loadTransformPos(transform, addr, 1, this.scratch2, this.qmuv2);
        loadTransformPos(transform, addr, 2, this.scratch3, this.qmuv3);
        loadTransformPos(transform, addr, 3, this.scratch4, this.qmuv4);
        this.quadColour = MemoryUtil.memGetInt(addr + 24);


        //0,1,2 | 2,3,0
        this.scratchR1.set(this.scratch1);
        this.scratchR2.set(this.scratch2);
        this.scratchR3.set(this.scratch3);
        this.a1.set(this.qmuv1);
        this.a2.set(this.qmuv2);
        this.a3.set(this.qmuv3);
        this.rasterTriangle(false);
        this.scratchR1.set(this.scratch3);
        this.scratchR2.set(this.scratch4);
        this.scratchR3.set(this.scratch1);
        this.a1.set(this.qmuv3);
        this.a2.set(this.qmuv4);
        this.a3.set(this.qmuv1);
        this.rasterTriangle(true);
    }

    private void rasterTriangle(boolean orZero) {
        Vector3f v1 = this.scratchR1;
        Vector3f v2 = this.scratchR2;
        Vector3f v3 = this.scratchR3;


        float area = edge(v1, v2, v3);

        //Pretty sure this is how you check for winding order aswell (if area is negative its counterclockwise)
        // Cutout cards (vines, flowers, bars and similar modded geometry) are
        // rendered from both sides in-world. Preserve that while baking; solid
        // and translucent cubes continue to use normal face culling.
        int meta = Float.floatToRawIntBits(this.a1.x);
        if ((meta & 1) == 0 && (area<0 == this.cullBackFace)) {
            return;
        }

        if (Math.abs(area)<0.001) {
            return;//Degenerate triangle
        }

        //TODO: check this is right?
        /*
        if (area < 0) {
            var t = v1;
            v1 = v2;
            v2 = t;
            area = -area;
        }*/

        int minX = Math.max((int) Math.floor(Math.min(Math.min(v1.x, v2.x), v3.x)), 0);
        int maxX = Math.min((int) Math.ceil(Math.max(Math.max(v1.x, v2.x), v3.x)), this.targetSize-1);
        int minY = Math.max((int) Math.floor(Math.min(Math.min(v1.y, v2.y), v3.y)), 0);
        int maxY = Math.min((int) Math.ceil(Math.max(Math.max(v1.y, v2.y), v3.y)), this.targetSize-1);

        float invArea = 1.0f/area;
        for (int py = minY; py<=maxY; py++) {
            for (int px = minX; px<=maxX; px++) {
                float cx = px+0.5f;
                float cy = py+0.5f;
                float w1 = edge(v2, v3, cx, cy)*invArea;
                float w2 = edge(v3, v1, cx, cy)*invArea;
                float w3 = 1.0f-w1-w2;
                if (w1>=0.0f&&w2>=0.0f&&w3>=0.0f) {
                    //Dont need to worry about perspective correction afak as it should already be all correct

                    //pixel is inside the triangle
                    this.rasterPixel(px+py*this.targetSize, w1, w2, w3);
                }
            }
        }
    }

    private void rasterPixel(int index, float b1, float b2, float b3) {//Barry coords
        float z = Math.fma(b1, this.scratchR1.z, Math.fma(b2, this.scratchR2.z, b3 * this.scratchR3.z));
        z = Math.fma(z,0.5f,0.5f);
        if (z<0.0f && -0.000001f<=z) z = 0;//Clamp to 0 if its really small negative
        if (z<0.0f||z>1.0f)
            return;//TODO: check this



        int meta = Float.floatToRawIntBits(this.a1.x);
        float u = Math.fma(b1, this.a1.y, Math.fma(b2, this.a2.y, b3 * this.a3.y));
        float v = Math.fma(b1, this.a1.z, Math.fma(b2, this.a2.z, b3 * this.a3.z));

        int colour = this.sampleTexture(u,v);//The ABGR colour of this pixel
        if (this.quadColour != 0xFFFFFFFF) {
            colour = multiplyAbgr(colour, this.quadColour);
        }


        final int ALPHA_CUTOFF_THRESHOLD = 0;
        //TODO: meta&1 OR if we are blending
        if ((meta&1)!=0 && (colour>>>24)<=ALPHA_CUTOFF_THRESHOLD) {//Discard on small alpha
            return;
        }

        //Stencil increment first
        //1.48.0 (M29): it has 7 bits (32-38) and stops at 127; the 128th layer carried into the metadata bit and the depth
        if ((this.framebuffer[index]>>>32&0x7F) != 0x7F) {
            this.framebuffer[index] += (1L<<32);
        }

        //Funny jank depth test
        long depthVal = ((long) (((double)z)*((1<<24)-1)))<<(64-24);
        if (depthVal == DEPTH_MASK) depthVal--;//We wanto render _something_ at least
        if (Long.compareUnsigned(this.framebuffer[index],depthVal)<=0) {
            //Translucent quads are not depth sorted, so a layer behind the current one (the far inside faces of
            // Aether's double sided aerclouds, slime's inner cube) is composited underneath instead of dropped,
            // unless an opaque surface is in front of it
            if (this.doTheBlending && Long.compareUnsigned(this.solidDepth[index], depthVal) > 0) {
                int front = (int) this.framebuffer[index];
                this.framebuffer[index] &= ~Integer.toUnsignedLong(-1);
                this.framebuffer[index] |= Integer.toUnsignedLong(blendOver(front, colour));
            }
            return;//Depth test failed, (using a strictly LESS_THAN comparison)
        }
        //Set the pixels depth value
        this.framebuffer[index] &= ~DEPTH_MASK;
        this.framebuffer[index] |= depthVal;
        if (!this.doTheBlending) {
            this.solidDepth[index] = depthVal;
        }

        //set the metadata bit
        this.framebuffer[index] &= ~(1L<<39);
        this.framebuffer[index] |= ((long)(meta&4))<<37;

        int srcColour = (int) this.framebuffer[index];
        this.framebuffer[index] &= ~Integer.toUnsignedLong(-1);

        if (this.doTheBlending) {//Blending
            //mutate colour var
            colour = blendOver(colour, srcColour);
        }


        //Remember ABGR FORMAT
        this.framebuffer[index] |= Integer.toUnsignedLong(colour);
    }


    //Straight alpha "front over back". This used ColorMixer.mix(int, int, float) with the 0-255 alpha as the ratio,
    // which scaled every channel difference between two layers by ~alpha and wrapped it into black
    private static int blendOver(int front, int back) {
        int frontAlpha = front>>>24;
        int backAlpha = back>>>24;
        if (frontAlpha == 0xFF || backAlpha == 0) {
            return front;
        }
        if (frontAlpha == 0) {
            return back;
        }
        int frontWeight = frontAlpha*255;
        int backWeight = backAlpha*(255-frontAlpha);
        int total = frontWeight+backWeight;
        int half = total>>1;
        int c0 = (( front      &0xFF)*frontWeight + ( back      &0xFF)*backWeight + half)/total;
        int c1 = (((front>>8 )&0xFF)*frontWeight + ((back>>8 )&0xFF)*backWeight + half)/total;
        int c2 = (((front>>16)&0xFF)*frontWeight + ((back>>16)&0xFF)*backWeight + half)/total;
        int alpha = Math.min(0xFF, (total+127)/255);
        return c0|(c1<<8)|(c2<<16)|(alpha<<24);
    }

    private static int multiplyAbgr(int base, int tint) {
        int a = (((base >>> 24) & 0xFF) * ((tint >>> 24) & 0xFF)) / 255;
        int b = (((base >>> 16) & 0xFF) * ((tint >>> 16) & 0xFF)) / 255;
        int g = (((base >>> 8) & 0xFF) * ((tint >>> 8) & 0xFF)) / 255;
        int r = ((base & 0xFF) * (tint & 0xFF)) / 255;
        return (a << 24) | (b << 16) | (g << 8) | r;
    }

    private static int addRGB(int a, int b) {
        return Math.min(0xFF,(a&0xFF)+(b&0xFF))|
                Math.min((0xFF<<8),(a&(0xFF<<8))+(b&(0xFF<<8)))|
                Math.min((0xFF<<16),(a&(0xFF<<16))+(b&(0xFF<<16)));
    }

    private static float edge(Vector3f a, Vector3f b, Vector3f c) {
        return (c.x-a.x)*(b.y-a.y) - (c.y-a.y) * (b.x-a.x);
    }

    private static float edge(Vector3f a, Vector3f b, float cx, float cy) {
        return (cx-a.x)*(b.y-a.y) - (cy-a.y) * (b.x-a.x);
    }


    private void loadTransformPos(Matrix4f transform, long addr, int vert, Vector3f out, Vector3f otherAttributesOut) {
        this.scratch.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE);
        otherAttributesOut.setFromAddress(addr+vert*ReuseVertexConsumer.VERTEX_FORMAT_SIZE+3*4);
        this.scratch.w = 1.0f;
        var vec = transform.transformProject(this.scratch);
        if (Math.abs(this.scratch.w-1.0f)>0.000001f)
            throw new IllegalStateException();
        out.set(maintainPrecision(Math.fma(vec.x, 0.5f, 0.5f)*this.targetSize), maintainPrecision(Math.fma(vec.y, 0.5f, 0.5f)*this.targetSize), vec.z);//TODO: dont know if z transform is correct
    }


    private static float maintainPrecision(float x) {
        return x;//TODO: value snapping in screenspace if needed
    }


    public long[] getRawFramebuffer() {
        return this.framebuffer;
    }
}
