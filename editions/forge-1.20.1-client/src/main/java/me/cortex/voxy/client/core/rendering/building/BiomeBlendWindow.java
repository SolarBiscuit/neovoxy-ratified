package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.model.BiomeBlendPalette;

/**
 * Averages a model's biome colours over a square window of one section layer. 1.48.0 (M13): from summed-area tables, so
 * a voxel costs four reads instead of up to 225 (a 15x15 window). Same results as adding up the window, checked by
 * verifyBiomeBlend. One per mesh worker, not thread safe.
 */
public final class BiomeBlendWindow {
    public static final int MAX_EXTENT = 32 + 2 * 7;
    private static final int SIDE = MAX_EXTENT + 1;
    private static final int SLOTS = 4;//Models of one layer that get a table at the same time (grass, fern, two leaves)

    //Biome per cell (-1 = air, which takes the blended voxel's own biome); filled by the caller before beginLayer
    public final int[] grid = new int[MAX_EXTENT * MAX_EXTENT];
    private int extent, window;
    private boolean mixed;

    //Sums over the cells that are not air, in one long: biome^2 (bits 33-62), biome (12-32), number of cells (0-11)
    private final long[] biomeSums = new long[SIDE * SIDE];

    private final int[] slotModel = new int[SLOTS];
    private final int[] slotReads = new int[SLOTS];//Cells added up directly so far
    private final byte[] slotState = new byte[SLOTS];
    private static final byte COUNTING = 0, SUMMED = 1, DIRECT = 2;
    //Per slot, over the cells that are not air: blue (40-59), green (20-39), red (0-19)
    private final long[][] colourSums = new long[SLOTS][];

    /** Starts a layer whose biomes are in {@link #grid} (extent x extent cells). False when it has a single biome. */
    public boolean beginLayer(int extent, int window) {
        this.extent = extent;
        this.window = window;
        java.util.Arrays.fill(this.slotModel, -1);
        int first = -1;
        this.mixed = false;
        for (int i = 0; i < extent * extent; i++) {
            int biome = this.grid[i];
            if (biome < 0) continue;
            if (first < 0) first = biome;
            else if (biome != first) {
                this.mixed = true;
                break;
            }
        }
        if (!this.mixed) return false;
        for (int z = 0; z < extent; z++) {
            long row = 0;
            for (int x = 0; x < extent; x++) {
                long biome = this.grid[x + z * extent];
                if (biome >= 0) row += biome * biome << 33 | biome << 12 | 1;
                this.biomeSums[x + 1 + (z + 1) * SIDE] = this.biomeSums[x + 1 + z * SIDE] + row;
            }
        }
        return true;
    }

    public boolean mixed() {
        return this.mixed;
    }

    /**
     * The average colour (0xBBGGRR) of the window whose first cell is (x, z), or -1 when there is nothing to blend: only
     * the centre's biome in it, or a colour that is not known yet.
     */
    public int blend(BiomeBlendPalette.Snapshot colours, int modelId, int x, int z, int centerBiome) {
        long biomes = sum(this.biomeSums, x, z);
        long cells = biomes & 0xFFF, sum = biomes >>> 12 & 0x1FFFFF, squares = biomes >>> 33;
        //The squared distances to the centre's biome add up to zero only when every biome is the centre's
        if (squares - 2 * centerBiome * sum + cells * centerBiome * centerBiome == 0) return -1;

        int samples = this.window * this.window;
        int slot = modelId & SLOTS - 1;
        if (this.slotModel[slot] != modelId) {
            this.slotModel[slot] = modelId;
            this.slotReads[slot] = 0;
            this.slotState[slot] = COUNTING;
        }
        if (this.slotState[slot] == COUNTING) {
            //A table costs a pass over the whole layer; a few voxels of a model are cheaper without one
            if (this.slotReads[slot] >= this.extent * this.extent) {
                this.slotState[slot] = this.sumColours(colours, modelId, slot) ? SUMMED : DIRECT;
            } else {
                this.slotReads[slot] += samples;
            }
        }
        if (this.slotState[slot] != SUMMED) return this.addUp(colours, modelId, x, z, centerBiome);

        long total = sum(this.colourSums[slot], x, z);
        int air = samples - (int) cells;
        int red = (int) (total & 0xFFFFF), green = (int) (total >>> 20 & 0xFFFFF), blue = (int) (total >>> 40);
        if (air != 0) {
            int colour = colours.colourOf(modelId, centerBiome);
            if (colour == -1) return -1;
            red += (colour & 0xFF) * air;
            green += (colour >>> 8 & 0xFF) * air;
            blue += (colour >>> 16 & 0xFF) * air;
        }
        return red / samples | green / samples << 8 | blue / samples << 16;
    }

    private long sum(long[] table, int x, int z) {
        int top = x + z * SIDE, bottom = top + this.window * SIDE;
        return table[bottom + this.window] - table[bottom] - table[top + this.window] + table[top];
    }

    //False when a biome of the layer has no colour yet: windows without it can still be blended, one by one
    private boolean sumColours(BiomeBlendPalette.Snapshot colours, int modelId, int slot) {
        long[] table = this.colourSums[slot];
        if (table == null) table = this.colourSums[slot] = new long[SIDE * SIDE];
        int lastBiome = -1;
        long last = 0;
        for (int z = 0; z < this.extent; z++) {
            long row = 0;
            for (int x = 0; x < this.extent; x++) {
                int biome = this.grid[x + z * this.extent];
                if (biome >= 0) {
                    if (biome != lastBiome) {
                        int colour = colours.colourOf(modelId, biome);
                        if (colour == -1) return false;
                        lastBiome = biome;
                        last = colour & 0xFFL | (colour >>> 8 & 0xFFL) << 20 | (colour >>> 16 & 0xFFL) << 40;
                    }
                    row += last;
                }
                table[x + 1 + (z + 1) * SIDE] = table[x + 1 + z * SIDE] + row;
            }
        }
        return true;
    }

    private int addUp(BiomeBlendPalette.Snapshot colours, int modelId, int x, int z, int centerBiome) {
        int red = 0, green = 0, blue = 0;
        for (int dz = 0; dz < this.window; dz++) {
            int row = x + (z + dz) * this.extent;
            for (int dx = 0; dx < this.window; dx++) {
                int biome = this.grid[row + dx];
                int colour = colours.colourOf(modelId, biome < 0 ? centerBiome : biome);
                if (colour == -1) return -1;
                red += colour & 0xFF;
                green += colour >>> 8 & 0xFF;
                blue += colour >>> 16 & 0xFF;
            }
        }
        int samples = this.window * this.window;
        return red / samples | green / samples << 8 | blue / samples << 16;
    }
}
