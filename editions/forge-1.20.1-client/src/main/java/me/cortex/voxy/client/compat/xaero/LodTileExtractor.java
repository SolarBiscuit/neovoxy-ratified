package me.cortex.voxy.client.compat.xaero;

import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.PitcherCropBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.TallFlowerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns one chunk of Voxy LOD 0 voxels into the per-pixel data Xaero's World Map writes for a chunk: top colour block,
 * its height, the top height, biome, block light, glow, and translucent overlay runs (water, glass, ice).
 * <p>
 * The pixel scan mirrors Xaero's own MapWriter and is adapted from Voxy Server Side's XaeroTileExtractor
 * (MIT License, Copyright (c) Xantha), reading Voxy's mapped voxels instead of vanilla chunk sections.
 */
final class LodTileExtractor {
    static final int MAX_OVERLAYS = 10;
    private static final int EXTEND_RUN_DEPTH = 5;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final Set<BlockState> BUGGED_STATES = ConcurrentHashMap.newKeySet();
    private static final int MAX_BUGGED_STATES = 256;

    private LodTileExtractor() {
    }

    record OverlayRun(BlockState state, byte light, boolean glowing, int opacity) {
    }

    /** {@code lodLevel} is the LOD level the pixels came from (0 = one voxel per block). */
    record PreparedTile(int chunkX, int chunkZ, int worldBottomY, BlockState[] floorState, short[] floorY, short[] topY,
                        ResourceKey<Biome>[] biome, byte[] light, boolean[] glowing, OverlayRun[][] overlays, int lodLevel) {
    }

    /**
     * One LOD column of section data at level {@code lvl} (32 voxels of 2^lvl blocks each way, so 2x2 chunks at LOD 0
     * and 32x32 chunks at LOD 4), indexed by LOD section Y. Missing sections are air. Coordinates are in blocks from
     * the column's corner: coarse voxels simply cover 2^lvl blocks in every direction.
     */
    static final class LodColumn {
        final long[][] byY;
        final int minLodY;
        final Mapper mapper;
        final ResourceKey<Biome>[] biomes;
        final int lvl;

        LodColumn(long[][] byY, int minLodY, Mapper mapper, ResourceKey<Biome>[] biomes, int lvl) {
            this.byY = byY;
            this.minLodY = minLodY;
            this.mapper = mapper;
            this.biomes = biomes;
            this.lvl = lvl;
        }

        /** Block Y just above the highest LOD section holding anything that is not air, or Integer.MIN_VALUE. */
        int topY() {
            for (int i = this.byY.length - 1; i >= 0; i--) {
                long[] data = this.byY[i];
                if (data == null) continue;
                for (long voxel : data) {
                    if (!Mapper.isAir(voxel)) {
                        return ((i + this.minLodY + 1) << (5 + this.lvl)) - 1;
                    }
                }
            }
            return Integer.MIN_VALUE;
        }

        long voxel(int x, int y, int z) {
            int lvl = this.lvl;
            int idx = (y >> (5 + lvl)) - this.minLodY;
            if (idx < 0 || idx >= this.byY.length || this.byY[idx] == null) return Mapper.airWithLight(15);
            long voxel = this.byY[idx][WorldSection.getIndex(x >> lvl, (y >> lvl) & 31, z >> lvl)];
            return Mapper.isSurfaceCarrier(voxel) ? Mapper.restoreSurfaceCarrier(voxel) : voxel;
        }
    }

    /** Builds Xaero biome keys for every biome id the mapper knows. */
    @SuppressWarnings("unchecked")
    static ResourceKey<Biome>[] biomeKeys(Mapper mapper) {
        var entries = mapper.getBiomeEntries();
        ResourceKey<Biome>[] keys = new ResourceKey[entries.length];
        for (var entry : entries) {
            var location = ResourceLocation.tryParse(entry.biome);
            if (location != null && entry.id >= 0 && entry.id < keys.length) {
                keys[entry.id] = ResourceKey.create(Registries.BIOME, location);
            }
        }
        return keys;
    }

    /**
     * Extracts the chunk at (chunkX, chunkZ), which must lie inside {@code column} ({@code offsetX/offsetZ} are the
     * chunk's block offset in the LOD column, multiples of 16). Returns null when the LOD has no blocks there.
     */
    @SuppressWarnings("unchecked")
    static PreparedTile extract(LodColumn column, int offsetX, int offsetZ, int chunkX, int chunkZ,
                                int worldBottomY, int worldTopY, int startTopY) {
        BlockState[] floorState = new BlockState[256];
        short[] floorY = new short[256];
        short[] topY = new short[256];
        ResourceKey<Biome>[] biome = new ResourceKey[256];
        byte[] light = new byte[256];
        boolean[] glowing = new boolean[256];
        OverlayRun[][] overlays = new OverlayRun[256][];
        int startY = Math.min(startTopY, worldTopY - 1);
        var access = new Access(column, offsetX, offsetZ);
        var scan = new PixelScan();
        boolean anyFloor = false;

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                scan.reset(worldBottomY);
                scanPixel(access, x, z, startY, scan);
                int i = x * 16 + z;
                BlockState finalState = scan.floorState == null ? AIR : scan.floorState;
                anyFloor |= scan.floorState != null;
                floorState[i] = finalState;
                floorY[i] = (short) (scan.floorState == null ? worldBottomY : scan.floorY);
                topY[i] = (short) scan.topH;
                biome[i] = access.biomeAt(x, scan.topH, z);
                light[i] = scan.floorState == null ? 0 : scan.floorLight;
                glowing[i] = isGlowing(finalState);
                overlays[i] = scan.finishedRuns();
            }
        }
        if (!anyFloor) return null;
        return new PreparedTile(chunkX, chunkZ, worldBottomY, floorState, floorY, topY, biome, light, glowing, overlays, column.lvl);
    }

    private static final class Access {
        final LodColumn column;
        final int offsetX;
        final int offsetZ;

        Access(LodColumn column, int offsetX, int offsetZ) {
            this.column = column;
            this.offsetX = offsetX;
            this.offsetZ = offsetZ;
        }

        BlockState blockAt(int x, int y, int z) {
            long voxel = this.column.voxel(x + this.offsetX, y, z + this.offsetZ);
            if (Mapper.isAir(voxel)) return AIR;
            try {
                BlockState state = this.column.mapper.getBlockStateFromBlockId(Mapper.getBlockId(voxel));
                return state == null || me.cortex.voxy.client.config.LodBlockBlacklist.isBlacklisted(state) ? AIR : state;
            } catch (RuntimeException e) {
                return AIR;
            }
        }

        /** Block light, which is what Xaero stores per pixel (Voxy keeps sky | block << 4). */
        byte lightAt(int x, int y, int z) {
            return (byte) ((Mapper.getLightId(this.column.voxel(x + this.offsetX, y, z + this.offsetZ)) >> 4) & 15);
        }

        ResourceKey<Biome> biomeAt(int x, int y, int z) {
            long voxel = this.column.voxel(x + this.offsetX, y, z + this.offsetZ);
            if (Mapper.isAir(voxel)) {
                // Air carries no biome in Voxy; take the block below
                voxel = this.column.voxel(x + this.offsetX, y - 1, z + this.offsetZ);
            }
            int id = Mapper.getBiomeId(voxel);
            var biomes = this.column.biomes;
            return id >= 0 && id < biomes.length ? biomes[id] : null;
        }
    }

    private static void scanPixel(Access column, int x, int z, int startY, PixelScan scan) {
        int lowY = scan.lowY;
        boolean extendedLastStep = false;
        int h = startY;

        while (h >= lowY) {
            BlockState state = column.blockAt(x, h, z);
            FluidState fluid = state.getFluidState();
            BlockState fluidLegacyBlock = fluid.isEmpty() ? null : fluid.createLegacyBlock();
            boolean extendThisStep = !extendedLastStep && scan.hasOverlays() && scan.firstTransparentY - h >= EXTEND_RUN_DEPTH;
            extendedLastStep = extendThisStep;
            int skipY = h;
            if (extendThisStep) {
                skipY = h - 1;
                while (skipY >= lowY) {
                    BlockState trace = column.blockAt(x, skipY, z);
                    FluidState traceFluid = trace.getFluidState();
                    if (!traceFluid.isEmpty()) {
                        if (!fluidOverlayable(traceFluid)) {
                            break;
                        }
                        if (!(trace.getBlock() instanceof AirBlock) && trace.getBlock() == traceFluid.createLegacyBlock().getBlock()) {
                            skipY--;
                            continue;
                        }
                    }
                    if (!blockOverlayable(trace)) {
                        break;
                    }
                    skipY--;
                }
            }

            byte blockLight = column.lightAt(x, h + 1, z);
            if (fluidLegacyBlock != null && scan.step(fluidLegacyBlock, fluidOverlayable(fluid), blockLight, h, extendThisStep, skipY)) {
                scan.floor(state, h, blockLight);
                return;
            }

            Block b = state.getBlock();
            if (!(b instanceof AirBlock)
                    && (fluidLegacyBlock == null || b != fluidLegacyBlock.getBlock())
                    && scan.step(state, blockOverlayable(state), blockLight, h, extendThisStep, skipY)) {
                scan.floor(state, h, blockLight);
                return;
            }

            h = extendThisStep ? skipY : h - 1;
        }
    }

    private static boolean isInvisible(BlockState state) {
        Block b = state.getBlock();
        if (!(b instanceof LiquidBlock) && state.getRenderShape() == RenderShape.INVISIBLE) {
            return true;
        }
        // Same blocks Xaero's MapWriter.isInvisible skips
        if (b == Blocks.TORCH || b == Blocks.GRASS || b == Blocks.GLASS || b == Blocks.GLASS_PANE) {
            return true;
        }
        boolean isFlower = b instanceof PitcherCropBlock || b instanceof TallFlowerBlock || b instanceof FlowerBlock || taggedFlowerNotLeaves(state);
        return b instanceof DoublePlantBlock && !isFlower;
    }

    private static boolean taggedFlowerNotLeaves(BlockState state) {
        try {
            return state.is(BlockTags.FLOWERS) && !state.is(BlockTags.LEAVES);
        } catch (IllegalStateException tagsNotBound) {
            return false;
        }
    }

    private static boolean blockOverlayable(BlockState state) {
        Block b = state.getBlock();
        return b instanceof AirBlock || b instanceof HalfTransparentBlock;
    }

    private static boolean fluidOverlayable(FluidState fluid) {
        Fluid type = fluid.getType();
        return type == Fluids.WATER || type == Fluids.FLOWING_WATER;
    }

    private static boolean hasVanillaColor(BlockState state) {
        if (BUGGED_STATES.contains(state)) {
            return false;
        }
        try {
            MapColor color = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            return color != null && color.col != 0;
        } catch (Throwable t) {
            if (BUGGED_STATES.size() < MAX_BUGGED_STATES) {
                BUGGED_STATES.add(state);
            }
            return false;
        }
    }

    private static boolean isGlowing(BlockState state) {
        return state.getLightEmission() >= 0.5;
    }

    private static final class PixelScan {
        int lowY;
        int topH;
        BlockState floorState;
        int floorY;
        byte floorLight;
        private List<OverlayRun> runs;
        private BlockState runState;
        private byte runLight;
        private int runOpacity;
        private boolean capReached;
        int firstTransparentY;

        void reset(int lowY) {
            this.lowY = lowY;
            this.topH = lowY;
            this.floorState = null;
            this.floorY = 0;
            this.floorLight = 0;
            this.runs = null;
            this.runState = null;
            this.runOpacity = 0;
            this.capReached = false;
            this.firstTransparentY = 0;
        }

        boolean hasOverlays() {
            return this.runState != null || this.runs != null && !this.runs.isEmpty();
        }

        boolean step(BlockState state, boolean overlayable, byte blockLight, int h, boolean extendThisStep, int skipY) {
            if (isInvisible(state)) {
                return false;
            }
            if (!overlayable) {
                if (!hasVanillaColor(state)) {
                    return false;
                }
                if (h > this.topH) {
                    this.topH = h;
                }
                return true;
            }
            if (h > this.topH) {
                this.topH = h;
            }
            if (extendThisStep) {
                if (this.runState != null) {
                    this.runOpacity += this.runState.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) * (h - skipY);
                }
                return false;
            }
            if (this.runState != state && !this.capReached) {
                if (!this.hasOverlays()) {
                    this.firstTransparentY = h;
                }
                this.flushRun();
                if (this.runs != null && this.runs.size() >= MAX_OVERLAYS) {
                    this.capReached = true;
                } else {
                    this.runState = state;
                    this.runLight = blockLight;
                    this.runOpacity = 0;
                }
            }
            if (this.runState != null) {
                this.runOpacity += state.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            }
            return false;
        }

        void floor(BlockState originalState, int h, byte blockLight) {
            this.floorState = originalState;
            this.floorY = h;
            this.floorLight = blockLight;
        }

        private void flushRun() {
            if (this.runState != null) {
                if (this.runs == null) {
                    this.runs = new ArrayList<>(4);
                }
                this.runs.add(new OverlayRun(this.runState, this.runLight, isGlowing(this.runState), this.runOpacity));
                this.runState = null;
            }
        }

        OverlayRun[] finishedRuns() {
            this.flushRun();
            return this.runs != null && !this.runs.isEmpty() ? this.runs.toArray(new OverlayRun[0]) : null;
        }
    }
}
