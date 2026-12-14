package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.api.ext.LodShaderExtensions;
import me.cortex.voxy.client.compat.LodGroundShapes;
import me.cortex.voxy.client.compat.bathymetry.BathymetryCompat;
import me.cortex.voxy.client.compat.bathymetry.BathymetryConfigBridge;
import me.cortex.voxy.client.compat.bathymetry.LodWaterColumnSampler;
import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;


/** 1.20.1 Forge 的区段网格构建器；输出缓冲布局与主版本保持一致。 */
public class RenderDataFactory {
    private static final boolean BUILD_OCCUPANCY_SET = false;

    private static final boolean CHECK_NEIGHBOR_FACE_OCCLUSION = true;
    private static final boolean DISABLE_CULL_SAME_OCCLUDES = false;//TODO: FIX TRANSLUCENTS (e.g. stained glass) breaking on chunk boarders with this set to false (it might be something else????)

    private static final boolean VERIFY_MESHING = VoxyCommon.isVerificationFlagOn("verifyMeshing");

    //TODO: MAKE a render cache that caches each WorldSection directional face generation, cause then can just pull that directly
    // instead of needing to regen the entire thing

    //Ok so the idea for fluid rendering is to make it use a seperate mesher and use a different code path for it
    // since fluid states are explicitly overlays over the base block
    // can do funny stuff like double rendering


    private final WorldEngine world;
    private final ModelFactory modelMan;

    //private final long[] sectionData = new long[32*32*32*2];
    private final long[] sectionData = new long[32*32*32*2];
    private final long[] neighboringFaces = new long[32*32*6];
    //private final int[] neighboringOpaqueMasks = new int[32*6];

    private final int[] opaqueMasks = new int[32*32];
    private final int[] nonOpaqueMasks = new int[32*32];
    // 流体单独建面，允许同一体素同时保留方块和流体覆盖层。
    private final int[] fluidMasks = new int[32 * 32];
    private final short[] biomeIds = new short[32*32*32];


    //TODO: emit directly to memory buffer instead of long arrays

    //Each axis gets a max quad count of 2^16 (65536 quads) since that is the max the basic geometry manager can handle
    private final MemoryBuffer quadBuffer = new MemoryBuffer(8*(8*(1<<16)));//6 faces + dual direction + translucents
    private final long quadBufferPtr = this.quadBuffer.address;
    private final int[] quadCounters = new int[8];
    //Largest count that fits the 16 bit per-bucket count fields of the section metadata
    private static final int MAX_QUADS_PER_BUCKET = (1<<16)-1;
    private static final int MAX_TRANSLUCENT_QUADS = 16380;//SharedIndexBuffer quad count
    private int droppedQuads = 0;
    //QuadCensus (/voxy debug census): this section's quads by kind, committed only when meshing succeeds
    private long censusDark, censusTranslucent, censusDoubleSided;
    //Sections whose bucket overflow was already logged (shared by all mesher threads, only overflowing sections land here)
    private static final java.util.Set<Long> OVERFLOW_LOGGED_SECTIONS = java.util.concurrent.ConcurrentHashMap.newKeySet();


    private int minX;
    private int minY;
    private int minZ;
    private int maxX;
    private int maxY;
    private int maxZ;

    private int quadCount = 0;
    //A water quad was emitted: only then does the section need a Bathymetry thickness grid (submerged sections and
    // aquifers hold fluid but draw no water faces)
    private boolean emittedWater = false;

    private final OccupancySet occupancy;

    //Wont work for double sided quads
    private final class Mesher extends ScanMesher2D {
        public int auxiliaryPosition = 0;
        public boolean doAuxiliaryFaceOffset = true;
        public int axis = 0;//Y,Z,X

        //Note x, z are in top right
        @Override
        protected void emitQuad(int x, int z, int length, int width, long data) {
            //Unmerged quads with a payload (leaf card corner AO) store it in the unused size bits
            int aux = (int) (data & ((1 << 26) - 1));
            this.emitQuad(x, z, length, width, data, (aux & (1 << 22)) != 0 ? (aux >>> 14) & 0xFF : -1);
        }

        private void emitShapedFluidQuad(int x, int z, int payload, long data) {
            this.emitQuad(x, z, 1, 1, data, payload & 0xFF);
        }

        private void emitQuad(int x, int z, int length, int width, long data, int encodedSizeBits) {
            if (VERIFY_MESHING) {
                if (length<1||length>16) {
                    throw new IllegalStateException("length out of bounds: " + length);
                }
                if (width<1||width>16) {
                    throw new IllegalStateException("width out of bounds: " + width);
                }
                if (x<0||x>31) {
                    throw new IllegalStateException("x out of bounds: " + x);
                }
                if (z<0||z>31) {
                    throw new IllegalStateException("z out of bounds: " + z);
                }
                if (x-(length-1)<0 || z-(width-1)<0) {
                    throw new IllegalStateException("dim out of bounds: " + (x-(length-1))+", " + (z-(width-1)));
                }
            }

            x -= length-1;
            z -= width-1;

            if (this.axis == 2) {
                //Need to swizzle the data if on x axis
                int tmp = x;
                x = z;
                z = tmp;

                tmp = length;
                length = width;
                width = tmp;
            }

            //Lower 26 bits can be auxiliary data since that is where quad position information goes;
            int auxData = (int) (data&((1<<26)-1));
            data &= ~((1L<<26)-1);

            int axisSide = auxData&1;
            int type = (auxData>>1)&3;//Translucent, double side, directional

            if (VERIFY_MESHING) {
                if (type == 3) {
                    throw new IllegalStateException();
                }
            }

            //Shift up if is negative axis
            int auxPos = this.auxiliaryPosition;
            auxPos += 1-(this.doAuxiliaryFaceOffset?axisSide:1);//Shift

            if (VERIFY_MESHING) {
                if (auxPos > 31) {
                    throw new IllegalStateException("OOB face: " + auxPos + ", " + axisSide);
                }
            }

            final int axis = this.axis;
            int face = (axis<<1)|axisSide;

            int encodedPosition = face;
            encodedPosition |= encodedSizeBits >= 0
                    ? encodedSizeBits << 3
                    : ((width - 1) << 7) | ((length - 1) << 3);
            encodedPosition |= x << (axis==2?16:21);
            encodedPosition |= z << (axis==1?16:11);
            int shiftAmount = axis==0?16:(axis==1?11:21);
            //shiftAmount += ;
            encodedPosition |= auxPos << (shiftAmount);

            long quad = data | Integer.toUnsignedLong(encodedPosition);


            int bufferIdx = type+(type==2?face:0);//Translucent, double side, directional
            //Each bucket's count is packed into a 16 bit field of the section metadata and its staging region holds
            // 1<<16 quads, so drop anything past that instead of overflowing into the next bucket
            //Translucent sections are drawn with a single command, which the 16380-quad shared index buffer limits
            if (RenderDataFactory.this.quadCounters[bufferIdx] >= (bufferIdx == 0 ? MAX_TRANSLUCENT_QUADS : MAX_QUADS_PER_BUCKET)) {
                RenderDataFactory.this.droppedQuads++;
                return;
            }
            RenderDataFactory.this.quadCount++;
            if (!RenderDataFactory.this.emittedWater && RenderDataFactory.this.modelMan.getVanillaFluidKind((int) ((quad >>> 26) & 0xFFFF)) == 1) {
                RenderDataFactory.this.emittedWater = true;
            }
            if ((quad >>> 55 & 0xFFL) == 0) RenderDataFactory.this.censusDark++;
            if (type == 0) RenderDataFactory.this.censusTranslucent++;
            else if (type == 1) RenderDataFactory.this.censusDoubleSided++;
            long bufferOffset = (RenderDataFactory.this.quadCounters[bufferIdx]++)*8L + bufferIdx*8L*(1<<16);
            MemoryUtil.memPutLong(RenderDataFactory.this.quadBufferPtr + bufferOffset, quad);


            //Update AABB bounds
            if (axis == 0) {//Y
                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, auxPos);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            } else if (axis == 1) {//Z
                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, auxPos);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, z);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, z + width);
            } else {//X
                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, auxPos);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, auxPos);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, x);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            }
        }
    }

    private final Mesher blockMesher = new Mesher();
    private final Mesher secondaryBlockMesher = new Mesher();

    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets) {
        this(world, modelManager, emitMeshlets, false);
    }
    /** 创建并复用区段建面工作区；所有数组均属于当前构建线程。 */
    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets, boolean generateOccupancy) {
        this.world = world;
        this.modelMan = modelManager;
        if (generateOccupancy && BUILD_OCCUPANCY_SET) {
            this.occupancy = new OccupancySet();
        } else {
            this.occupancy = null;
        }
    }

    // ---- 元数据编码 -----------------------------------------------------
    private static long getQuadTyping(long metadata) {
        if (ModelQueries.overflowsLeaf(metadata)) {
            return 0b111L & (0b000_000_010_100L >> 3);
        }
        return 0b111L&(0b000_000_010_100L>>(ModelQueries._isTranslucent(metadata)*6+ModelQueries._isDoubleSided(metadata)*3));
    }

    private static long packPartialQuadData(int modelId, long state, long metadata) {
        //This uses hardcoded data to shuffle things
        long lightAndBiome =  (state&((0x1FFL<<47)|(0xFFL<<56)))>>>1;
        lightAndBiome &= ~(ModelQueries._notIsBiomeColoured(metadata) * (0x1FFL << 46));//46 not 47 because is already shifted by 1 THIS WASTED 4 HOURS ;-; aaaaaAAAAAA
        lightAndBiome &= ~(ModelQueries._isFullyOpaque(metadata)*(0xFFL << 55));//If its fully opaque it always uses neighbor light?

        long quadData = lightAndBiome;
        quadData |= Integer.toUnsignedLong(modelId)<<26;
        quadData |= getQuadTyping(metadata);//Returns the typing already shifted by 1
        return quadData;
    }

    //Biomes of one layer plus the blend margin (-1 = air, which takes the blended voxel's own biome)
    private final int[] blendBiomeGrid = new int[(32 + 2 * 7) * (32 + 2 * 7)];

    /**
     * 1.44.3: water surfaces blend their biome colour too (the open sea showed hard borders between ocean biomes). A
     * surface water voxel (no water above it) gets a water palette index in its quad's biome field and bit 63; the
     * fluid encoders keep both, and quad_util reads the water palette for fluid models with bit 63 set. Unlike grass,
     * coarse LODs keep a radius of at least one cell, so far ocean borders stay soft too.
     */
    private void applyWaterBlend(long[] raw, int neighborMask, boolean neighborsLoaded, int lvl) {
        int radiusBlocks = Math.min(me.cortex.voxy.client.config.VoxyConfig.CONFIG.effectiveBiomeBlendRadius(), 7);
        if (radiusBlocks <= 0) return;
        int radius = Math.max(1, Math.round(radiusBlocks / (float) (1 << lvl)));
        var colours = this.modelMan.blendPalette().snapshot();
        if (colours.rowBaseByModelId().length == 0) return;
        if (this.isSingleBiome(raw, neighborMask, neighborsLoaded)) return;
        var palette = this.modelMan.waterBlendPalette();
        int window = radius * 2 + 1;
        int sampleCount = window * window;
        int ext = 32 + 2 * radius;
        int[] grid = this.blendBiomeGrid;
        int gridLayer = -1;
        boolean layerMixed = false;
        for (int i = 0; i < 32 * 32 * 32; i++) {
            long metadata = this.sectionData[i * 2 + 1];
            if (metadata == 0 || !ModelQueries.isFluid(metadata) || !ModelQueries.isBiomeColoured(metadata)) continue;
            if (this.fluidKind(i) != 1) continue;//Water only
            int y = i >> 10;
            if (y < 31 ? this.fluidKind(i + 1024) == 1 : this.rawFluidKind(this.neighboringFaces[3 * 32 * 32 + (i & 31) + ((i >> 5) & 31) * 32]) == 1) {
                continue;//Not a surface: its top is never drawn
            }
            int x = i & 31, z = (i >> 5) & 31;
            if (y != gridLayer) {
                gridLayer = y;
                int first = -1;
                layerMixed = false;
                for (int gz = 0; gz < ext; gz++) {
                    for (int gx = 0; gx < ext; gx++) {
                        int biome = this.blendSampleBiome(raw, gx - radius, gz - radius, y, -1, neighborMask, neighborsLoaded);
                        grid[gx + gz * ext] = biome;
                        if (biome >= 0) {
                            if (first < 0) first = biome;
                            else layerMixed |= biome != first;
                        }
                    }
                }
            }
            if (!layerMixed) continue;
            int centerBiome = (int) ((raw[i] >>> 47) & 0x1FF);
            int modelId = (int) ((this.sectionData[i * 2] >>> 26) & 0xFFFF);
            boolean mixed = false;
            boolean unavailable = false;
            int red = 0, green = 0, blue = 0;
            for (int dz = 0; dz < window && !unavailable; dz++) {
                int row = x + (z + dz) * ext;
                for (int dx = 0; dx < window; dx++) {
                    int biome = grid[row + dx];
                    if (biome < 0) biome = centerBiome;
                    mixed |= biome != centerBiome;
                    int colour = colours.colourOf(modelId, biome);
                    if (colour == -1) { unavailable = true; break; }
                    red += colour & 0xFF;
                    green += (colour >>> 8) & 0xFF;
                    blue += (colour >>> 16) & 0xFF;
                }
            }
            if (!mixed || unavailable) continue;
            int blended = red / sampleCount | (green / sampleCount) << 8 | (blue / sampleCount) << 16;
            int index = palette.indexFor(blended);
            if (index < 0) continue;
            long quad = this.sectionData[i * 2];
            quad &= ~(0x1FFL << 46);
            quad |= (long) (index & 0x1FF) << 46;
            this.sectionData[i * 2] = quad | 1L << 63;
        }
    }

    private void applyBiomeBlend(long[] raw, int neighborMask, boolean neighborsLoaded, int lvl) {
        // Radius is in blocks like vanilla's Biome Blend; one LOD cell spans 2^lvl blocks, so far
        // LODs blend over the same world distance instead of radius*2^lvl blocks.
        int radiusBlocks = Math.min(me.cortex.voxy.client.config.VoxyConfig.CONFIG.effectiveBiomeBlendRadius(), 7);
        int radius = Math.round(radiusBlocks / (float) (1 << lvl));
        if (radius <= 0) return;

        var palette = this.modelMan.blendPalette();
        var colours = palette.snapshot();
        if (colours.rowBaseByModelId().length == 0) return;
        if (this.isSingleBiome(raw, neighborMask, neighborsLoaded)) return;//Nothing to blend
        int window = radius * 2 + 1;
        int sampleCount = window * window;
        int ext = 32 + 2 * radius;
        int[] grid = this.blendBiomeGrid;
        int gridLayer = -1;
        boolean layerMixed = false;

        for (int i = 0; i < 32 * 32 * 32; i++) {
            long metadata = this.sectionData[i * 2 + 1];
            if (metadata == 0 || !ModelQueries.isBiomeColoured(metadata)) continue;
            //Blocks that merely contain water (waterlogged) keep their own tint path
            if (!ModelQueries.isFluid(metadata) && ModelQueries.containsFluid(metadata)) continue;
            //Fluid quads get their palette bits replaced by the fluid shape/step encoding, so blending them is wasted;
            // 1.44.3: every fluid is skipped (bit 63 on a fluid quad now means the water palette, see applyWaterBlend)
            if (ModelQueries.isFluid(metadata) || this.fluidKind(i) != 0) continue;
            //A voxel whose faces are all hidden emits nothing, so its colour is never seen (most of a canopy or a lawn)
            if (!this.blendVoxelVisible(i, metadata)) continue;

            int x = i & 31, z = (i >> 5) & 31, y = i >> 10;
            if (y != gridLayer) {
                //Each layer's samples are read once (window^2 per voxel before), and a single-biome layer is skipped
                gridLayer = y;
                int first = -1;
                layerMixed = false;
                for (int gz = 0; gz < ext; gz++) {
                    for (int gx = 0; gx < ext; gx++) {
                        int biome = this.blendSampleBiome(raw, gx - radius, gz - radius, y, -1, neighborMask, neighborsLoaded);
                        grid[gx + gz * ext] = biome;
                        if (biome >= 0) {
                            if (first < 0) first = biome;
                            else layerMixed |= biome != first;
                        }
                    }
                }
            }
            if (!layerMixed) continue;

            int centerBiome = (int)((raw[i] >>> 47) & 0x1FF);
            int modelId = (int)((this.sectionData[i * 2] >>> 26) & 0xFFFF);
            boolean mixed = false;
            boolean unavailable = false;
            int red = 0, green = 0, blue = 0;
            for (int dz = 0; dz < window && !unavailable; dz++) {
                int row = x + (z + dz) * ext;
                for (int dx = 0; dx < window; dx++) {
                    int biome = grid[row + dx];
                    if (biome < 0) biome = centerBiome;
                    mixed |= biome != centerBiome;
                    int colour = colours.colourOf(modelId, biome);
                    if (colour == -1) { unavailable = true; break; }
                    red += colour & 0xFF;
                    green += (colour >>> 8) & 0xFF;
                    blue += (colour >>> 16) & 0xFF;
                }
            }
            if (!mixed || unavailable) continue;
            int blended = red / sampleCount | (green / sampleCount) << 8 | (blue / sampleCount) << 16;
            int index = palette.indexFor(blended);
            if (index < 0) continue;
            long quad = this.sectionData[i * 2];
            quad &= ~((0x1FFL << 46) | (0xFL << 42));
            quad |= (long)(index & 0x1FF) << 46;
            quad |= (long)((index >>> 9) & 0xF) << 42;
            this.sectionData[i * 2] = quad | 1L << 63;
        }
    }


    /**
     * False when every face of the voxel is hidden inside the section: an opaque block among opaque blocks, or a
     * distant-leaf voxel among leaves and solids (the cards are skipped then, see leafCardAo). Edge voxels count as
     * visible since their outer neighbour is not checked here.
     */
    private boolean blendVoxelVisible(int i, long metadata) {
        int x = i & 31, z = (i >> 5) & 31, y = i >> 10;
        if (x == 0 || x == 31 || y == 0 || y == 31 || z == 0 || z == 31) return true;
        boolean leaf = ModelQueries.overflowsLeaf(metadata);
        if (!leaf && !ModelQueries.isFullyOpaque(metadata)) return true;
        for (int offset : BLEND_FACE_OFFSETS) {
            long m = this.sectionData[(i + offset) * 2 + 1];
            if (leaf ? !isAoOccluder(m) : (m == 0 || !ModelQueries.isFullyOpaque(m))) return true;
        }
        return false;
    }

    private static final int[] BLEND_FACE_OFFSETS = {1, -1, 32, -32, 1024, -1024};

    //1.47.0: the grass/leaf and the water blend both ask; scanned (32768 voxels) once per mesh. 0 not computed, 1 yes, 2 no
    private int singleBiomeState;

    private boolean isSingleBiome(long[] raw, int neighborMask, boolean neighborsLoaded) {
        if (this.singleBiomeState == 0) {
            this.singleBiomeState = this.computeSingleBiome(raw, neighborMask, neighborsLoaded) ? 1 : 2;
        }
        return this.singleBiomeState == 1;
    }

    private boolean computeSingleBiome(long[] raw, int neighborMask, boolean neighborsLoaded) {
        int biome = -1;
        for (long sample : raw) {
            if (Mapper.isAir(sample)) continue;
            int b = (int)((sample >>> 47) & 0x1FF);
            if (biome == -1) biome = b;
            else if (b != biome) return false;
        }
        if (neighborsLoaded) {
            for (int face : new int[]{0, 1, 4, 5}) {
                if ((neighborMask & (1 << face)) == 0) continue;
                int base = face == 0 ? 0 : face == 1 ? 1024 : face == 4 ? 4096 : 5120;
                for (int j = 0; j < 1024; j++) {
                    long sample = this.neighboringFaces[base + j];
                    if (sample == 0 || Mapper.isAir(sample)) continue;
                    if ((int)((sample >>> 47) & 0x1FF) != biome) return false;
                }
            }
        }
        return true;
    }

    /** Biome at (nx, nz) for blending; beyond the section it reads the neighbour face slice, else repeats the edge. */
    private int blendSampleBiome(long[] raw, int nx, int nz, int y, int fallback, int neighborMask, boolean neighborsLoaded) {
        int cz = Math.max(0, Math.min(31, nz));
        int cx = Math.max(0, Math.min(31, nx));
        if (neighborsLoaded && (nx < 0 || nx > 31 || nz < 0 || nz > 31)) {
            long sample = 0;
            if (nx < 0 && (neighborMask & 1) != 0) sample = this.neighboringFaces[cz | (y << 5)];
            else if (nx > 31 && (neighborMask & 2) != 0) sample = this.neighboringFaces[(cz | (y << 5)) + 1024];
            else if (nz < 0 && (neighborMask & 16) != 0) sample = this.neighboringFaces[(cx | (y << 5)) + 4096];
            else if (nz > 31 && (neighborMask & 32) != 0) sample = this.neighboringFaces[(cx | (y << 5)) + 5120];
            if (sample != 0 && !Mapper.isAir(sample)) return (int)((sample >>> 47) & 0x1FF);
        }
        long sample = raw[cx | (cz << 5) | (y << 10)];
        return Mapper.isAir(sample) ? fallback : (int)((sample >>> 47) & 0x1FF);
    }

    private long[] caveScratch;
    private boolean dimensionHasSkyLight = true;

    public void setDimensionHasSkyLight(boolean hasSkyLight) {
        this.dimensionHasSkyLight = hasSkyLight;
    }

    /**
     * Cave culling (option): unlit air (block and sky light 0) with a fully opaque block above it in the same column of
     * this section is meshed as that block (light 0), so cave walls nobody can see from outside are not emitted and the
     * filled region only shows a cap where it meets lit air (a cave entrance). Air with nothing solid above it stays air:
     * all-air sections ingested without a light layer are stored as light 0 and must not be filled. Daylight dimensions
     * only (everything is unlit in the Nether and the End). Works on a copy; the stored world data is untouched.
     */
    private long[] caveFilled(long[] raw) {
        if (!me.cortex.voxy.client.config.VoxyConfig.CONFIG.caveCulling) return raw;
        if (!this.dimensionHasSkyLight) return raw;
        if (this.caveScratch == null) this.caveScratch = new long[32 * 32 * 32];
        long[] out = this.caveScratch;
        System.arraycopy(raw, 0, out, 0, out.length);
        final var rawModelIds = this.modelMan._unsafeRawAccess();
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                long cover = 0;
                boolean covered = false;
                for (int y = 31; y >= 0; y--) {
                    int idx = WorldSection.getIndex(x, y, z);
                    long block = raw[idx];
                    int modelId = 0;
                    if (!Mapper.isAir(block)) {
                        int blockId = Mapper.getBlockId(block);
                        modelId = blockId < rawModelIds.length ? rawModelIds[blockId] : -1;
                        java.lang.invoke.VarHandle.acquireFence();
                    }
                    if (modelId == 0) {//air (or a model that meshes as air)
                        if (covered && (block >>> 56) == 0) {
                            out[idx] = cover & ~(0xFFL << 56);
                        }
                    } else if (modelId > 0) {
                        long metadata = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(metadata) && !ModelQueries.isFluid(metadata) && !ModelQueries.containsFluid(metadata)) {
                            covered = true;
                            cover = block;
                        }
                    }
                }
            }
        }
        return out;
    }

    private int prepareSectionData(final long[] rawSectionData) {
        final var sectionData = this.sectionData;
        final var rawModelIds = this.modelMan._unsafeRawAccess();
        long opaque = 0;
        long notEmpty = 0;
        long pureFluid = 0;
        long partialFluid = 0;

        int neighborAcquireMskAndFlags = 0;//-+x, -+z, -+y
        //1.45.1: last-block memo. Sections are long runs of one block (stone, water, dirt), so most voxels skip the
        // model id fence, the uploaded check and the metadata lookup. Output is unchanged: a published model id and
        // its metadata never change within a pass, and the first failed lookup still returns before anything is memoised.
        int prevBlockId = -1, prevModelId = 0;
        long prevModelMetadata = 0;
        int i = 0;
        for (int q = 0; q < 512; q++) {
            for (int j = 0; j < 64; i++, j++) {
                long block = rawSectionData[i];//Get the block mapping
                this.biomeIds[i] = (short) Mapper.getBiomeId(block);
                if (Mapper.isAir(block)) {//If it is air, just emit lighting
                    sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                    sectionData[i * 2 + 1] = 0;
                } else {
                    int blockId = Mapper.getBlockId(block);
                    int modelId;
                    long modelMetadata;
                    if (blockId == prevBlockId) {
                        modelId = prevModelId;
                        modelMetadata = prevModelMetadata;
                    } else {
                        modelId = rawModelIds[blockId];
                        java.lang.invoke.VarHandle.acquireFence();//Pairs with ModelFactory's release before publishing the id
                        if (modelId == -1 || !this.modelMan.isModelUploaded(modelId)) {//Not baked, or baked but not on the GPU yet
                            return blockId | (1 << 31);
                        }
                        modelMetadata = modelId == 0 ? 0 : this.modelMan.getModelMetadataFromClientId(modelId);
                        prevBlockId = blockId;
                        prevModelId = modelId;
                        prevModelMetadata = modelMetadata;
                    }
                    if (modelId == 0) {//modelId == 0, its basicly air so set it as air
                        sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                        sectionData[i * 2 + 1] = 0;
                    } else {

                        sectionData[i * 2] = packPartialQuadData(modelId, block, modelMetadata);
                        sectionData[i * 2 + 1] = modelMetadata;

                        notEmpty |= 1L << j;
                        opaque |= ModelQueries._isFullyOpaque(modelMetadata)<<j;
                        pureFluid |= ModelQueries._isFluid(modelMetadata)<<j;
                        partialFluid |= ModelQueries._containsFluid(modelMetadata)<<j;
                    }
                }
            }
            if (notEmpty != 0) {
                long nonOpaque = (notEmpty^opaque)&~pureFluid;
                long fluid = pureFluid|partialFluid;
                this.opaqueMasks[(i >> 5) - 2] = (int) opaque;
                this.opaqueMasks[(i >> 5) - 1] = (int) (opaque>>>32);
                this.nonOpaqueMasks[(i >> 5) - 2] = (int) nonOpaque;
                this.nonOpaqueMasks[(i >> 5) - 1] = (int) (nonOpaque>>>32);
                this.fluidMasks[(i >> 5) - 2] = (int) fluid;
                this.fluidMasks[(i >> 5) - 1] = (int) (fluid>>>32);

                neighborAcquireMskAndFlags |= getNeighborMsk(notEmpty, i);
                neighborAcquireMskAndFlags |= opaque!=0?(1<<6):0;

                opaque = 0;
                notEmpty = 0;
                pureFluid = 0;
                partialFluid = 0;
            }
        }
        return neighborAcquireMskAndFlags;
    }

    private static int getNeighborMsk(long notEmpty, int i) {
        int packedEmpty = (int) ((notEmpty >>>32)| notEmpty);

        int neighborMsk = 0;
        //-+x
        neighborMsk += packedEmpty&1;//-x
        neighborMsk += (packedEmpty>>>30)&0b10;//+x

        //notEmpty = (notEmpty != 0)?1:0;
        neighborMsk += ((((i - 1) >> 10) == 0) ? 0b100 : 0)*(packedEmpty!=0?1:0);//-y
        neighborMsk += ((((i - 1) >> 10) == 31) ? 0b1000 : 0)*(packedEmpty!=0?1:0);//+y
        neighborMsk += (((((i - 33) >> 5) & 0x1F) == 0) ? 0b10000 : 0)*(((int) notEmpty)!=0?1:0);//-z
        neighborMsk += (((((i - 1) >> 5) & 0x1F) == 31) ? 0b100000 : 0)*((notEmpty >>>32)!=0?1:0);//+z
        return neighborMsk;
    }

    private void acquireNeighborData(WorldSection section, int msk) {
        //TODO: fixme!!! its probably more efficent to just access the raw section array on demand instead of copying it
        if ((msk&1)!=0) {//-x
            var sec = this.world.acquire(section.lvl, section.x - 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i] = raw[(i<<5)+31];//pull the +x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&2)!=0) {//+x
            var sec = this.world.acquire(section.lvl, section.x + 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32] = raw[(i<<5)];//pull the -x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&4)!=0) {//-y
            var sec = this.world.acquire(section.lvl, section.x, section.y - 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            //A y layer is contiguous (index = y<<10 | z<<5 | x): one bulk copy, same elements as the old per-index loop
            System.arraycopy(raw, 0x1F<<10, this.neighboringFaces, 32*32*2, 32*32);//pull the +y faces from the section
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&8)!=0) {//+y
            var sec = this.world.acquire(section.lvl, section.x, section.y + 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            System.arraycopy(raw, 0, this.neighboringFaces, 32*32*3, 32*32);//pull the -y faces from the section
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&16)!=0) {//-z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z - 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            //A z layer is 32 contiguous x rows: face index (y<<5)|x <- raw (y<<10)|(z<<5)|x, as BitMath.expand(i, 0b11111_00000_11111) did
            for (int y = 0; y < 32; y++) {
                System.arraycopy(raw, (y<<10)|(0x1F<<5), this.neighboringFaces, 32*32*4 + (y<<5), 32);//pull the +z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&32)!=0) {//+z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z + 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int y = 0; y < 32; y++) {
                System.arraycopy(raw, y<<10, this.neighboringFaces, 32*32*5 + (y<<5), 32);//pull the -z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
    }

    // ---- 流体描述和形状编码 -------------------------------------------
    private static final long LM = (0xFFL << 55);

    private int fluidModelId(int voxelIndex) {
        long quad = this.sectionData[voxelIndex * 2];
        long metadata = this.sectionData[voxelIndex * 2 + 1];
        int modelId = (int) ((quad >>> 26) & 0xFFFF);
        return ModelQueries.containsFluid(metadata)
                ? this.modelMan.getFluidClientStateId(modelId)
                : modelId;
    }

    //Per-voxel fluid kind + 1 (0 = not looked up yet), cleared per section: fluid meshing asks the same voxels many
    // times (about 130 lookups per surface voxel)
    private final byte[] fluidKindCache = new byte[32 * 32 * 32];

    private int fluidKind(int voxelIndex) {
        int cached = this.fluidKindCache[voxelIndex];
        if (cached != 0) return cached - 1;
        int kind = hasFluid(voxelIndex) ? this.modelMan.getVanillaFluidKind(fluidModelId(voxelIndex)) : 0;
        this.fluidKindCache[voxelIndex] = (byte) (kind + 1);
        return kind;
    }

    private int rawFluidModelId(long raw) {
        if (Mapper.isAir(raw)) return 0;
        int modelId = this.modelMan.getModelId(Mapper.getBlockId(raw));
        long metadata = this.modelMan.getModelMetadataFromClientId(modelId);
        return ModelQueries.containsFluid(metadata)
                ? this.modelMan.getFluidClientStateId(modelId)
                : ModelQueries.isFluid(metadata) ? modelId : 0;
    }

    private int rawFluidKind(long raw) {
        int modelId = rawFluidModelId(raw);
        return modelId == 0 ? 0 : this.modelMan.getVanillaFluidKind(modelId);
    }

    private long rawModelMetadata(long raw) {
        if (Mapper.isAir(raw)) return 0;
        int modelId = this.modelMan.getModelId(Mapper.getBlockId(raw));
        return this.modelMan.getModelMetadataFromClientId(modelId);
    }

    private int rawFluidHeight(long raw) {
        int modelId = rawFluidModelId(raw);
        return modelId == 0 ? 0 : ModelQueries.fluidHeight(
                this.modelMan.getModelMetadataFromClientId(modelId));
    }

    private long horizontalNeighborRaw(int x, int y, int z) {
        if (x == -1 && z >= 0 && z < 32) return this.neighboringFaces[z + y * 32];
        if (x == 32 && z >= 0 && z < 32) return this.neighboringFaces[32 * 32 + z + y * 32];
        if (z == -1 && x >= 0 && x < 32) return this.neighboringFaces[4 * 32 * 32 + x + y * 32];
        if (z == 32 && x >= 0 && x < 32) return this.neighboringFaces[5 * 32 * 32 + x + y * 32];
        return 0;
    }

    private int effectiveRawFluidHeight(long raw, int x, int y, int z, int kind) {
        int height = rawFluidHeight(raw);
        if (kind == 0 || y == 31) return height;
        return rawFluidKind(horizontalNeighborRaw(x, y + 1, z)) == kind ? 9 : height;
    }

    private int fluidDescriptor(int voxelIndex) {
        int modelId = fluidModelId(voxelIndex);
        long metadata = this.modelMan.getModelMetadataFromClientId(modelId);
        return (ModelQueries.isBiomeColoured(metadata) ? 1 << 5 : 0) | ModelQueries.fluidHeight(metadata);
    }

    private int effectiveFluidHeight(int voxelIndex) {
        int height = fluidDescriptor(voxelIndex) & 31;
        int y = voxelIndex >>> 10;
        int kind = fluidKind(voxelIndex);
        if (kind != 0 && y < 31 && fluidKind(voxelIndex + 1024) == kind) return 9;
        if (kind != 0 && y == 31) {
            int x = voxelIndex & 31;
            int z = (voxelIndex >>> 5) & 31;
            if (rawFluidKind(this.neighboringFaces[3 * 32 * 32 + x + z * 32]) == kind) return 9;
        }
        return height;
    }

    private float fluidCornerHeight(int voxelIndex, int cornerX, int cornerZ) {
        int kind = fluidKind(voxelIndex);
        if (kind == 0) return effectiveFluidHeight(voxelIndex);
        int x = voxelIndex & 31;
        int z = (voxelIndex >>> 5) & 31;
        int y = voxelIndex >>> 10;
        float weightedHeight = 0.0f;
        float weight = 0.0f;
        for (int dz = cornerZ - 1; dz <= cornerZ; dz++) {
            for (int dx = cornerX - 1; dx <= cornerX; dx++) {
                int sx = x + dx;
                int sz = z + dz;
                float sampleHeight;
                if (sx >= 0 && sx < 32 && sz >= 0 && sz < 32) {
                    int sample = sx | (sz << 5) | (y << 10);
                    if (fluidKind(sample) == kind) {
                        sampleHeight = effectiveFluidHeight(sample);
                    } else {
                        sampleHeight = ModelQueries.isFullyOpaque(this.sectionData[sample * 2 + 1]) ? -1.0f : 0.0f;
                    }
                } else {
                    long raw = horizontalNeighborRaw(sx, y, sz);
                    if (rawFluidKind(raw) == kind) {
                        sampleHeight = effectiveRawFluidHeight(raw, sx, y, sz, kind);
                    } else {
                        sampleHeight = ModelQueries.isFullyOpaque(rawModelMetadata(raw)) ? -1.0f : 0.0f;
                    }
                }
                if (sampleHeight >= 9.0f) return 9.0f;
                if (sampleHeight >= 0.0f) {
                    float sampleWeight = sampleHeight >= 7.2f ? 10.0f : 1.0f;
                    weightedHeight += sampleHeight * sampleWeight;
                    weight += sampleWeight;
                }
            }
        }
        return weight > 0.0f ? weightedHeight / weight : effectiveFluidHeight(voxelIndex);
    }

    private static int encodeFluidCornerHeight(float height) {
        if (height <= 0.01f) return 0;
        if (height >= 8.5f) return 7;
        if (height >= 6.5f) return 6;
        return Math.max(1, Math.min(5, Math.round(height) - 1));
    }

    //The shader only treats a quad as shaped when the payload's upper nibble (bits 8-11, stored at quad bits 42-45) is
    // non-zero (quad_format quadHasFluidShape). c3 is a top corner for every caller and a real fluid corner never
    // encodes to 0, but keep that true explicitly: a shape that lost its flag would draw as a full-height block face.
    private static int packFluidCorners(float c0, float c1, float c2, float c3) {
        int packed = encodeFluidCornerHeight(c0)
                | (encodeFluidCornerHeight(c1) << 3)
                | (encodeFluidCornerHeight(c2) << 6)
                | (encodeFluidCornerHeight(c3) << 9);
        if ((packed >>> 8) == 0) {
            packed |= 1 << 9;
        }
        return packed;
    }

    private long encodeFluidStep(long quad, int lowerHeight, int voxelIndex) {
        if (lowerHeight <= 0) return quad;
        long waterBlend = quad & ((0x1FFL << 46) | (1L << 63));
        quad &= ~((0xFL << 42) | (0x1FFL << 46) | (1L << 63));
        quad |= ((long) lowerHeight) << 42;
        quad |= fluidColourBits(waterBlend, voxelIndex);
        return quad;
    }

    private long encodeFluidShape(long quad, int payload, int voxelIndex) {
        long waterBlend = quad & ((0x1FFL << 46) | (1L << 63));
        quad &= ~((0xFL << 42) | (0x1FFL << 46) | (1L << 63));
        quad |= ((long) ((payload >>> 8) & 0xF)) << 42;
        quad |= fluidColourBits(waterBlend, voxelIndex);
        return quad;
    }

    //1.44.3: a blended water quad (bit 63, see applyWaterBlend) keeps its water palette index; otherwise the biome id
    private long fluidColourBits(long waterBlend, int voxelIndex) {
        return (waterBlend & (1L << 63)) != 0 ? waterBlend : ((long) this.biomeIds[voxelIndex] & 0x1FFL) << 46;
    }

    private static long maxQuadLight(long a, long b) {
        final long SKYMSK = 0xFL << 55;
        final long BLKMSK = 0xFL << 59;
        return Math.max(a & SKYMSK, b & SKYMSK) | Math.max(a & BLKMSK, b & BLKMSK);
    }
    // ---- 面剔除与四边形编码 -------------------------------------------
    private static boolean shouldMeshNonOpaqueBlockFace(int face, long quad, long meta, long neighborQuad, long neighborMeta) {
        if (ModelQueries.overflowsLeaf(meta)) {
            return ModelQueries.faceExists(meta, face);
        }
        if (((quad^neighborQuad)&(0xFFFFL<<26))==0 && (DISABLE_CULL_SAME_OCCLUDES || ModelQueries.cullsSame(meta))) return false;//This is a hack, if the neigbor and this are the same, dont mesh the face// TODO: FIXME
        if (!ModelQueries.faceExists(meta, face)) return false;//Dont mesh if no face
        if (ModelQueries.faceCanBeOccluded(meta, face)) //TODO: maybe enable this
          if (ModelQueries.faceOccludes(neighborMeta, face^1)) return false;
        return true;
    }

    private void putNonOpaqueQuad(Mesher mesher, long data, long meta, int voxelIdx) {
        if (ModelQueries.overflowsLeaf(meta)) {
            int ao = this.leafCardAo(voxelIdx, mesher.axis);
            if (ao < 0) {
                mesher.skip(1);//Buried in leaves/solids on all six sides: its cards cannot be seen
            } else {
                mesher.putNextUnmerged(data, ao);
            }
            return;
        }
        int modelId = (int) ((data >>> 26) & 0xFFFF);
        int ext = this.modelMan.getExtMaterial(modelId);
        if ((ext & LodShaderExtensions.MATERIAL_UNMERGED) != 0 && this.sectionLvl == 0) {
            //LOD shader extensions (Gale sway): one voxel per quad at LOD 0, so per-vertex offsets cannot crack at
            // T-junctions; the size bits carry the column anchor (quad_util setupQuad reads them back)
            int x = voxelIdx & 31, z = (voxelIdx >> 5) & 31, y = voxelIdx >> 10;
            mesher.putNextUnmerged(data, this.foliageAnchor(x, y, z, ext));
            return;
        }
        int shape = this.modelMan.getLodShape(modelId);
        if (LodGroundShapes.hasShapedQuads(shape)) {
            //Sloped/lowered rails and Twigs floor items: unmerged, the size bits carry the shape (LodGroundShapes)
            int x = voxelIdx & 31, z = (voxelIdx >> 5) & 31, y = voxelIdx >> 10;
            boolean topFace = mesher.axis == 0 && (data & 1) != 0;
            mesher.putNextUnmerged(data, LodGroundShapes.payload(this.shapeLookup, x, y, z, shape, topFace, this.voxelHash(x, y, z)));
        } else {
            mesher.putNext(data);
        }
    }

    // ---- 铁轨坡度与地面小物件 ------------------------------------------
    private final LodGroundShapes.ShapeLookup shapeLookup = this::lodShapeAt;
    private int sectionX, sectionY, sectionZ, sectionLvl;

    /**
     * Column anchor of an unmerged foliage quad (LodShaderExtensions.MATERIAL_ANCHOR_*): like Gale, only the first block
     * of a column is pinned; a block whose root-side neighbour has the same material and anchor continues the column
     * and bends with it. 0 = free, 1 = bottom edge pinned, 2 = top edge pinned.
     */
    private int foliageAnchor(int x, int y, int z, int ext) {
        int mode = (ext >>> LodShaderExtensions.MATERIAL_ANCHOR_SHIFT) & 3;
        if (mode != 1 && mode != 2) return 0;
        int root = this.extMaterialAt(x, mode == 1 ? y - 1 : y + 1, z);
        int columnMask = 31 | (3 << LodShaderExtensions.MATERIAL_ANCHOR_SHIFT);
        return (root & columnMask) == (ext & columnMask) ? 0 : mode;
    }

    /** LOD shader extension material word of a voxel, also one voxel into the face neighbours (0 when unknown). */
    private int extMaterialAt(int x, int y, int z) {
        int modelId = this.modelIdAt(x, y, z);
        return modelId < 0 ? 0 : this.modelMan.getExtMaterial(modelId);
    }

    /** LodGroundShapes bits of a voxel, also one voxel into the face neighbours (0 where nothing is known). */
    private int lodShapeAt(int x, int y, int z) {
        int modelId = this.modelIdAt(x, y, z);
        return modelId < 0 ? 0 : this.modelMan.getLodShape(modelId);
    }

    /** Model id of a voxel, also one voxel into the acquired face neighbours; -1 for air or unknown. */
    private int modelIdAt(int x, int y, int z) {
        if ((x | y | z) >= 0 && x < 32 && y < 32 && z < 32) {
            int idx = x | (z << 5) | (y << 10);
            if (this.sectionData[idx * 2 + 1] == 0) return -1;//air
            return (int) ((this.sectionData[idx * 2] >>> 26) & 0xFFFF);
        }
        //Same face-neighbour slices as leaf AO, only when that neighbour was acquired for this section
        int out = (x < 0 || x > 31 ? 1 : 0) + (y < 0 || y > 31 ? 1 : 0) + (z < 0 || z > 31 ? 1 : 0);
        if (out != 1 || x < -1 || x > 32 || y < -1 || y > 32 || z < -1 || z > 32) return -1;
        int bit, slice;
        if (x < 0 || x > 31) { bit = x < 0 ? 0 : 1; slice = z | (y << 5); }
        else if (y < 0 || y > 31) { bit = y < 0 ? 2 : 3; slice = x | (z << 5); }
        else { bit = z < 0 ? 4 : 5; slice = x | (y << 5); }
        if ((this.leafAoNeighborMsk & (1 << bit)) == 0) return -1;
        long raw = this.neighboringFaces[bit * 1024 + slice];
        if (Mapper.isAir(raw)) return -1;
        int modelId = this.modelMan._unsafeRawAccess()[Mapper.getBlockId(raw)];
        java.lang.invoke.VarHandle.acquireFence();
        return modelId;
    }

    private int voxelHash(int x, int y, int z) {
        int h = (((this.sectionX << 5) + x) << this.sectionLvl) * 0x8da6b343;
        h ^= (((this.sectionY << 5) + y) << this.sectionLvl) * 0xd8163841;
        h ^= (((this.sectionZ << 5) + z) << this.sectionLvl) * 0xcb1ab31f;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        return h ^ (h >>> 15);
    }

    // ---- 树叶卡片环境光遮蔽 --------------------------------------------
    // Vanilla smooth lighting darkens Rainbow's Foliage cards inside canopies: leaves have full
    // collision so they count as AO occluders (shade brightness 0.2). Approximate it per card corner
    // from the voxel's 3x3x3 neighbourhood, 2 bits per corner, decoded in the vertex shader.
    private static final float AO_OCCLUDER = 0.2f, AO_OPEN = 1.0f, AO_UNKNOWN = 0.6f;
    private final float[] leafAoNeighbourhood = new float[27];
    private int leafAoCachedIdx = -1;
    private boolean leafAoCachedBuried;
    private boolean leafAoFullCached;
    private int leafAoNeighborMsk;
    private boolean leafAoEnabled = true;

    private static boolean isAoOccluder(long metadata) {
        return metadata != 0 && (ModelQueries.isFullyOpaque(metadata) || ModelQueries.overflowsLeaf(metadata));
    }

    private float leafAoBrightness(int x, int y, int z) {
        if ((x | y | z) >= 0 && x < 32 && y < 32 && z < 32) {
            return isAoOccluder(this.sectionData[(x | (z << 5) | (y << 10)) * 2 + 1]) ? AO_OCCLUDER : AO_OPEN;
        }
        //Only face-adjacent samples one voxel outside the section are known (neighbour face slices)
        int out = (x < 0 || x > 31 ? 1 : 0) + (y < 0 || y > 31 ? 1 : 0) + (z < 0 || z > 31 ? 1 : 0);
        if (out != 1) return AO_UNKNOWN;
        int bit, slice;
        if (x < 0 || x > 31) { bit = x < 0 ? 0 : 1; slice = z | (y << 5); }
        else if (y < 0 || y > 31) { bit = y < 0 ? 2 : 3; slice = x | (z << 5); }
        else { bit = z < 0 ? 4 : 5; slice = x | (y << 5); }
        if ((this.leafAoNeighborMsk & (1 << bit)) == 0) return AO_UNKNOWN;
        long raw = this.neighboringFaces[bit * 1024 + slice];
        if (Mapper.isAir(raw)) return AO_OPEN;
        int modelId = this.modelMan._unsafeRawAccess()[Mapper.getBlockId(raw)];
        java.lang.invoke.VarHandle.acquireFence();
        if (modelId < 0) return AO_UNKNOWN;
        return isAoOccluder(this.modelMan.getModelMetadataFromClientId(modelId)) ? AO_OCCLUDER : AO_OPEN;
    }

    private void cacheLeafAoNeighbourhood(int idx) {
        if (idx == this.leafAoCachedIdx) return;
        this.leafAoCachedIdx = idx;
        int x = idx & 31, z = (idx >> 5) & 31, y = idx >> 10;
        //The six face neighbours first: most canopy voxels are buried and need nothing else (nor does AO off)
        float[] n = this.leafAoNeighbourhood;
        n[13] = AO_OCCLUDER;
        n[4] = this.leafAoBrightness(x, y - 1, z);
        n[22] = this.leafAoBrightness(x, y + 1, z);
        n[12] = this.leafAoBrightness(x - 1, y, z);
        n[14] = this.leafAoBrightness(x + 1, y, z);
        n[10] = this.leafAoBrightness(x, y, z - 1);
        n[16] = this.leafAoBrightness(x, y, z + 1);
        this.leafAoCachedBuried = n[4] == AO_OCCLUDER && n[22] == AO_OCCLUDER//-y +y
                && n[12] == AO_OCCLUDER && n[14] == AO_OCCLUDER//-x +x
                && n[10] == AO_OCCLUDER && n[16] == AO_OCCLUDER;//-z +z
        this.leafAoFullCached = false;
    }

    /** The edge and corner neighbours of the cached voxel, only needed for corner AO. */
    private void cacheLeafAoCorners() {
        if (this.leafAoFullCached) return;
        this.leafAoFullCached = true;
        int idx = this.leafAoCachedIdx;
        int x = idx & 31, z = (idx >> 5) & 31, y = idx >> 10;
        for (int dy = -1; dy <= 1; dy++)
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++) {
                    if ((dx & 1) + (dy & 1) + (dz & 1) < 2) continue;//centre and face neighbours are already cached
                    this.leafAoNeighbourhood[(dx + 1) + (dz + 1) * 3 + (dy + 1) * 9] = this.leafAoBrightness(x + dx, y + dy, z + dz);
                }
    }

    private float leafAoAt(int axis, int u, int v, int n) {
        //Plane axes match getQuadCornerPoint: Y card (u=x, v=z), Z card (u=x, v=y), X card (u=y, v=z)
        int dx, dy, dz;
        if (axis == 0) { dx = u; dz = v; dy = n; }
        else if (axis == 1) { dx = u; dy = v; dz = n; }
        else { dy = u; dz = v; dx = n; }
        return this.leafAoNeighbourhood[(dx + 1) + (dz + 1) * 3 + (dy + 1) * 9];
    }

    /** 8 bits of corner AO (2 per corner, corner = a*2+b) for one leaf card, or -1 if the voxel is buried. */
    private int leafCardAo(int idx, int axis) {
        this.cacheLeafAoNeighbourhood(idx);
        if (this.leafAoCachedBuried) return -1;
        if (!this.leafAoEnabled) return 0xFF;
        this.cacheLeafAoCorners();
        int bits = 0;
        for (int corner = 0; corner < 4; corner++) {
            int su = (corner & 2) != 0 ? 1 : -1, sv = (corner & 1) != 0 ? 1 : -1;
            float sum = 0;
            for (int layer = -1; layer <= 1; layer++) {
                //Vanilla corner AO is (side1 + side2 + corner + centre) / 4; the card's own layer uses
                // the voxels across the card as its centre since the voxel itself is the leaf
                float centre = layer == 0 ? 0.5f * (this.leafAoAt(axis, 0, 0, -1) + this.leafAoAt(axis, 0, 0, 1)) : this.leafAoAt(axis, 0, 0, layer);
                sum += (this.leafAoAt(axis, su, 0, layer) + this.leafAoAt(axis, 0, sv, layer) + this.leafAoAt(axis, su, sv, layer) + centre) * 0.25f;
            }
            float ao = sum / 3.0f;
            int q = Math.max(0, Math.min(3, Math.round((ao - AO_OCCLUDER) / (AO_OPEN - AO_OCCLUDER) * 3.0f)));
            bits |= q << (corner * 2);
        }
        return bits;
    }

    private void meshNonOpaqueFace(int face, long quad, long meta, long neighborQuad, long neighborMeta, Mesher mesher, int voxelIdx) {
        if (shouldMeshNonOpaqueBlockFace(face, quad, meta, neighborQuad, neighborMeta)) {
            putNonOpaqueQuad(mesher, applyQuadLight(
                    (long) (face&1) |
                    (quad&~LM) |
                    ((ModelQueries.faceUsesSelfLighting(meta, face)?quad:neighborQuad) & LM),
                    meta), meta, voxelIdx);
        } else {
            mesher.skip(1);
        }
    }

    private static long applyQuadLight(long quad, long selfmeta) {
        final long BLMSK = 0xFL<<(55+4);//block light mask
        long bl = quad&BLMSK;
        bl = Math.max(bl, ModelQueries.lightEmission(selfmeta)<<(55+4));
        quad &= ~(BLMSK);
        quad |= bl;
        return quad;
    }

    // ---- Y/Z 方向几何 --------------------------------------------------
    private void generateYZOpaqueInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                int current = this.opaqueMasks[pidx];
                int next = this.opaqueMasks[pidx + skipAmount];

                int msk = current ^ next;
                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int faceForwardMsk = msk & current;
                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);
                        int shift = skipAmount * 32 * 2;

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : shift);
                        int iB = idx * 2 + (facingForward == 1 ? shift : 0);

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            long neighbor = this.sectionData[iB + 1];
                            boolean culls = false;
                            culls |= ((selfModel^nextModel)&(0xFFFFL<<26))==0&&ModelQueries.cullsSame(neighbor);
                            culls |= ModelQueries.faceOccludes(neighbor, (axis << 1) | (1 - facingForward));
                            if (culls) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        this.blockMesher.putNext(
                            applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//Apply lighting
                                selfMeta
                            ));
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZOpaqueOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.opaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];
                        long A = this.sectionData[idx * 2];
                        long selfMeta = this.sectionData[idx * 2 +1];

                        int nib = Mapper.getBlockId(neighborId);
                        if (nib != 0) {//Not air
                            //FIXME need to use selfMeta to check for if it can be culled against this block

                            int cid = this.modelMan.getModelId(nib);
                            long meta = this.modelMan.getModelMetadataFromClientId(cid);
                            if (ModelQueries.isFullyOpaque(meta)) {//Dont mesh this face
                                this.blockMesher.skip(1);
                                continue;
                            }

                            //This very funnily causes issues when not combined with meshing non full opaque geometry
                            //TODO:FIXME, when non opaque geometry is added
                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                boolean culls = false;
                                culls |= cid==((A>>26)&0xFFFF)&&ModelQueries.cullsSame(meta);
                                culls |= ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side));
                                if (culls) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }



                        this.blockMesher.putNext(applyQuadLight(
                                ((side == 0) ? 0L : 1L) |
                                (A&~LM) |
                                ((neighborId & (0xFFL << 56)) >>> 1),
                                selfMeta
                                )
                        );
                    }
                }
                this.blockMesher.endRow();
            }

            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private void generateYZFluidInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                //TODO: this needs to take into account opaqueMasks to not mesh any faces with it set
                int current = this.fluidMasks[pidx];
                int next = this.fluidMasks[pidx + skipAmount];

                int msk = (current | this.opaqueMasks[pidx]) ^ (next | this.opaqueMasks[pidx + skipAmount]);
                msk &= current|next;
                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int faceForwardMsk = msk & current;
                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);

                        int a = idx*2;
                        int b = (idx + skipAmount * 32) * 2;

                        //Flip data with respect to facing direction
                        int ai = facingForward == 1 ? a : b;
                        int bi = facingForward == 1 ? b : a;

                        //TODO: check if must cull against next entries face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {//TODO:SELF OCCLUSION
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (axis << 1) | (1 - facingForward))) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];
                        //If it isnt a fluid but contains one,
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        if (axis == 0 && facingForward == 1 && this.modelMan.getVanillaFluidKind(
                                (int) ((A >>> 26) & 0xFFFF)) != 0) {
                            this.blockMesher.skip(1);
                            continue;
                        }

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        this.blockMesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM),//Apply lighting
                                Am)
                        );
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZFluidOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.fluidMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //We need to update the typing info for A
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        if (((axis == 0 && side == 1) || axis == 1)
                                && this.modelMan.getVanillaFluidKind((int) ((A >>> 26) & 0xFFFF)) != 0) {
                            this.blockMesher.skip(1);
                            continue;
                        }

                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                            long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                            if (ModelQueries.containsFluid(meta)) {
                                modelId = this.modelMan.getFluidClientStateId(modelId);
                            }
                            if (ModelQueries.cullsSame(Am)) {
                                if (modelId == ((A>>26)&0xFFFF)) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }

                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                if (ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }

                        this.blockMesher.putNext(applyQuadLight(
                                (side == 0 ? 0L : 1L) |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am)
                        );
                    }
                }
                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private void generateYZNonOpaqueInnerGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.secondaryBlockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.secondaryBlockMesher.axis = axis;
        for (int layer = 1; layer < 31; layer++) {//(should be 1->31, then have outer face mesher)
            this.blockMesher.auxiliaryPosition = layer;
            this.secondaryBlockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {//TODO: need to do the faces that border sections
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int skipAmount = axis==0?32*32:32;

                int msk = this.nonOpaqueMasks[pidx];

                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                this.secondaryBlockMesher.skip(cSkip);
                cSkip = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.secondaryBlockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);

                        long A = this.sectionData[idx * 2];
                        long B = this.sectionData[idx * 2+1];

                        meshNonOpaqueFace((axis<<1)|0, A, B, this.sectionData[(idx-skipAmount)*2], this.sectionData[(idx-skipAmount)*2+1], this.secondaryBlockMesher, idx);//-
                        meshNonOpaqueFace((axis<<1)|1, A, B, this.sectionData[(idx+skipAmount)*2], this.sectionData[(idx+skipAmount)*2+1], this.blockMesher, idx);//+
                    }
                }
                this.blockMesher.endRow();
                this.secondaryBlockMesher.endRow();
            }
            this.blockMesher.finish();
            this.secondaryBlockMesher.finish();
        }
    }

    private void generateYZNonOpaqueOuterGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.secondaryBlockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.secondaryBlockMesher.axis = axis;
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            int skipAmount = (axis==0?32*32:32) * (1-(side*2));
            this.blockMesher.auxiliaryPosition = layer;
            this.secondaryBlockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.nonOpaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                this.secondaryBlockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.secondaryBlockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        boolean fail = false;
                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));


                            if (ModelQueries.cullsSame(Am) && modelId == ((A>>26)&0xFFFF)) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                                //TODO: check self occlsuion in the if statment
                                fail = true;
                            } else {
                                long meta = this.modelMan.getModelMetadataFromClientId(modelId);

                                if (ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    fail = true;
                                }
                            }
                        }

                        long nA = this.sectionData[(idx+skipAmount) * 2];
                        long nB = this.sectionData[(idx+skipAmount) * 2 + 1];
                        boolean failB = false;
                        //TODO: check self occlusion

                        if (ModelQueries.cullsSame(nB) && (nA&(0xFFFFL<<26)) == (A&(0xFFFFL<<26))) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                            //TODO: check self occlsuion in the if statment
                            failB = true;
                        } else {
                            if (ModelQueries.faceOccludes(nB, (axis << 1) | (side))) {
                                failB = true;
                            }
                        }


                        //TODO: LIGHTING
                        if (ModelQueries.faceExists(Am, (axis<<1)|1) && ((side==1&&!fail) || (side==0&&!failB))) {
                            putNonOpaqueQuad(this.blockMesher, applyQuadLight(
                                    (long) (false ? 0L : 1L) |
                                    A |
                                    0,//((ModelQueries.faceUsesSelfLighting(B, (axis<<1)|1)?A:) & (0xFFL << 55))//TODO:THIS
                                    Am), Am, idx);
                        } else {
                            this.blockMesher.skip(1);
                        }

                        if (ModelQueries.faceExists(Am, (axis<<1)|0) && ((side==0&&!fail) || (side==1&&!failB))) {
                            putNonOpaqueQuad(this.secondaryBlockMesher, applyQuadLight(
                                    (long) (true ? 0L : 1L) |
                                    A |
                                    0,//(((0xFFL) & 0xFF) << 55)//TODO:THIS
                                    Am), Am, idx);
                        } else {
                            this.secondaryBlockMesher.skip(1);
                        }
                    }
                }
                this.blockMesher.endRow();
                this.secondaryBlockMesher.endRow();
            }
            this.blockMesher.finish();
            this.secondaryBlockMesher.finish();
        }
    }

    private void generateYZFaces() {
        for (int axis = 0; axis < 2; axis++) {//Y then Z
            this.blockMesher.axis = axis;

            this.generateYZOpaqueInnerGeometry(axis);
            this.generateYZOpaqueOuterGeometry(axis);

            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                this.generateYZNonOpaqueInnerGeometry(axis);
                this.generateYZNonOpaqueOuterGeometry(axis);
            }
        }
    }


    private final Mesher[] xAxisMeshers = new Mesher[32];
    private final Mesher[] secondaryXAxisMeshers = new Mesher[32];
    {
        for (int i = 0; i < 32; i++) {
            var mesher = new Mesher();
            mesher.auxiliaryPosition = i;
            mesher.axis = 2;//X axis
            this.xAxisMeshers[i] = mesher;
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            for (int i = 0; i < 32; i++) {
                var mesher = new Mesher();
                mesher.auxiliaryPosition = i;
                mesher.axis = 2;//X axis
                mesher.doAuxiliaryFaceOffset = false;
                this.secondaryXAxisMeshers[i] = mesher;
            }
        }
    }

    // ---- X 方向几何 ----------------------------------------------------
    private static final long X_I_MSK = 0x4210842108421L;

    private void generateXOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int lMsk = this.opaqueMasks[y*32+z];
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                /*
                {//Dont need this as can just increment everything then -1 in mask
                    //Compute and increment skips for indexes
                    long imsk = Integer.toUnsignedLong(~msk);// we only want to increment where there isnt a face
                    sumA += me.cortex.voxy.common.util.BitMath.expand(imsk, X_I_MSK);
                    sumB += me.cortex.voxy.common.util.BitMath.expand(imsk>>11, X_I_MSK);
                    sumC += me.cortex.voxy.common.util.BitMath.expand(imsk>>22, X_I_MSK);
                }*/

                int faceForwardMsk = msk&lMsk;
                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);
                        //TODO: swap this out for something not getting the next entry

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : 2);
                        int iB = idx * 2 + (facingForward == 1 ? 2 : 0);

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            //TODO: check self occlsuion
                            if (ModelQueries.faceOccludes(this.sectionData[iB + 1], (2 << 1) | (1 - facingForward))) {
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//TODO FIX THIS (self lighting)
                                selfMeta
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterOpaqueGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.opaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 0))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        ma.skip(skipA); skipA = 0;
                        long A = this.sectionData[(i<<5) * 2];
                        long Am = this.sectionData[(i<<5) * 2+1];
                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 1))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        mb.skip(skipB); skipB = 0;
                        long A = this.sectionData[(i*32+31) * 2];
                        long Am = this.sectionData[(i*32+31) * 2+1];
                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private void generateXInnerFluidGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int oMsk = this.opaqueMasks[y*32+z];
                int fMsk = this.fluidMasks[y*32+z];
                int lMsk = oMsk|fMsk;
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Dont generate geometry for opaque faces
                msk &= fMsk|(fMsk>>1);

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int faceForwardMsk = msk&lMsk;
                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        //The facingForward thing is to get next entry automajicly
                        int ai = (idx+(1-facingForward))*2;
                        int bi = (idx+facingForward)*2;

                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (2 << 1) | (1 - facingForward))) {
                                //TODO check self occlsion
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];

                        //TODO: check if must cull against next entries face
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info to be the fluid type
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM),//Lighting
                                Am
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterFluidGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.fluidMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                        //Update quad typing info to be the fluid type
                        A &= ~0b110L; A |= getQuadTyping(Am);
                    }
                    if (this.modelMan.getVanillaFluidKind((int) ((A >>> 26) & 0xFFFF)) != 0) {
                        oki = false;
                    }


                    if (Mapper.getBlockId(neighborId) != 0) {//Not air

                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-0))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (ModelQueries.cullsSame(Am)) {
                            if (modelId == ((A>>26)&0xFFFF)) {
                                oki = false;
                            }
                        }
                    }

                    if (oki) {
                        ma.skip(skipA); skipA = 0;

                        //TODO: LIGHTING
                        long lightData = ((neighborId&(0xFFL<<56))>>>1);//A;
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                lightData,
                                Am
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    //TODO: check if must cull against next entries face
                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                        //Update quad typing info to be the fluid type
                        A &= ~0b110L; A |= getQuadTyping(Am);
                    }
                    if (this.modelMan.getVanillaFluidKind((int) ((A >>> 26) & 0xFFFF)) != 0) {
                        oki = false;
                    }



                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-1))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (ModelQueries.cullsSame(Am)) {
                            if (modelId == ((A>>26)&0xFFFF)) {
                                oki = false;
                            }
                        }
                    }

                    if (oki) {
                        mb.skip(skipB); skipB = 0;

                        //TODO: LIGHTING
                        long lightData = ((neighborId&(0xFFL<<56))>>>1);//A;
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                lightData,
                                Am
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private boolean hasFluid(int voxelIndex) {
        long metadata = this.sectionData[voxelIndex * 2 + 1];
        return ModelQueries.isFluid(metadata) || ModelQueries.containsFluid(metadata);
    }

    private long makeDirectFluidFace(int fluidIndex, int neighborIndex, int facingForward, int lowerHeight, int shapePayload) {
        long quad = this.sectionData[fluidIndex * 2];
        long metadata = this.sectionData[fluidIndex * 2 + 1];
        if (ModelQueries.containsFluid(metadata)) {
            int modelId = (int) ((quad >>> 26) & 0xFFFF);
            int fluidId = this.modelMan.getFluidClientStateId(modelId);
            quad = (quad & ~(0xFFFFL << 26)) | (Integer.toUnsignedLong(fluidId) << 26);
            metadata = this.modelMan.getModelMetadataFromClientId(fluidId);
            quad = (quad & ~0b110L) | getQuadTyping(metadata);
        }

        long neighborQuad = this.sectionData[neighborIndex * 2];
        quad = shapePayload >= 0
                ? encodeFluidShape(quad, shapePayload, fluidIndex)
                : encodeFluidStep(quad, lowerHeight, fluidIndex);
        return applyQuadLight(
                facingForward | (quad & ~LM) | maxQuadLight(quad, neighborQuad),
                metadata);
    }

    private long makeDirectFluidTop(int fluidIndex, long neighborRaw, int shapePayload) {
        long quad = this.sectionData[fluidIndex * 2];
        long metadata = this.sectionData[fluidIndex * 2 + 1];
        if (ModelQueries.containsFluid(metadata)) {
            int fluidId = this.modelMan.getFluidClientStateId((int) ((quad >>> 26) & 0xFFFF));
            quad = (quad & ~(0xFFFFL << 26)) | (Integer.toUnsignedLong(fluidId) << 26);
            metadata = this.modelMan.getModelMetadataFromClientId(fluidId);
            quad = (quad & ~0b110L) | getQuadTyping(metadata);
        }
        quad = encodeFluidShape(quad, shapePayload, fluidIndex);
        long neighborLight = (neighborRaw & (0xFFL << 56)) >>> 1;
        return applyQuadLight(1L | (quad & ~LM) | maxQuadLight(quad, neighborLight), metadata);
    }

    private long makeDirectOuterFluidFace(int fluidIndex, long neighborRaw, int facingForward, int shapePayload) {
        long quad = this.sectionData[fluidIndex * 2];
        long metadata = this.sectionData[fluidIndex * 2 + 1];
        if (ModelQueries.containsFluid(metadata)) {
            int fluidId = this.modelMan.getFluidClientStateId((int) ((quad >>> 26) & 0xFFFF));
            quad = (quad & ~(0xFFFFL << 26)) | (Integer.toUnsignedLong(fluidId) << 26);
            metadata = this.modelMan.getModelMetadataFromClientId(fluidId);
            quad = (quad & ~0b110L) | getQuadTyping(metadata);
        }
        quad = encodeFluidShape(quad, shapePayload, fluidIndex);
        long neighborLight = (neighborRaw & (0xFFL << 56)) >>> 1;
        return applyQuadLight(facingForward | (quad & ~LM) | maxQuadLight(quad, neighborLight), metadata);
    }

    private int fluidSidePayload(int fluidIndex, int neighborIndex, int axis, int facingForward) {
        int kind = fluidKind(fluidIndex);
        if (kind == 0) return -1;

        float top0;
        float top1;
        float bottom0 = 0.0f;
        float bottom1 = 0.0f;
        if (axis == 2) {
            int edge = facingForward == 1 ? 1 : 0;
            top0 = fluidCornerHeight(fluidIndex, edge, 0);
            top1 = fluidCornerHeight(fluidIndex, edge, 1);
            if (fluidKind(neighborIndex) == kind) {
                int neighborEdge = 1 - edge;
                bottom0 = fluidCornerHeight(neighborIndex, neighborEdge, 0);
                bottom1 = fluidCornerHeight(neighborIndex, neighborEdge, 1);
            }
            return packFluidCorners(bottom0, bottom1, top0, top1);
        }

        int edge = facingForward == 1 ? 1 : 0;
        top0 = fluidCornerHeight(fluidIndex, 0, edge);
        top1 = fluidCornerHeight(fluidIndex, 1, edge);
        if (fluidKind(neighborIndex) == kind) {
            int neighborEdge = 1 - edge;
            bottom0 = fluidCornerHeight(neighborIndex, 0, neighborEdge);
            bottom1 = fluidCornerHeight(neighborIndex, 1, neighborEdge);
        }
        return packFluidCorners(bottom0, top0, bottom1, top1);
    }

    private int outerFluidSidePayload(int fluidIndex, int axis, int facingForward) {
        if (axis == 2) {
            int edge = facingForward == 1 ? 1 : 0;
            return packFluidCorners(0.0f, 0.0f,
                    fluidCornerHeight(fluidIndex, edge, 0),
                    fluidCornerHeight(fluidIndex, edge, 1));
        }
        int edge = facingForward == 1 ? 1 : 0;
        return packFluidCorners(0.0f,
                fluidCornerHeight(fluidIndex, 0, edge),
                0.0f,
                fluidCornerHeight(fluidIndex, 1, edge));
    }

    private void emitDirectOuterFluidBoundary(int fluidIndex, long neighborRaw, int axis,
                                               int plane, int firstCoord, int secondCoord,
                                               int facingForward) {
        int kind = fluidKind(fluidIndex);
        if (kind == 0 || rawFluidKind(neighborRaw) == kind) return;
        if (CHECK_NEIGHBOR_FACE_OCCLUSION
                && ModelQueries.faceOccludes(rawModelMetadata(neighborRaw),
                (axis << 1) | (1 - facingForward))) {
            return;
        }

        int payload = outerFluidSidePayload(fluidIndex, axis, facingForward);
        long quad = makeDirectOuterFluidFace(fluidIndex, neighborRaw, facingForward, payload);
        this.blockMesher.axis = axis;
        this.blockMesher.auxiliaryPosition = plane;
        this.blockMesher.doAuxiliaryFaceOffset = true;
        this.blockMesher.emitShapedFluidQuad(firstCoord, secondCoord, payload, quad);
    }

    private void emitDirectFluidBoundary(int firstIndex, int secondIndex, int axis, int plane, int firstCoord, int secondCoord) {
        boolean firstFluid = hasFluid(firstIndex);
        boolean secondFluid = hasFluid(secondIndex);
        if (!firstFluid && !secondFluid) return;

        int fluidIndex;
        int neighborIndex;
        int facingForward;
        int lowerHeight = 0;
        int shapePayload;

        if (firstFluid && secondFluid) {
            //Same vanilla fluid on both sides (the common case inside water bodies): no face, so bail out
            // before the descriptor/height lookups
            int firstKind = fluidKind(firstIndex);
            int secondKind = fluidKind(secondIndex);
            if (firstKind != 0 && firstKind == secondKind) return;
            int firstDescriptor = fluidDescriptor(firstIndex);
            int secondDescriptor = fluidDescriptor(secondIndex);
            if (firstKind == 0 && firstDescriptor == secondDescriptor) return;

            if (firstKind == 0 && secondKind == 0
                    && (firstDescriptor & (1 << 5)) == (secondDescriptor & (1 << 5))) {
                //Both are non-vanilla fluids here, so their heights are the descriptor heights
                int firstHeight = firstDescriptor & 31;
                int secondHeight = secondDescriptor & 31;
                if (firstHeight == secondHeight) return;
                boolean firstHigher = firstHeight > secondHeight;
                fluidIndex = firstHigher ? firstIndex : secondIndex;
                neighborIndex = firstHigher ? secondIndex : firstIndex;
                facingForward = firstHigher ? 1 : 0;
                lowerHeight = Math.min(firstHeight, secondHeight);
            } else {
                fluidIndex = firstIndex;
                neighborIndex = secondIndex;
                facingForward = 1;
            }
        } else {
            boolean firstIsFluid = firstFluid;
            fluidIndex = firstIsFluid ? firstIndex : secondIndex;
            neighborIndex = firstIsFluid ? secondIndex : firstIndex;
            facingForward = firstIsFluid ? 1 : 0;

            long neighborMetadata = this.sectionData[neighborIndex * 2 + 1];
            if (CHECK_NEIGHBOR_FACE_OCCLUSION
                    && ModelQueries.faceOccludes(neighborMetadata, (axis << 1) | (1 - facingForward))) {
                return;
            }
        }

        this.blockMesher.axis = axis;
        this.blockMesher.auxiliaryPosition = plane;
        this.blockMesher.doAuxiliaryFaceOffset = true;
        shapePayload = fluidSidePayload(fluidIndex, neighborIndex, axis, facingForward);
        long quad = makeDirectFluidFace(fluidIndex, neighborIndex, facingForward, lowerHeight, shapePayload);
        if (shapePayload >= 0) {
            this.blockMesher.emitShapedFluidQuad(firstCoord, secondCoord, shapePayload, quad);
        } else {
            this.blockMesher.emitQuad(firstCoord, secondCoord, 1, 1, quad);
        }
    }

    private void generateDirectHorizontalFluidGeometry() {
        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 32; z++) {
                int row = this.fluidMasks[y * 32 + z];
                //Only x positions where this voxel or its +x/+z neighbour holds fluid can emit a boundary
                // (same ascending x order as a full scan, so the emitted quad order is unchanged)
                int candidates = (row | (row >>> 1)) & 0x7FFFFFFF;
                if (z < 31) {
                    candidates |= row | this.fluidMasks[y * 32 + z + 1];
                }
                while (candidates != 0) {
                    int x = Integer.numberOfTrailingZeros(candidates);
                    candidates &= candidates - 1;
                    int index = x | (z << 5) | (y << 10);
                    if (x < 31) {
                        emitDirectFluidBoundary(index, index + 1, 2, x, z, y);
                    }
                    if (z < 31) {
                        emitDirectFluidBoundary(index, index + 32, 1, z, x, y);
                    }
                }
            }
        }
    }

    private void generateDirectOuterHorizontalFluidGeometry(int unavailableNeighborMsk) {
        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 32; z++) {
                int sliceIndex = z + y * 32;
                if ((unavailableNeighborMsk & 1) == 0) {
                    int index = (z << 5) | (y << 10);
                    if (fluidKind(index) != 0) {
                        emitDirectOuterFluidBoundary(index, this.neighboringFaces[sliceIndex],
                                2, -1, z, y, 0);
                    }
                }
                if ((unavailableNeighborMsk & 2) == 0) {
                    int index = 31 | (z << 5) | (y << 10);
                    if (fluidKind(index) != 0) {
                        emitDirectOuterFluidBoundary(index, this.neighboringFaces[32 * 32 + sliceIndex],
                                2, 31, z, y, 1);
                    }
                }
            }
            for (int x = 0; x < 32; x++) {
                int sliceIndex = x + y * 32;
                if ((unavailableNeighborMsk & 16) == 0) {
                    int index = x | (y << 10);
                    if (fluidKind(index) != 0) {
                        emitDirectOuterFluidBoundary(index, this.neighboringFaces[4 * 32 * 32 + sliceIndex],
                                1, -1, x, y, 0);
                    }
                }
                if ((unavailableNeighborMsk & 32) == 0) {
                    int index = x | (31 << 5) | (y << 10);
                    if (fluidKind(index) != 0) {
                        emitDirectOuterFluidBoundary(index, this.neighboringFaces[5 * 32 * 32 + sliceIndex],
                                1, 31, x, y, 1);
                    }
                }
            }
        }
    }

    //Payload of a top whose four corners sit at a full source's surface height (8/9, code 6)
    private static final int FLAT_SOURCE_TOP = 6 | (6 << 3) | (6 << 6) | (6 << 9);
    //An extension that shades water moves the 1x1 shaped tops near the hand-over (Torrente's LOD waves), which only
    // reaches the levels drawn there
    private static final int FIRST_LEVEL_WITHOUT_WATER_WAVES = 3;

    private boolean mergeFluidTops;
    private boolean mergeNearFluidTops;
    private final long[] fluidTopRow = new long[32];

    /**
     * 1.47.0: greedy-merge flat fluid surfaces (an ocean section drew 1024 quads, merged it is 4).
     * {@code nearToo} false keeps the levels near the hand-over one quad per voxel.
     */
    public void setFluidTopMerging(boolean enabled, boolean nearToo) {
        this.mergeFluidTops = enabled;
        this.mergeNearFluidTops = nearToo;
    }

    /**
     * True when the shader draws this top at the same height without its corner heights (a merged quad cannot carry them):
     * coarse water always (quad_util puts all four corners on the fluid datum or the model's height), anything else
     * only when every corner is at the model's own height.
     */
    private boolean isMergeableFluidTop(int kind, int payload, long quad) {
        int modelId = (int) ((quad >>> 26) & 0xFFFF);
        if (this.sectionLvl == 0 && (this.modelMan.getExtMaterial(modelId) & LodShaderExtensions.MATERIAL_UNMERGED) != 0) {
            return false;
        }
        if (kind == 1 && this.sectionLvl > 0) return true;
        return payload == FLAT_SOURCE_TOP
                && ModelQueries.fluidHeight(this.modelMan.getModelMetadataFromClientId(modelId)) == 8;
    }

    private void generateDirectFluidTops() {
        this.blockMesher.axis = 0;
        this.blockMesher.doAuxiliaryFaceOffset = true;
        final boolean merge = this.mergeFluidTops
                && (this.mergeNearFluidTops || this.sectionLvl >= FIRST_LEVEL_WITHOUT_WATER_WAVES);
        for (int y = 0; y < 32; y++) {
            this.blockMesher.auxiliaryPosition = y;
            for (int z = 0; z < 32; z++) {
                int mergeable = 0;//Cells of this row for the merging mesher, their quads in fluidTopRow
                //Only voxels holding fluid can have a fluid top
                int row = this.fluidMasks[y * 32 + z];
                while (row != 0) {
                    int x = Integer.numberOfTrailingZeros(row);
                    row &= row - 1;
                    int index = x | (z << 5) | (y << 10);
                    int kind = fluidKind(index);
                    if (kind == 0) continue;

                    int above = y < 31 ? index + 1024 : -1;
                    long aboveRaw = y == 31
                            ? this.neighboringFaces[3 * 32 * 32 + x + z * 32]
                            : 0;
                    int aboveKind = above >= 0 ? fluidKind(above) : rawFluidKind(aboveRaw);
                    if (aboveKind == kind) continue;

                    long aboveMetadata = above >= 0
                            ? this.sectionData[above * 2 + 1]
                            : rawModelMetadata(aboveRaw);
                    if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(aboveMetadata, 0)) continue;

                    int payload = packFluidCorners(
                            fluidCornerHeight(index, 0, 0),
                            fluidCornerHeight(index, 0, 1),
                            fluidCornerHeight(index, 1, 0),
                            fluidCornerHeight(index, 1, 1));
                    long quad = above >= 0
                            ? makeDirectFluidFace(index, above, 1, 0, payload)
                            : makeDirectFluidTop(index, aboveRaw, payload);
                    if (merge && this.isMergeableFluidTop(kind, payload, quad)) {
                        //Bits 42..45 are the shape flag; without them the size bits are a size again. What is left (model,
                        // light, biome or water palette index) must be equal for two cells to merge
                        mergeable |= 1 << x;
                        this.fluidTopRow[x] = quad & ~(0xFL << 42);
                    } else {
                        this.blockMesher.emitShapedFluidQuad(x, z, payload, quad);
                    }
                }
                if (merge) this.blockMesher.putRow(mergeable, this.fluidTopRow);
            }
            if (merge) this.blockMesher.finish();
        }
    }

    private void generateXNonOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                msk = this.nonOpaqueMasks[y*32+z]&(~0x80000001);//Dont mesh the outer layer

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);

                        this.xAxisMeshers[index].skip(31);
                        this.secondaryXAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(me.cortex.voxy.common.util.BitMath.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);


                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    var mesherA = this.xAxisMeshers[index];
                    var mesherB = this.secondaryXAxisMeshers[index];
                    if (skipCount != 0) {
                        mesherA.skip(skipCount);
                        mesherB.skip(skipCount);
                    }

                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        long A = this.sectionData[idx*2];
                        long Am = this.sectionData[idx*2+1];

                        //Check and generate the mesh for both + and - faces
                        meshNonOpaqueFace(2<<1, A, Am, this.sectionData[(idx-1)*2], this.sectionData[(idx-1)*2+1], mesherB, idx);//-
                        meshNonOpaqueFace((2<<1)|1, A, Am, this.sectionData[(idx+1)*2], this.sectionData[(idx+1)*2+1], mesherA, idx);//+
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                        this.secondaryXAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }



    private void dualMeshNonOpaqueOuterX(int side, long quad, long meta, int neighborAId, int neighborLight, long neighborAMeta, long neighborBQuad, long neighborBMeta, Mesher ma, Mesher mb, int voxelIdx) {
        //side == 0 if is on 0 side and 1 if on 31 side

        //TODO: Check (neighborAId!=0) && works oki
        if ((neighborAId==0 && ModelQueries.faceExists(meta, ((2<<1)|0)^side))||(neighborAId!=0&&shouldMeshNonOpaqueBlockFace(((2<<1)|0)^side, quad, meta, ((long)neighborAId)<<26, neighborAMeta))) {
            putNonOpaqueQuad(ma, applyQuadLight(
                    ((long)side)|
                    (quad&~LM) |
                    (ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|0)^side)?quad:(((long)neighborLight)<<55)),
                    meta
                    ), meta, voxelIdx);
        } else {
            ma.skip(1);
        }

        if (shouldMeshNonOpaqueBlockFace(((2<<1)|1)^side, quad, meta, neighborBQuad, neighborBMeta)) {
            putNonOpaqueQuad(mb, applyQuadLight(
                    ((long)(side^1))|
                    (quad&~LM) |
                    ((ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|1)^side)?quad:neighborBQuad)&(0xFFL<<55)),
                    meta
                    ), meta, voxelIdx);
        } else {
            mb.skip(1);
        }
    }

    private void generateXNonOpaqueOuterGeometry() {
        var npx = this.xAxisMeshers[0]; npx.finish();
        var nnx = this.secondaryXAxisMeshers[0]; nnx.finish();
        var ppx = this.xAxisMeshers[31]; ppx.finish();
        var pnx = this.secondaryXAxisMeshers[31]; pnx.finish();

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.nonOpaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    //TODO also check self occlusion

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    nnx.skip(skipA);
                    npx.skip(skipA); skipA = 0;

                    dualMeshNonOpaqueOuterX(0, A, Am, modelId, Mapper.getLightId(neighborId), nM, this.sectionData[sidx+2], this.sectionData[sidx+3], nnx, npx, sidx / 2);
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    //TODO also check self occlusion


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    pnx.skip(skipB);
                    ppx.skip(skipB); skipB = 0;

                    dualMeshNonOpaqueOuterX(1, A, Am, modelId, Mapper.getLightId(neighborId), nM, this.sectionData[sidx-2], this.sectionData[sidx-1], ppx, pnx, sidx / 2);
                } else {skipB++;}
            }
            nnx.skip(skipA);
            npx.skip(skipA);
            pnx.skip(skipB);
            ppx.skip(skipB);
        }
    }

    private void generateXFaces() {
        this.generateXOpaqueInnerGeometry();
        this.generateXOuterOpaqueGeometry();

        for (var mesher : this.xAxisMeshers) {
            mesher.finish();
        }

        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            this.generateXNonOpaqueInnerGeometry();
            this.generateXNonOpaqueOuterGeometry();

            for (var mesher : this.xAxisMeshers) {
                mesher.finish();
            }
            for (var mesher : this.secondaryXAxisMeshers) {
                mesher.finish();
            }
        }
    }

    /** True if any voxel of the section holds a fluid (every fluid face is emitted by a voxel of this section). */
    private boolean hasAnyFluid() {
        int any = 0;
        for (int row : this.fluidMasks) {
            any |= row;
        }
        return any != 0;
    }

    private void generateFluidFaces() {
        if (!this.hasAnyFluid()) {
            return;
        }
        this.generateDirectHorizontalFluidGeometry();

        this.blockMesher.axis = 1;
        this.generateYZFluidOuterGeometry(1);

        for (var mesher : this.xAxisMeshers) mesher.finish();
        this.generateXOuterFluidGeometry();
        for (var mesher : this.xAxisMeshers) mesher.finish();
        this.generateDirectOuterHorizontalFluidGeometry(0);

        this.blockMesher.axis = 0;
        this.generateYZFluidInnerGeometry(0);
        this.generateYZFluidOuterGeometry(0);
        this.generateDirectFluidTops();
    }

    // ---- 可选占用栅格与结果输出 ---------------------------------------
    private final int occupancyBarrier(int index) {
        int occ = 0;
        int msk = this.opaqueMasks[index];
        //x
        occ |= msk^(msk>>1);
        occ |= msk^(msk<<1);
        //y
        occ |= index<32*31?msk^this.opaqueMasks[index+32]:0;
        occ |= 31<index   ?msk^this.opaqueMasks[index-32]:0;
        //z
        occ |= (index&31)<31?msk^this.opaqueMasks[index+1]:0;
        occ |= 0< (index&31)?msk^this.opaqueMasks[index-1]:0;
        return occ;
    }

    //Build the occupancy set (used for AO) from the set of fully opaque blocks (atm, this can change in the future if needed to a special occupancy bitset)
    private final void buildOccupancy() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 32*32; i++) {
            int occ = this.occupancyBarrier(i);
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*32+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    private final void buildOccupancy16() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 16*16; i++) {
            int x = (i&15)*2;
            int y = (i>>4)*2;
            int A = this.occupancyBarrier(y*32+x); A = (A|(A>>16))&0xFFFF;
            int B = this.occupancyBarrier(y*32+x+1); B = (B|(B>>16))&0xFFFF;
            int C = this.occupancyBarrier((y+1)*32+x); C = (C|(C>>16))&0xFFFF;
            int D = this.occupancyBarrier((y+1)*32+x+1); D = (D|(D>>16))&0xFFFF;
            int occ = A|B|C|D;

            //Shink to 16 bit
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*16+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    //section is already acquired and gets released by the parent
    /** 将区段快照转换为固定顶点布局，供渲染线程上传。 */
    public BuiltSection generateMesh(WorldSection section) {
        //TODO: FIXME: because of the exceptions that are thrown when aquiring modelId
        // this can result in the state of all block meshes and well _everything_ from being incorrect
        //THE EXCEPTION THAT THIS THROWS CAUSES MAJOR ISSUES

        //Copy section data to end of array so that can mutate array while reading safely
        //section.copyDataTo(this.sectionData, 32*32*32);

        //We must reset _everything_ that could have changed as we dont exactly know the state due to how the model id exception
        // throwing system works
        this.quadCount = 0;
        this.emittedWater = false;
        java.util.Arrays.fill(this.fluidKindCache, (byte) 0);
        this.droppedQuads = 0;
        this.censusDark = 0;
        this.censusTranslucent = 0;
        this.censusDoubleSided = 0;

        {//Reset all the block meshes
            this.blockMesher.reset();
            this.blockMesher.doAuxiliaryFaceOffset = true;
            this.secondaryBlockMesher.reset();
            this.secondaryBlockMesher.doAuxiliaryFaceOffset = true;
            for (var mesher : this.xAxisMeshers) {
                mesher.reset();
                mesher.doAuxiliaryFaceOffset = true;
            }
            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                for (var mesher : this.secondaryXAxisMeshers) {
                    mesher.reset();
                    mesher.doAuxiliaryFaceOffset = false;
                }
            }
        }
        if (this.occupancy != null) {
            this.occupancy.reset();
        }

        this.minX = Integer.MAX_VALUE;
        this.minY = Integer.MAX_VALUE;
        this.minZ = Integer.MAX_VALUE;
        this.maxX = Integer.MIN_VALUE;
        this.maxY = Integer.MIN_VALUE;
        this.maxZ = Integer.MIN_VALUE;

        Arrays.fill(this.quadCounters,0);
        Arrays.fill(this.opaqueMasks, 0);
        Arrays.fill(this.nonOpaqueMasks, 0);
        Arrays.fill(this.fluidMasks, 0);

        //Prepare everything
        int neighborMskAndFlags = this.prepareSectionData(this.caveFilled(section._unsafeGetRawDataArray()));
        if ((neighborMskAndFlags&(1<<31))!=0) {//We failed to get everything so throw exception
            throw new IdNotYetComputedException(neighborMskAndFlags&((1<<20)-1), true);
        }
        int neighborMsk = neighborMskAndFlags&0b11_11_11;
        int flags = neighborMskAndFlags>>>6;
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            this.acquireNeighborData(section, neighborMsk);
        }
        this.leafAoNeighborMsk = CHECK_NEIGHBOR_FACE_OCCLUSION ? neighborMsk : 0;
        this.leafAoCachedIdx = -1;
        this.sectionX = section.x;
        this.sectionY = section.y;
        this.sectionZ = section.z;
        this.sectionLvl = section.lvl;
        //API 3: light-emitting voxels for extensions that colour distant light (AtmospheraLib / Lumis)
        if (me.cortex.voxy.client.api.ext.LodShaderExtensions.wantsSectionEmitters()) {
            me.cortex.voxy.client.api.ext.LodShaderExtensions.reportSectionEmitters(this.world.getMapper(),
                    section.lvl, section.x, section.y, section.z, section._unsafeGetRawDataArray());
        }
        //API 4: column tops for extensions that shade from distant terrain (LOD shadows, water depth)
        if (me.cortex.voxy.client.api.ext.LodShaderExtensions.wantsSectionColumns()) {
            me.cortex.voxy.client.api.ext.LodShaderExtensions.reportSectionColumns(this.world.getMapper(),
                    section.lvl, section.x, section.y, section.z, section._unsafeGetRawDataArray());
        }
        this.leafAoEnabled = net.minecraft.client.Minecraft.getInstance().options.ambientOcclusion().get();

        try {
            this.singleBiomeState = 0;
            this.applyBiomeBlend(section._unsafeGetRawDataArray(), neighborMsk, CHECK_NEIGHBOR_FACE_OCCLUSION, section.lvl);
            this.applyWaterBlend(section._unsafeGetRawDataArray(), neighborMsk, CHECK_NEIGHBOR_FACE_OCCLUSION, section.lvl);
            this.generateYZFaces();
            this.generateXFaces();
            this.generateFluidFaces();
        } catch (IdNotYetComputedException e) {
            e.auxBitMsk = neighborMsk;
            e.auxData = this.neighboringFaces;
            throw e;
        }
        me.cortex.voxy.client.diag.QuadCensus.add(section.lvl, this.quadCount, this.censusDark, this.censusTranslucent, this.censusDoubleSided);

        //We only care if we have quads
        if (this.occupancy != null && section.lvl == 0 /*only generate occupancy for lowest lod level*/ && this.quadCount != 0 && (flags&1) != 0) {
            this.buildOccupancy();
        }

        //TODO:NOTE! when doing face culling of translucent blocks,
        // if the connecting type of the translucent block is the same AND the face is full, discard it
        // this stops e.g. multiple layers of glass (and ocean) from having 3000 layers of quads etc
        if (this.quadCount == 0) {
            return BuiltSection.emptyWithChildren(section.key, section.getRenderChildMask());
        }

        if (this.quadCount >= 1<<16) {
            Logger.warn("Large quad count for section " + WorldEngine.pprintPos(section.key) + " is " + this.quadCount);
        }
        if (this.droppedQuads != 0 && OVERFLOW_LOGGED_SECTIONS.add(section.key)) {
            Logger.warn("Dropped " + this.droppedQuads + " quads for section " + WorldEngine.pprintPos(section.key) + ", a quad bucket exceeded " + MAX_QUADS_PER_BUCKET + " quads");
        }

        if (this.minX<0 || this.minY<0 || this.minZ<0 || 32<this.maxX || 32<this.maxY || 32<this.maxZ) {
            throw new IllegalStateException();
        }

        //Built before any native buffer is allocated so an exception here cannot leak them
        byte[] bathymetryThickness = null;
        if (this.emittedWater && BathymetryCompat.enabled()) {
            var snap = BathymetryConfigBridge.snapshot();
            if (snap.active()) {
                bathymetryThickness = new LodWaterColumnSampler(this.modelMan, this.world, section, snap).buildThicknessGrid();
            }
        }

        int[] offsets = new int[8];
        var buff = new MemoryBuffer(this.quadCount * 8L);
        long ptr = buff.address;
        int coff = 0;
        for (int buffer = 0; buffer < 8; buffer++) {// translucent, double sided quads, 6 faces
            offsets[buffer] = coff;
            int size = this.quadCounters[buffer];
            UnsafeUtil.memcpy(this.quadBufferPtr + (buffer*(8*(1<<16))), ptr + coff*8L, (size* 8L));
            coff += size;
        }



        int aabb = 0;
        aabb |= this.minX;
        aabb |= this.minY<<5;
        aabb |= this.minZ<<10;
        //Feel like a clown for missing the Math.max
        aabb |= Math.max(0,this.maxX-this.minX-1)<<15;
        aabb |= Math.max(0,this.maxY-this.minY-1)<<20;
        aabb |= Math.max(0,this.maxZ-this.minZ-1)<<25;

        //if (this.maxX<=this.minX||this.maxY<=this.minY||this.maxZ<=this.minZ) {
        //    throw new IllegalStateException("AABB bounds are not valid");
        //}

        MemoryBuffer occupancy = null;
        try {
            if (this.occupancy != null && !this.occupancy.isEmpty()) {
                occupancy = new MemoryBuffer(this.occupancy.writeSize());
                this.occupancy.write(occupancy.address, false);
            }

            return new BuiltSection(section.key, section.getRenderChildMask(), aabb, buff, offsets, occupancy, bathymetryThickness);
        } catch (Throwable t) {
            //Nothing owns the native buffers yet, free them before propagating
            if (occupancy != null) occupancy.free();
            buff.free();
            throw t;
        }
    }

    /** 释放四边形缓冲，实例生命周期结束时调用。 */
    public void free() {
        this.quadBuffer.free();
    }
}
