package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

public final class BiomeBlendPalette {
    // The palette lives at the FRONT of the model colour buffer (entries 0..PALETTE_CAPACITY-1, see
    // quad_util.glsl); the per-model biome colour rows start right after it, so the rows can grow
    // (the buffer is resized) without ever overwriting palette entries.
    public static final int PALETTE_CAPACITY = 8192;//extractBlendIdx is 13 bits
    // 1.44.3: the last 512 entries are the water palette (blended LOD water colours). A fluid quad keeps its shape bits
    // (42..45), so its blend index is the 9-bit biome field alone; quad_util adds WATER_BASE for fluid models.
    public static final int WATER_CAPACITY = 512;
    public static final int WATER_BASE = PALETTE_CAPACITY - WATER_CAPACITY;
    private final int base;
    private final int capacity;

    /** The grass and leaves palette: entries 0..WATER_BASE-1. */
    public BiomeBlendPalette() {
        this(0, WATER_BASE);
    }

    /** A palette at entries {@code base..base+capacity-1} of the colour buffer; indices returned are relative to base. */
    public BiomeBlendPalette(int base, int capacity) {
        this.base = base;
        this.capacity = capacity;
    }
    // Mirror of the biome colour rows. Row bases are relative to the start of the row region (not GPU offsets).
    public record Snapshot(int[] colours, int[] rowBaseByModelId, int stride) {
        static final Snapshot EMPTY = new Snapshot(new int[0], new int[0], 0);
        public int colourOf(int modelId, int biomeId) {
            if (modelId < 0 || modelId >= rowBaseByModelId.length || biomeId < 0 || biomeId >= stride) return -1;
            int base = rowBaseByModelId[modelId], idx = base + biomeId;
            return base < 0 || idx >= colours.length ? -1 : colours[idx];
        }
    }
    private volatile Snapshot snapshot = Snapshot.EMPTY;
    // One slot per 15-bit quantised colour (0xF8F8F8): index, -1 = palette full, UNSET, or CLAIMING.
    // Lock-free and allocation-free on the hit path (the old Integer-keyed map boxed every call).
    private static final int UNSET = -2, CLAIMING = -3;
    private final AtomicIntegerArray lut = new AtomicIntegerArray(1 << 15);
    { for (int i = 0; i < (1 << 15); i++) lut.set(i, UNSET); }
    private final AtomicInteger nextIndex = new AtomicInteger();
    private final ConcurrentLinkedQueue<int[]> pending = new ConcurrentLinkedQueue<>();
    public Snapshot snapshot() { return snapshot; }
    private static int key(int abgr) { return ((abgr >>> 3) & 0x1F) | ((abgr >>> 6) & 0x3E0) | ((abgr >>> 9) & 0x7C00); }
    public int indexFor(int abgr) {
        int k = key(abgr), v = lut.getAcquire(k);
        if (v >= -1) return v;
        if (v == UNSET && lut.compareAndSet(k, UNSET, CLAIMING)) {
            int index = nextIndex.getAndIncrement();
            if (index >= this.capacity) index = -1;
            else pending.add(new int[]{this.base + index, abgr | 0xFF000000});//First writer's full colour is uploaded
            lut.setRelease(k, index);
            return index;
        }
        while ((v = lut.getAcquire(k)) == CLAIMING) Thread.onSpinWait();//Another thread is publishing this key
        return v;
    }
    public boolean drainUploads(GlBuffer buffer) {
        boolean wrote = false; int[] entry;
        while ((entry = pending.poll()) != null) {
            MemoryUtil.memPutInt(UploadStream.INSTANCE.upload(buffer, entry[0] * 4L, 4), entry[1]);
            wrote = true;
        }
        return wrote;
    }
    /**
     * Render thread. Mirrors one model's freshly sampled row ({@code count} colours at {@code address}) at the
     * relative {@code base}; entries {@code count..stride-1} of the row are marked unavailable. Arrays grow
     * geometrically and are written in place, so a burst of model uploads is amortised O(1) per row.
     */
    public void mirrorRow(int modelId, int base, long address, int count, int stride) {
        stride = Math.max(stride, count);
        Snapshot old = snapshot;
        int[] colours = old.colours();
        if (colours.length < base + stride) {
            //Fresh slots read as "unavailable" (-1), not colour 0: a worker holding the previous snapshot shares
            // these arrays and can race this write, so the worst it may see is -1 (falls back), never black
            colours = growCapacity(colours, base + stride, -1);
        }
        for (int i = 0; i < count; i++) colours[base + i] = MemoryUtil.memGetInt(address + i * 4L);
        Arrays.fill(colours, base + count, base + stride, -1);
        //Rows stay written in place (copy-on-write would be O(models^2) over a bake burst). The release fence below
        // orders colours before the row base; readers that load the snapshot through the volatile field get full
        // happens-before, and a racing reader of an older snapshot sees either the old base or -1 colours.
        int[] rows = old.rowBaseByModelId();
        if (rows.length <= modelId) {
            rows = growCapacity(rows, modelId + 1, -1);
        }
        //Colours must be visible before a reader holding the previous snapshot can see this row base
        VarHandle.releaseFence();
        rows[modelId] = base;
        //All rows share one stride (a rebuild re-lays everything out); min() guarantees a lookup never runs into the next row
        snapshot = new Snapshot(colours, rows, old.rowBaseByModelId().length == 0 ? stride : Math.min(old.stride(), stride));
    }
    public void mirrorRebuild(long pairs, int modelCount, long address, int colourCount, int stride) {
        int max = 0;
        for (int i = 0; i < modelCount; i++) max = Math.max(max, (int) MemoryUtil.memGetLong(pairs + i * 8L));
        int[] rows = grow(new int[0], Math.max(snapshot.rowBaseByModelId().length, max + 1));
        for (int i = 0; i < modelCount; i++) { long pair = MemoryUtil.memGetLong(pairs + i * 8L); rows[(int) pair] = (int)(pair >>> 32); }
        int[] colours = new int[colourCount];
        for (int i = 0; i < colourCount; i++) colours[i] = MemoryUtil.memGetInt(address + i * 4L);
        snapshot = new Snapshot(colours, rows, stride);
    }
    private static int[] grow(int[] old, int length) {
        int[] result = Arrays.copyOf(old, Math.max(old.length, length));
        Arrays.fill(result, old.length, result.length, -1);
        return result;
    }
    /** Grows to at least {@code length} with amortised doubling; new tail entries are set to {@code fill}. */
    private static int[] growCapacity(int[] old, int length, int fill) {
        int[] result = Arrays.copyOf(old, Math.max(length, Math.max(16, old.length * 2)));
        if (fill != 0) Arrays.fill(result, old.length, result.length, fill);
        return result;
    }
}
