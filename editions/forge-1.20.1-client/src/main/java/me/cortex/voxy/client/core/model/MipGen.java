package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.bytes.ByteArrayFIFOQueue;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.jellysquid.mods.sodium.client.util.color.ColorSRGB;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

import static me.cortex.voxy.client.core.model.ModelFactory.LAYERS;
import static me.cortex.voxy.client.core.model.ModelFactory.MODEL_TEXTURE_SIZE;

public class MipGen {
    private static final int TINT_MASK_ALPHA_BIT = 0x01;
    static {
        if (MODEL_TEXTURE_SIZE>16) throw new IllegalStateException("TODO: THIS MUST BE UPDATED, IT CURRENTLY ASSUMES 16 OR SMALLER SIZE");
    }
    private static final short[] SCRATCH = new short[MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE];
    private static final ByteArrayFIFOQueue QUEUE = new ByteArrayFIFOQueue(MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE);

    private static long getOffset(int bx, int by, int i) {
        bx += i&(MODEL_TEXTURE_SIZE-1);
        by += i/MODEL_TEXTURE_SIZE;
        return bx+by*MODEL_TEXTURE_SIZE*3;
    }

    private static void solidify(long baseAddr, byte msk) {
        for (int idx = 0; idx < 6; idx++) {
            if (((msk>>idx)&1)==0) continue;
            int bx = (idx>>1)*MODEL_TEXTURE_SIZE;
            int by = (idx&1)*MODEL_TEXTURE_SIZE;
            long cAddr = baseAddr + (long)(bx+by*MODEL_TEXTURE_SIZE*3)*4;
            Arrays.fill(SCRATCH, (short) -1);
            for (int y = 0; y<MODEL_TEXTURE_SIZE;y++) {
                for (int x = 0; x<MODEL_TEXTURE_SIZE;x++) {
                    int colour = MemoryUtil.memGetInt(cAddr+(x+y*MODEL_TEXTURE_SIZE*3)*4);
                    if ((colour&0xFF000000)!=0) {
                        int pos = x+y*MODEL_TEXTURE_SIZE;
                        SCRATCH[pos] = ((short)pos);
                        QUEUE.enqueue((byte) pos);
                    }
                }
            }

            while (!QUEUE.isEmpty()) {
                int pos = Byte.toUnsignedInt(QUEUE.dequeueByte());
                int x = pos&(MODEL_TEXTURE_SIZE-1);
                int y = pos/MODEL_TEXTURE_SIZE;//this better be turned into a bitshift
                short newVal = (short) (SCRATCH[pos]+(short) 0x0100);
                for (int D = 3; D!=-1; D--) {
                    int d = 2*(D&1)-1;
                    int x2 = x+(((D&2)==2)?d:0);
                    int y2 = y+(((D&2)==0)?d:0);
                    if (x2<0||x2>=MODEL_TEXTURE_SIZE||y2<0||y2>=MODEL_TEXTURE_SIZE) continue;
                    int pos2 = x2+y2*MODEL_TEXTURE_SIZE;
                    if ((newVal&0xFF00)<(SCRATCH[pos2]&0xFF00)) {
                        SCRATCH[pos2] = newVal;
                        QUEUE.enqueue((byte) pos2);
                    }
                }
            }

            for (int i = 0; i < MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE; i++) {
                int d = Short.toUnsignedInt(SCRATCH[i]);
                if ((d&0xFF00)!=0) {
                    int c = MemoryUtil.memGetInt(baseAddr+getOffset(bx, by, d&0xFF)*4)&0x00FFFFFF;
                    MemoryUtil.memPutInt(baseAddr+getOffset(bx, by, i)*4, c);
                }
            }
        }
    }

    private static int encodeTintMask(int colour, int depth) {
        int alpha = colour >>> 24;
        if (alpha == 0) return colour;
        alpha = (alpha & ~TINT_MASK_ALPHA_BIT) | ((depth >>> 7) & TINT_MASK_ALPHA_BIT);
        return (colour & 0x00FFFFFF) | (alpha << 24);
    }

    private static int clearTintMask(int colour) {
        int alpha = (colour >>> 24) & ~TINT_MASK_ALPHA_BIT;
        return (colour & 0x00FFFFFF) | (alpha << 24);
    }

    public static void putTextures(boolean darkened, ColourDepthTextureData[] textures, MemoryBuffer into) {
        putTextures(darkened, textures, into, false);
    }

    // Vanilla 1.20.1 MipmapGenerator.alphaBlend for textures with transparency: gamma-2.2 average of
    // the opaque texels only, but always divided by 4 (so cutout edges darken), alpha below 96 dropped.
    private static final float[] POW22 = new float[256];
    static { for (int i = 0; i < 256; i++) POW22[i] = (float) Math.pow(i / 255.0, 2.2); }
    private static int vanillaCutoutMip(int c00, int c01, int c10, int c11) {
        float a = 0, b = 0, g = 0, r = 0;//ABGR texels
        if ((c00 >>> 24) != 0) { a += POW22[c00 >>> 24]; b += POW22[(c00 >>> 16) & 0xFF]; g += POW22[(c00 >>> 8) & 0xFF]; r += POW22[c00 & 0xFF]; }
        if ((c01 >>> 24) != 0) { a += POW22[c01 >>> 24]; b += POW22[(c01 >>> 16) & 0xFF]; g += POW22[(c01 >>> 8) & 0xFF]; r += POW22[c01 & 0xFF]; }
        if ((c10 >>> 24) != 0) { a += POW22[c10 >>> 24]; b += POW22[(c10 >>> 16) & 0xFF]; g += POW22[(c10 >>> 8) & 0xFF]; r += POW22[c10 & 0xFF]; }
        if ((c11 >>> 24) != 0) { a += POW22[c11 >>> 24]; b += POW22[(c11 >>> 16) & 0xFF]; g += POW22[(c11 >>> 8) & 0xFF]; r += POW22[c11 & 0xFF]; }
        int ia = (int) (Math.pow(a / 4, 1 / 2.2) * 255.0);
        if (ia < 96) ia = 0;
        return ia << 24 | (int) (Math.pow(b / 4, 1 / 2.2) * 255.0) << 16 | (int) (Math.pow(g / 4, 1 / 2.2) * 255.0) << 8 | (int) (Math.pow(r / 4, 1 / 2.2) * 255.0);
    }

    // Embeddium replaces vanilla's alphaBlend (MipmapHelperMixin): an alpha-weighted average in linear space where a
    // fully transparent texel only lowers the alpha, so distant vanilla leaves keep their colour instead of the /4
    // darkening above. Same ColorSRGB as Embeddium so the result is bit-identical.
    private static int embeddiumWeightedAverage(int one, int two) {
        int alphaOne = one >>> 24;
        int alphaTwo = two >>> 24;
        if (alphaOne == alphaTwo) {
            return ColorSRGB.linearToSrgb(
                    (ColorSRGB.srgbToLinear(one & 0xFF) + ColorSRGB.srgbToLinear(two & 0xFF)) * 0.5f,
                    (ColorSRGB.srgbToLinear((one >> 8) & 0xFF) + ColorSRGB.srgbToLinear((two >> 8) & 0xFF)) * 0.5f,
                    (ColorSRGB.srgbToLinear((one >> 16) & 0xFF) + ColorSRGB.srgbToLinear((two >> 16) & 0xFF)) * 0.5f,
                    alphaOne);
        }
        if (alphaOne == 0) return (two & 0x00FFFFFF) | ((alphaTwo >> 2) << 24);
        if (alphaTwo == 0) return (one & 0x00FFFFFF) | ((alphaOne >> 2) << 24);
        float scale = 1.0f / (alphaOne + alphaTwo);
        float wOne = alphaOne * scale;
        float wTwo = alphaTwo * scale;
        return ColorSRGB.linearToSrgb(
                ColorSRGB.srgbToLinear(one & 0xFF) * wOne + ColorSRGB.srgbToLinear(two & 0xFF) * wTwo,
                ColorSRGB.srgbToLinear((one >> 8) & 0xFF) * wOne + ColorSRGB.srgbToLinear((two >> 8) & 0xFF) * wTwo,
                ColorSRGB.srgbToLinear((one >> 16) & 0xFF) * wOne + ColorSRGB.srgbToLinear((two >> 16) & 0xFF) * wTwo,
                (alphaOne + alphaTwo) >> 1);
    }

    // Leaf mips: Embeddium's colour (texel order of vanilla generateMipLevels: (0,0),(1,0) then (0,1),(1,1)), with the
    // vanilla cutout alpha kept so LOD canopy coverage (and the leaf cutout thresholds in quads.frag) is unchanged.
    private static int leafMip(int c00, int c01, int c10, int c11) {
        int rgb = embeddiumWeightedAverage(embeddiumWeightedAverage(c00, c10), embeddiumWeightedAverage(c01, c11)) & 0x00FFFFFF;
        return (vanillaCutoutMip(c00, c01, c10, c11) & 0xFF000000) | rgb;
    }

    // Embeddium (mipmaps.SpriteContentsMixin) gives the fully transparent texels of every leaves sprite the
    // alpha-weighted average colour before mipping, so filtering never pulls black into the leaf edges.
    private static void fillTransparentTexels(long faceAddr, int tileSize, int rowStride) {
        float r = 0, g = 0, b = 0, weight = 0;
        for (int y = 0; y < tileSize; y++) {
            for (int x = 0; x < tileSize; x++) {
                int c = MemoryUtil.memGetInt(faceAddr + (x + (long) y * rowStride) * 4L);
                int alpha = c >>> 24;
                if (alpha != 0) {
                    r += ColorSRGB.srgbToLinear(c & 0xFF) * alpha;
                    g += ColorSRGB.srgbToLinear((c >> 8) & 0xFF) * alpha;
                    b += ColorSRGB.srgbToLinear((c >> 16) & 0xFF) * alpha;
                    weight += alpha;
                }
            }
        }
        if (weight == 0) return;
        int average = ColorSRGB.linearToSrgb(r / weight, g / weight, b / weight, 0);
        for (int y = 0; y < tileSize; y++) {
            for (int x = 0; x < tileSize; x++) {
                long p = faceAddr + (x + (long) y * rowStride) * 4L;
                if ((MemoryUtil.memGetInt(p) >>> 24) == 0) {
                    MemoryUtil.memPutInt(p, average);
                }
            }
        }
    }

    /** {@code vanillaCutoutMips}: mip like vanilla cutout textures (Rainbow's Foliage leaf cards) instead of solidifying. */
    public static void putTextures(boolean darkened, ColourDepthTextureData[] textures, MemoryBuffer into, boolean vanillaCutoutMips) {
        //if (MODEL_TEXTURE_SIZE != 16) {throw new IllegalStateException("THIS METHOD MUST BE REDONE IF THIS CONST CHANGES");}

        //TODO: need to use a write mask to see what pixels must be used to contribute to mipping
        // as in, using the depth/stencil info, check if pixel was written to, if so, use that pixel when blending, else dont

        final long addr = into.address;
        final int LENGTH_B = MODEL_TEXTURE_SIZE*3;
        byte solidMsk = 0;
        for (int i = 0; i < 6; i++) {
            int x = (i>>1)*MODEL_TEXTURE_SIZE;
            int y = (i&1)*MODEL_TEXTURE_SIZE;
            int j = 0;
            boolean anyTransparent = false;
            int[] colourData = textures[i].colour();
            int[] depthData = textures[i].depth();
            for (int t : colourData) {
                int o = ((y+(j>>LAYERS))*LENGTH_B + ((j&(MODEL_TEXTURE_SIZE-1))+x))*4; j++;//LAYERS here is just cause faster
                //t = ((t&0xFF000000)==0)?0x00_FF_00_FF:t;//great for testing
                MemoryUtil.memPutInt(addr+o, encodeTintMask(t, depthData[j-1]));
                anyTransparent |= ((t&0xFF000000)==0);
            }
            solidMsk |= (anyTransparent?1:0)<<i;
        }

        if (!darkened && !vanillaCutoutMips) {
            solidify(addr, solidMsk);
        }
        if (vanillaCutoutMips) {
            for (int face = 0; face < 6; face++) {
                if (((solidMsk >> face) & 1) == 0) continue;//no transparent texels
                long faceAddr = addr + ((long) (face >> 1) * MODEL_TEXTURE_SIZE + (long) (face & 1) * MODEL_TEXTURE_SIZE * LENGTH_B) * 4L;
                fillTransparentTexels(faceAddr, MODEL_TEXTURE_SIZE, LENGTH_B);
            }
        }


        long dAddr = addr;
        for (int i = 0; i < LAYERS-1; i++) {
            long sAddr = dAddr;
            dAddr += (MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*3*2*4)>>(i<<1);//is.. i*2 because shrink both MODEL_TEXTURE_SIZE by >>i so is 2*i total shift
            int sTileSize = MODEL_TEXTURE_SIZE >> i;
            int dTileSize = sTileSize >> 1;
            int sWidth = sTileSize * 3;
            int dWidth = dTileSize * 3;
            for (int face = 0; face < 6; face++) {
                int sBx = (face >> 1) * sTileSize;
                int sBy = (face & 1) * sTileSize;
                int dBx = (face >> 1) * dTileSize;
                int dBy = (face & 1) * dTileSize;
                for (int px = 0; px < dTileSize; px++) {
                    for (int py = 0; py < dTileSize; py++) {
                        long bp = sAddr + ((sBx + px*2L) + (sBy + py*2L) * sWidth) * 4;
                        int C00 = MemoryUtil.memGetInt(bp);
                        int C01 = MemoryUtil.memGetInt(bp+sWidth*4L);
                        int C10 = MemoryUtil.memGetInt(bp+4);
                        int C11 = MemoryUtil.memGetInt(bp+sWidth*4L+4);
                        if (i == 0) {
                            C00 = clearTintMask(C00);
                            C01 = clearTintMask(C01);
                            C10 = clearTintMask(C10);
                            C11 = clearTintMask(C11);
                        }
                        MemoryUtil.memPutInt(dAddr + ((dBx + px) + (dBy + py) * (long)dWidth) * 4L,
                                vanillaCutoutMips ? leafMip(C00, C01, C10, C11) : TextureUtils.mipColours(darkened, C00, C01, C10, C11));
                    }
                }
            }
        }

        /*
         */
    }

    public static void generateMipmaps(long[] textures, int size) {

    }
}
