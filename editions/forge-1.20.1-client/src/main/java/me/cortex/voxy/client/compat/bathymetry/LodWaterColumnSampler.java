package me.cortex.voxy.client.compat.bathymetry;

import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;

/**
 * Builds a 33x33 grid of water thickness at LOD cell corners for Bathymetry depth tint.
 * Mirrors Bathymetry's {@code WaterDepthTint}: per-column water thickness (scanned at most deepDepth + 2 blocks
 * below the surface, so never more than deepDepth + 3), then (with smooth edges) a tent-weighted average around
 * each corner over its smoothing radius in blocks, skipping dry columns. The shader turns the corners into a ramp
 * and interpolates it across each cell, like vanilla's per-vertex colours. Thickness is stored in quarter blocks.
 * <p>
 * Columns within the smoothing reach of a section border are read from the neighbouring section, like Bathymetry
 * reads the real neighbouring columns; only when that section does not exist is the edge column repeated.
 * <p>
 * Coarse LODs (one cell = 2^lvl blocks) only know whole-cell water: the surface and bed cells are counted as
 * full even though both are partly air or ground, so a 5-block river read as 8 blocks deep at LOD 3 and every
 * river column got the same depth (no shore fade, and a visible step against LOD 0). There a column is
 * estimated as one cell less than its water cells, and dry columns count as depth 0 in the smoothing so depth
 * tapers to the shore.
 * <p>
 * Water that continues below the section floor is followed into the section underneath.
 * <p>
 * With a Sodium-family renderer Bathymetry reads its columns through Sodium's WorldSlice, which is air more than 2
 * blocks below the 16-block section of the water block being meshed: near sea-level water never measures more than
 * about 17 blocks. Columns are capped the same way ({@link BathymetryConfigBridge#sodiumSliceClip}), or deep LOD
 * ocean reached the full deep tint while the water nearby stayed much lighter. (The slice's horizontal 2-block limit
 * only trims the smoothing at section borders and is not copied.)
 */
public final class LodWaterColumnSampler {
    public static final int GRID = 32;
    public static final int CORNERS = GRID + 1;
    /** Corner grid size rounded up to a whole uint so pool slots stay word aligned. */
    public static final int GRID_BYTES = (CORNERS * CORNERS + 3) & ~3;
    public static final float THICKNESS_SCALE = 4.0f;

    private static final int SELF = 4;//slot of this section in the 3x3 neighbourhood, slot = (dx+1) + (dz+1)*3

    private final ModelFactory modelMan;
    private final WorldEngine world;
    private final WorldSection section;
    private final BathymetryConfigBridge.Snapshot config;
    private final int lodScale;
    private final boolean coarse;
    private final float peak;
    private final int margin;
    private final int ext;
    private final float capBlocks;
    /** Water cells at which a column already reaches capBlocks: scans stop there. */
    private final int capCells;
    private final float[] columns;
    private final boolean sliceClip;

    // Raw voxel data of the 3x3 sections at this height and the per-column water run at the top of the section
    // below each of them; loaded on first use, released at the end of buildThicknessGrid
    private final long[][] data = new long[9][];
    private final boolean[] dataTried = new boolean[9];
    private final int[][] belowCounts = new int[9][];
    private final boolean[] belowTried = new boolean[9];
    private final WorldSection[] held = new WorldSection[18];
    private int heldCount;

    public LodWaterColumnSampler(ModelFactory modelMan, WorldEngine world, WorldSection section,
                                 BathymetryConfigBridge.Snapshot config) {
        this.modelMan = modelMan;
        this.world = world;
        this.section = section;
        this.config = config;
        this.lodScale = 1 << section.lvl;
        this.coarse = section.lvl > 0;
        // Bathymetry's tent: columns whose centre lies within (radius + 1) blocks of the corner contribute with
        // weight (radius + 1 - distance). Without smooth edges vanilla uses the block's own column; the closest a
        // corner grid gets is the adjacent cells (radius 0).
        this.peak = (config.smoothEdges() ? config.smoothingRadius() : 0) + 1.0f;
        this.margin = (int) Math.ceil(this.peak / this.lodScale);
        this.ext = GRID + 2 * this.margin;
        this.columns = new float[this.ext * this.ext];
        this.sliceClip = BathymetryConfigBridge.sodiumSliceClip();
        // Bathymetry: deepDepth = max(deep, shallow + 1), maxScan = (int) deepDepth + 2, thickness <= maxScan + 1
        float deep = Math.max(config.deepDepth(), config.shallowDepth() + 1.0f);
        this.capBlocks = (int) deep + 3;
        // L0: one cell = one block. Coarse: blocks = (cells - 1) * scale, so the cap is reached one cell later
        this.capCells = this.coarse ? (int) Math.ceil(this.capBlocks / this.lodScale) + 1 : (int) this.capBlocks;
    }

    public byte[] buildThicknessGrid() {
        if (!this.config.active()) {
            return null;
        }
        try {
            this.data[SELF] = this.section._unsafeGetRawDataArray();
            this.dataTried[SELF] = true;
            boolean any = false;
            // Which neighbours the smoothing can reach from water in this section (bit = slot)
            int needed = 0;
            for (int z = 0; z < GRID; z++) {
                for (int x = 0; x < GRID; x++) {
                    float t = this.columnThickness(SELF, x, z);
                    this.columns[(x + this.margin) + (z + this.margin) * this.ext] = t;
                    if (t > 0.0f) {
                        any = true;
                        int dx = x < this.margin ? -1 : x >= GRID - this.margin ? 1 : 0;
                        int dz = z < this.margin ? -1 : z >= GRID - this.margin ? 1 : 0;
                        if (dx != 0) needed |= 1 << ((dx + 1) + 3);
                        if (dz != 0) needed |= 1 << (1 + (dz + 1) * 3);
                        if (dx != 0 && dz != 0) needed |= 1 << ((dx + 1) + (dz + 1) * 3);
                    }
                }
            }
            if (!any) {
                return null;
            }
            this.fillMargin(needed);

            // The tent weight is a product wx * wz, so the 2D average splits into a pass along x (per margin row) and
            // one along z: 2 * 2m taps per corner instead of (2m)^2
            int taps = 2 * this.margin;
            float[] w = new float[taps];
            for (int k = 0; k < taps; k++) {
                w[k] = Math.max(0.0f, this.tentWeight(k - this.margin));
            }
            float[] rowSum = new float[CORNERS * this.ext];
            float[] rowWeight = new float[CORNERS * this.ext];
            for (int ez = 0; ez < this.ext; ez++) {
                int rowBase = ez * this.ext;
                for (int cx = 0; cx < CORNERS; cx++) {
                    float sum = 0.0f;
                    float weight = 0.0f;
                    for (int k = 0; k < taps; k++) {
                        float wx = w[k];
                        if (wx <= 0.0f) continue;
                        float t = this.columns[rowBase + cx + k];
                        // Bathymetry skips dry columns; coarse cells cannot see the shallow shore inside them, so
                        // there dry neighbours count as depth 0 and depth tapers towards the bank
                        if (t > 0.0f || this.coarse) {
                            sum += t * wx;
                            weight += wx;
                        }
                    }
                    rowSum[cx + ez * CORNERS] = sum;
                    rowWeight[cx + ez * CORNERS] = weight;
                }
            }

            byte[] grid = new byte[GRID_BYTES];
            for (int cz = 0; cz < CORNERS; cz++) {
                for (int cx = 0; cx < CORNERS; cx++) {
                    float sum = 0.0f;
                    float weight = 0.0f;
                    for (int k = 0; k < taps; k++) {
                        float wz = w[k];
                        if (wz <= 0.0f) continue;
                        int idx = cx + (cz + k) * CORNERS;
                        sum += rowSum[idx] * wz;
                        weight += rowWeight[idx] * wz;
                    }
                    float thickness = weight > 0.0f ? sum / weight : 0.0f;
                    grid[cx + cz * CORNERS] = (byte) Math.min(255, Math.round(thickness * THICKNESS_SCALE));
                }
            }
            return grid;
        } finally {
            for (int i = 0; i < this.heldCount; i++) {
                this.held[i].release();
                this.held[i] = null;
            }
            this.heldCount = 0;
        }
    }

    /** Columns around the section: from the neighbour when it is needed and exists, else the nearest edge column. */
    private void fillMargin(int needed) {
        for (int ez = 0; ez < this.ext; ez++) {
            int lz = ez - this.margin;
            int dz = lz < 0 ? -1 : lz >= GRID ? 1 : 0;
            for (int ex = 0; ex < this.ext; ex++) {
                int lx = ex - this.margin;
                int dx = lx < 0 ? -1 : lx >= GRID ? 1 : 0;
                if (dx == 0 && dz == 0) continue;
                int slot = (dx + 1) + (dz + 1) * 3;
                float t;
                if ((needed & (1 << slot)) != 0 && this.neighbourData(slot) != null) {
                    t = this.columnThickness(slot, lx - dx * GRID, lz - dz * GRID);
                } else {
                    int cx = Math.max(0, Math.min(GRID - 1, lx));
                    int cz = Math.max(0, Math.min(GRID - 1, lz));
                    t = this.columns[(cx + this.margin) + (cz + this.margin) * this.ext];
                }
                this.columns[ex + ez * this.ext] = t;
            }
        }
    }

    /** Weight of the cell starting {@code d} cells from a corner; the two touching cells always count. */
    private float tentWeight(int d) {
        float distanceBlocks = Math.abs(d + 0.5f) * this.lodScale;
        float w = this.peak - distanceBlocks;
        if (w <= 0.0f && (d == -1 || d == 0)) {
            w = 1e-3f;
        }
        return w;
    }

    private long[] neighbourData(int slot) {
        if (!this.dataTried[slot]) {
            this.dataTried[slot] = true;
            int dx = slot % 3 - 1;
            int dz = slot / 3 - 1;
            WorldSection sec = this.acquire(this.section.x + dx, this.section.y, this.section.z + dz);
            if (sec != null) {
                this.data[slot] = sec._unsafeGetRawDataArray();
            }
        }
        return this.data[slot];
    }

    private WorldSection acquire(int x, int y, int z) {
        if (this.world == null || this.heldCount == this.held.length) {
            return null;
        }
        WorldSection sec = this.world.acquireIfExists(this.section.lvl, x, y, z);
        if (sec != null) {
            this.held[this.heldCount++] = sec;
        }
        return sec;
    }

    /** Water thickness (blocks) of a column, from its top water voxel down, capped like Bathymetry's scan. */
    private float columnThickness(int slot, int x, int z) {
        long[] raw = this.data[slot];
        int top = -1;
        for (int y = GRID - 1; y >= 0; y--) {
            if (this.rawIsWater(raw[WorldSection.getIndex(x, y, z)])) {
                top = y;
                break;
            }
        }
        if (top < 0) {
            return 0.0f;
        }
        int bottom = top;
        //Deeper than the cap reads the same as the cap: stop there (and skip the section below)
        for (int y = top - 1; y >= 0 && top - bottom + 1 < this.capCells; y--) {
            long v = raw[WorldSection.getIndex(x, y, z)];
            if (this.rawIsWater(v) || (this.coarse && !this.rawIsOpaque(v))) {
                bottom = y;
            } else {
                break;
            }
        }
        int cells = top - bottom + 1;
        if (bottom == 0 && cells < this.capCells) {
            cells += this.cellsContinuingBelow(slot, x, z);
        }
        float blocks = this.coarse ? Math.max(0.5f, cells - 1.0f) * this.lodScale : cells;// surface and bed cells are only partly water
        blocks = Math.min(blocks, this.capBlocks);
        if (this.sliceClip) {
            //Top water block in world space (coarse: the top block of the cell), then Sodium's slice floor under it
            int topY = (this.section.y * GRID + top + 1) * this.lodScale - 1;
            int sliceFloor = (topY & ~15) - 2;
            blocks = Math.min(blocks, topY - sliceFloor + 1);
        }
        return blocks;
    }

    /** Water cells directly under the section floor in this column (the section below, top down). */
    private int cellsContinuingBelow(int slot, int x, int z) {
        if (!this.belowTried[slot]) {
            this.belowTried[slot] = true;
            WorldSection sec = this.acquire(this.section.x + slot % 3 - 1, this.section.y - 1, this.section.z + slot / 3 - 1);
            if (sec != null) {
                this.belowCounts[slot] = this.countBelowColumns(sec._unsafeGetRawDataArray());
            }
        }
        int[] counts = this.belowCounts[slot];
        return counts == null ? 0 : counts[x + z * GRID];
    }

    /** Water run length from the top of each column of {@code raw}. */
    private int[] countBelowColumns(long[] raw) {
        int[] counts = new int[GRID * GRID];
        for (int z = 0; z < GRID; z++) {
            for (int x = 0; x < GRID; x++) {
                int count = 0;
                for (int y = GRID - 1; y >= 0 && count < this.capCells; y--) {
                    long v = raw[WorldSection.getIndex(x, y, z)];
                    if (this.rawIsWater(v) || (this.coarse && !this.rawIsOpaque(v))) {
                        count++;
                    } else {
                        break;
                    }
                }
                counts[x + z * GRID] = count;
            }
        }
        return counts;
    }

    /** Water test on a raw Mapper voxel (water blocks and waterlogged blocks). */
    private boolean rawIsWater(long sample) {
        if (sample == 0 || Mapper.isAir(sample)) {
            return false;
        }
        int modelId = this.rawModelId(sample);
        if (modelId <= 0) {
            return false;
        }
        long metadata = this.modelMan.getModelMetadataFromClientId(modelId);
        if (!ModelQueries.isFluid(metadata) && !ModelQueries.containsFluid(metadata)) {
            return false;
        }
        if (ModelQueries.containsFluid(metadata) && !ModelQueries.isFluid(metadata)) {
            modelId = this.modelMan.getFluidClientStateId(modelId);
        }
        return this.modelMan.getVanillaFluidKind(modelId) == 1;
    }

    private boolean rawIsOpaque(long sample) {
        if (sample == 0 || Mapper.isAir(sample)) {
            return false;
        }
        int modelId = this.rawModelId(sample);
        return modelId > 0 && ModelQueries.isFullyOpaque(this.modelMan.getModelMetadataFromClientId(modelId));
    }

    private int rawModelId(long sample) {
        int blockId = Mapper.getBlockId(sample);
        var mapping = this.modelMan._unsafeRawAccess();
        int modelId = blockId < mapping.length ? mapping[blockId] : -1;
        java.lang.invoke.VarHandle.acquireFence();
        return modelId;
    }

    // ---- shader mirror (bathymetry.glsl), used by /voxy debug bathymetry ----------------------------------------

    /** Bathymetry's smoothstep ramp from water thickness. */
    public static float rampFromThickness(float thickness, BathymetryConfigBridge.Snapshot config) {
        if (thickness <= 0.0f) return 0.0f;
        float shallow = config.shallowDepth();
        float deep = Math.max(config.deepDepth(), shallow + 1.0f);
        float t = (thickness - shallow) / (deep - shallow);
        if (t <= 0.0f) return 0.0f;
        if (t >= 1.0f) return 1.0f;
        return t * t * (3.0f - 2.0f * t);
    }

    /** Ramp the shader draws at {@code local} (cells from the section origin): corner ramps interpolated across the cell. */
    public static float rampAt(byte[] grid, float localX, float localZ, BathymetryConfigBridge.Snapshot config) {
        if (grid == null) return 0.0f;
        float px = Math.max(0.0f, Math.min(GRID, localX));
        float pz = Math.max(0.0f, Math.min(GRID, localZ));
        int x0 = Math.min((int) Math.floor(px), GRID - 1);
        int z0 = Math.min((int) Math.floor(pz), GRID - 1);
        float fx = px - x0;
        float fz = pz - z0;
        float r00 = rampFromThickness(cornerThickness(grid, x0, z0), config);
        float r10 = rampFromThickness(cornerThickness(grid, x0 + 1, z0), config);
        float r01 = rampFromThickness(cornerThickness(grid, x0, z0 + 1), config);
        float r11 = rampFromThickness(cornerThickness(grid, x0 + 1, z0 + 1), config);
        float a = r00 + (r10 - r00) * fx;
        float b = r01 + (r11 - r01) * fx;
        return a + (b - a) * fz;
    }

    private static float cornerThickness(byte[] grid, int x, int z) {
        return (grid[x + z * CORNERS] & 0xFF) / THICKNESS_SCALE;
    }
}
