package me.cortex.voxy.client.compat.bathymetry;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;

import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL45C.glCopyNamedBufferSubData;

/**
 * Thickness grids are assigned from the async node-manager thread.
 * All GlBuffer create/resize/upload happens on the render thread in {@link #tickUploads()}.
 * <p>
 * The ramp pool and the section pointer table are only allocated once a grid exists; until then (and whenever the
 * compat is disabled) a small zeroed buffer is bound in their place so the shaders never see an unbound SSBO.
 */
public final class BathymetryRampManager {
    public static final BathymetryRampManager INSTANCE = new BathymetryRampManager();
    public static final int RAMP_BYTES = LodWaterColumnSampler.GRID_BYTES;
    public static final int DRAW_SCRATCH_BINDING = 13;
    public static final int SECTION_PTR_BINDING = 14;
    public static final int POOL_BINDING = 15;
    //LOD draws use bindings below 10: shader packs' voxy.json SSBOs are bound from 10 up in the patched draw passes
    public static final int DRAW_SCRATCH_DRAW_BINDING = 9;
    public static final int POOL_DRAW_BINDING = 6;
    //Starts small and grows by 1.5x: most worlds need a few MB of ramps, and a 32MB up-front pool cost low VRAM cards
    private static final long POOL_BYTES = 4L * 1024 * 1024;
    private static final int POOL_BASE = 1024;
    private static final long MIN_PTR_TABLE_BYTES = 4096;
    // Bound in place of the pool / pointer table while they do not exist; all zero, so every pointer reads as "no grid"
    private static final long EMPTY_BUFFER_BYTES = 4096;

    private final Object cpuLock = new Object();
    // Everything below up to the GL resources is guarded by cpuLock
    private ArrayList<Upload> pending = new ArrayList<>();
    private final ArrayDeque<Integer> freeOffsets = new ArrayDeque<>();
    private int[] sectionPtrCpu = new int[0];
    private int nextPoolOffset = POOL_BASE;
    // Inclusive range of sectionPtrCpu entries not yet uploaded (dirtyMax < 0 = clean)
    private int dirtyMin = Integer.MAX_VALUE;
    private int dirtyMax = -1;

    // Set when mesh-baked Bathymetry settings change; consumed on the render thread by BathymetryCompat.clientTick
    private volatile boolean remeshRequested;

    private GlBuffer rampPool;
    private GlBuffer sectionRampPtr;
    private GlBuffer emptyBuffer;

    private record Upload(int byteOffset, MemoryBuffer data) {
    }

    private BathymetryRampManager() {
    }

    public void assignSection(int sectionId, byte[] thicknessGrid) {
        if (thicknessGrid == null || thicknessGrid.length != RAMP_BYTES || !BathymetryCompat.enabled()) {
            // No grid (the common case, and always while disabled): only drop a stale pointer if there is one
            this.clearSection(sectionId);
            return;
        }
        synchronized (this.cpuLock) {
            this.growCpuArray(sectionId);
            this.releaseSlot(this.sectionPtrCpu[sectionId]);
            int offset = this.allocatePoolSlot();
            MemoryBuffer buf = new MemoryBuffer(RAMP_BYTES);
            for (int i = 0; i < thicknessGrid.length; i++) {
                MemoryUtil.memPutByte(buf.address + i, thicknessGrid[i]);
            }
            // Queued under the same lock that publishes the pointer, so tickUploads never uploads a pointer
            // without the data it points at
            this.pending.add(new Upload(offset, buf));
            this.sectionPtrCpu[sectionId] = offset;
            this.markDirty(sectionId);
        }
    }

    public void clearSection(int sectionId) {
        synchronized (this.cpuLock) {
            if (sectionId < 0 || sectionId >= this.sectionPtrCpu.length) {
                return;
            }
            int old = this.sectionPtrCpu[sectionId];
            if (old == 0) {
                return;
            }
            this.releaseSlot(old);
            this.sectionPtrCpu[sectionId] = 0;
            this.markDirty(sectionId);
        }
    }

    public int sectionRampByteOffset(int sectionId) {
        synchronized (this.cpuLock) {
            if (sectionId < 0 || sectionId >= this.sectionPtrCpu.length) {
                return 0;
            }
            return this.sectionPtrCpu[sectionId];
        }
    }

    /** Settings baked into the thickness grids changed (or the compat got enabled): loaded sections need a remesh. */
    public void onConfigChanged() {
        this.remeshRequested = true;
    }

    /** Render thread: true once after {@link #onConfigChanged()}. */
    public boolean consumeRemeshRequest() {
        if (!this.remeshRequested) {
            return false;
        }
        this.remeshRequested = false;
        return true;
    }

    /** Render thread only: flush pending ramp data before cmdgen reads section pointers. */
    public void prepareForDraw() {
        this.tickUploads();
    }

    /** Render thread only. */
    public void tickUploads() {
        ArrayList<Upload> uploads = null;
        int[] ptrs = null;
        int ptrBase = 0;
        // Drain the queued grid data and snapshot the dirty pointers atomically: every pointer published here has
        // its data in this batch (a slot recycled in between cannot be exposed with its previous owner's grid)
        synchronized (this.cpuLock) {
            if (!this.pending.isEmpty()) {
                uploads = this.pending;
                this.pending = new ArrayList<>();
            }
            if (this.dirtyMax >= 0) {
                ptrBase = this.dirtyMin;
                ptrs = Arrays.copyOfRange(this.sectionPtrCpu, this.dirtyMin, this.dirtyMax + 1);
                this.dirtyMin = Integer.MAX_VALUE;
                this.dirtyMax = -1;
            }
        }

        // Ramp data first, then the pointers that reference it
        if (uploads != null) {
            try {
                if (this.rampPool == null) {
                    this.rampPool = new GlBuffer(POOL_BYTES).zero();
                }
                for (Upload job : uploads) {
                    this.ensurePoolCapacity(job.byteOffset);
                    long ptr = UploadStream.INSTANCE.upload(this.rampPool, job.byteOffset, RAMP_BYTES);
                    MemoryUtil.memCopy(job.data.address, ptr, RAMP_BYTES);
                }
            } finally {
                for (Upload job : uploads) {
                    job.data.free();
                }
            }
            UploadStream.INSTANCE.commit();
        }
        if (ptrs != null) {
            boolean uploaded = false;
            try {
                this.uploadSectionPtrs(ptrBase, ptrs);
                uploaded = true;
            } finally {
                if (!uploaded) {//1.48.0 (L7): a failed upload lost the range, those sections kept stale pointers for good
                    synchronized (this.cpuLock) {
                        this.markDirty(ptrBase);
                        this.markDirty(ptrBase + ptrs.length - 1);
                    }
                }
            }
        }
    }

    /** Render thread only: the ramp pool for the LOD draw passes (the pointer table is only read by cmdgen). */
    public void bindForDraw() {
        if (this.emptyBuffer == null) {
            this.emptyBuffer = new GlBuffer(EMPTY_BUFFER_BYTES).zero();
        }
        GlBuffer pool = BathymetryCompat.enabled() && this.rampPool != null ? this.rampPool : this.emptyBuffer;
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, POOL_DRAW_BINDING, pool.id);
    }

    /** Render thread only. */
    public void bind() {
        if (this.emptyBuffer == null) {
            this.emptyBuffer = new GlBuffer(EMPTY_BUFFER_BYTES).zero();
        }
        boolean enabled = BathymetryCompat.enabled();
        GlBuffer pool = enabled && this.rampPool != null ? this.rampPool : this.emptyBuffer;
        GlBuffer ptrs = enabled && this.sectionRampPtr != null ? this.sectionRampPtr : this.emptyBuffer;
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, POOL_BINDING, pool.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, SECTION_PTR_BINDING, ptrs.id);
    }

    public void writeUniforms(long ptr, BathymetryConfigBridge.Snapshot snap) {
        float enabled = BathymetryCompat.enabled() && snap.active() ? 1.0f : 0.0f;
        MemoryUtil.memPutFloat(ptr, enabled);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, snap.intensity());
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, snap.shallowDepth());
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, Math.max(snap.deepDepth(), snap.shallowDepth() + 1.0f));
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, ((snap.shallowTintRgb() >> 16) & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, ((snap.shallowTintRgb() >> 8) & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, (snap.shallowTintRgb() & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, ((snap.deepTintRgb() >> 16) & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, ((snap.deepTintRgb() >> 8) & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, (snap.deepTintRgb() & 0xFF) / 255.0f);
        ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f);
    }

    private void growCpuArray(int sectionId) {
        int need = sectionId + 1;
        if (need <= this.sectionPtrCpu.length) {
            return;
        }
        int newLen = Math.max(need, this.sectionPtrCpu.length * 2 + 1);
        this.sectionPtrCpu = Arrays.copyOf(this.sectionPtrCpu, newLen);
    }

    private void markDirty(int sectionId) {
        this.dirtyMin = Math.min(this.dirtyMin, sectionId);
        this.dirtyMax = Math.max(this.dirtyMax, sectionId);
    }

    private void ensurePoolCapacity(int byteOffset) {
        long need = (long) byteOffset + RAMP_BYTES;
        if (this.rampPool.size() >= need) {
            return;
        }
        long newSize = Math.max(this.rampPool.size() + (this.rampPool.size() >> 1), need);
        newSize = (newSize + (1L << 20) - 1) & ~((1L << 20) - 1);//Whole MB
        Logger.info("Growing Bathymetry ramp pool to " + newSize + " bytes (offset " + byteOffset + ")");
        UploadStream.INSTANCE.commit();
        GlBuffer grown = new GlBuffer(newSize).zero();
        glCopyNamedBufferSubData(this.rampPool.id, grown.id, 0, 0, this.rampPool.size());
        this.rampPool.free();
        this.rampPool = grown;
    }

    /** Uploads only the dirty range; the table grows by powers of two and keeps the entries already uploaded. */
    private void uploadSectionPtrs(int base, int[] ptrs) {
        long need = ((long) base + ptrs.length) * 4;
        if (this.sectionRampPtr == null || this.sectionRampPtr.size() < need) {
            long newSize = Math.max(MIN_PTR_TABLE_BYTES, Long.highestOneBit(need - 1) << 1);
            UploadStream.INSTANCE.commit();
            GlBuffer grown = new GlBuffer(newSize).zero();
            GlBuffer old = this.sectionRampPtr;
            if (old != null) {
                glCopyNamedBufferSubData(old.id, grown.id, 0, 0, old.size());
                old.free();
            }
            this.sectionRampPtr = grown;
        }
        long ptr = UploadStream.INSTANCE.upload(this.sectionRampPtr, (long) base * 4, (long) ptrs.length * 4);
        for (int i = 0; i < ptrs.length; i++) {
            MemoryUtil.memPutInt(ptr + i * 4L, ptrs[i]);
        }
        UploadStream.INSTANCE.commit();
    }

    private int allocatePoolSlot() {
        Integer recycled = this.freeOffsets.pollLast();
        if (recycled != null) {
            return recycled;
        }
        int offset = this.nextPoolOffset;
        this.nextPoolOffset += RAMP_BYTES;
        return offset;
    }

    private void releaseSlot(int offset) {
        if (offset != 0) {
            this.freeOffsets.addLast(offset);
        }
    }

    public void free() {
        if (this.rampPool != null) {
            this.rampPool.free();
            this.rampPool = null;
        }
        if (this.sectionRampPtr != null) {
            this.sectionRampPtr.free();
            this.sectionRampPtr = null;
        }
        if (this.emptyBuffer != null) {
            this.emptyBuffer.free();
            this.emptyBuffer = null;
        }
        synchronized (this.cpuLock) {
            for (Upload upload : this.pending) {
                upload.data.free();
            }
            this.pending = new ArrayList<>();
            this.sectionPtrCpu = new int[0];
            this.nextPoolOffset = POOL_BASE;
            this.dirtyMin = Integer.MAX_VALUE;
            this.dirtyMax = -1;
            this.freeOffsets.clear();
        }
    }
}
