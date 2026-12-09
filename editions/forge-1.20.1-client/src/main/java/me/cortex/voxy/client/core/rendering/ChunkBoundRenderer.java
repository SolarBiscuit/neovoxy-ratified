package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.AutoBindingShader;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.mixin.sodium.AccessorRenderSectionManager;
import me.cortex.voxy.client.mixin.sodium.AccessorSodiumWorldRenderer;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.LocalSectionIndex;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.ARBDirectStateAccess.glCopyNamedBufferSubData;
import static org.lwjgl.opengl.GL11.GL_TRIANGLES;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL15.GL_ELEMENT_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31.glDrawElementsInstanced;
import static org.lwjgl.opengl.GL42.glDrawElementsInstancedBaseInstance;

//This is a render subsystem, its very simple in what it does
// it renders an AABB around loaded chunks, thats it
public class ChunkBoundRenderer {
    private static final int INIT_MAX_CHUNK_COUNT = 1<<12;
    private GlBuffer chunkPosBuffer = new GlBuffer(INIT_MAX_CHUNK_COUNT*8);//Stored as ivec2
    private GlBuffer visiblePosBuffer = new GlBuffer(INIT_MAX_CHUNK_COUNT*8L);
    private final GlBuffer uniformBuffer = new GlBuffer(128);
    private final Long2IntOpenHashMap chunk2idx = new Long2IntOpenHashMap(INIT_MAX_CHUNK_COUNT);
    private long[] idx2chunk = new long[INIT_MAX_CHUNK_COUNT];
    private int[] visiblePositions = new int[INIT_MAX_CHUNK_COUNT*2];
    private int[] pendingVisiblePositions = new int[INIT_MAX_CHUNK_COUNT*2];
    private int visibleSectionCount;
    private int pendingVisibleSectionCount;
    private Object pendingVisibleRenderLists;
    private boolean hasPendingVisibleSections;
    private final LongOpenHashSet pendingVisibleSet = new LongOpenHashSet(INIT_MAX_CHUNK_COUNT);
    private GlBuffer boundPositionBuffer;
    private boolean visibleListFailureLogged;
    private final Shader rasterShader;
    private final RenderProperties properties;
    private final Matrix4f cameraRelativeMvp = new Matrix4f();

    private final LongOpenHashSet addQueue = new LongOpenHashSet();
    private final LongOpenHashSet remQueue = new LongOpenHashSet();

    private final AbstractRenderPipeline pipeline;
    public ChunkBoundRenderer(AbstractRenderPipeline pipeline) {
        this.chunk2idx.defaultReturnValue(-1);
        this.properties = pipeline.properties;

        String vert = ShaderLoader.parse("voxy:chunkoutline/outline.vsh");
        String taa = pipeline.taaFunction("getTAA");
        if (taa != null) {
            this.pipeline = pipeline;
            vert = vert+"\n\n\n"+taa;
        } else {
            this.pipeline = null;
        }

        try {
            this.rasterShader = Shader.makeAuto()
                    .addSource(ShaderType.VERTEX, vert)
                    .defineIf("TAA", taa != null)
                    .add(ShaderType.FRAGMENT, "voxy:chunkoutline/outline.fsh")
                    .apply(this.properties::apply)
                    .compile()
                    .ubo(0, this.uniformBuffer)
                    .ssbo(1, this.chunkPosBuffer);
        } catch (Throwable e) {
            //Never handed out so free() wont be called, release the buffers created by the field initializers
            this.uniformBuffer.free();
            this.chunkPosBuffer.free();
            this.visiblePosBuffer.free();
            throw e;
        }
        this.boundPositionBuffer = this.chunkPosBuffer;
        active = this;
    }

    public long[] snapshotSections() {
        LongOpenHashSet all = new LongOpenHashSet(this.chunk2idx.keySet());
        all.addAll(this.addQueue);
        all.removeAll(this.remQueue);
        return all.toLongArray();
    }

    //The renderer whose visible set MixinRenderSectionManager consults (render thread)
    private static volatile ChunkBoundRenderer active;
    private long visibleSetNanos;

    /**
     * Whether a rebuild of this vanilla section can change the LOD image (its depth masks LODs): only sections in
     * Sodium's current visible set can. Unknown (no fresh visible set) counts as visible.
     */
    public static boolean isVisibleSection(int x, int y, int z) {
        var renderer = active;
        if (renderer == null || System.nanoTime() - renderer.visibleSetNanos > 100_000_000L) {
            return true;
        }
        long key = sectionKey(x, y, z);
        return renderer.pendingVisibleSet.contains(key);
    }

    //Key used for a vanilla section, shared with MixinRenderSectionManager so seeded and tracked positions match
    public static long sectionKey(int x, int y, int z) {
        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (x+512)>>10;
            x-=sector<<10;
            y+=16+(256-32-sector*30);
        }
        return SectionPos.asLong(x, y, z);
    }

    //Adds every section Sodium has already built. A freshly created bound renderer only hears about sections
    // built after it exists, so without this, sections built earlier are missing until rebuilt and their later
    // removals arrive for positions that were never added.
    public void seedFromSodium() {
        var sodium = SodiumWorldRenderer.instanceNullable();
        if (sodium == null) return;
        var manager = ((AccessorSodiumWorldRenderer)(Object)sodium).getRenderSectionManager();
        if (manager == null) return;
        for (RenderSection section : ((AccessorRenderSectionManager)manager).voxy$getSectionByPosition().values()) {
            if (section.isDisposed() || section.getFlags() == 0) continue;
            this.addSection(sectionKey(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
        }
    }

    public void addSection(long pos) {
        if (!this.remQueue.remove(pos)) {
            this.addQueue.add(pos);
        }
    }

    public void removeSection(long pos) {
        if (!this.addQueue.remove(pos)) {
            this.remQueue.add(pos);
        }
    }

    //Bind and render, changing as little gl state as possible so that the caller may configure how it wants to render
    public void render(Viewport<?> viewport) {
        this.update(viewport);
        this.raster(viewport);
        this.finishFrame();
    }

    private boolean frameUsesVisibleSections;

    /** CPU side of a frame: applies removals and picks up Embeddium's visible set (feeds the change stamp). */
    public void update(Viewport<?> viewport) {
        if (!this.remQueue.isEmpty()) {
            boolean wasEmpty = this.chunk2idx.isEmpty();
            this.missingRemovals = 0;
            this.remQueue.forEach(this::_remPos);//TODO: REPLACE WITH SCATTER COMPUTE
            this.remQueue.clear();
            if (this.missingRemovals != 0) {
                Logger.warn("Chunk bound removals for " + this.missingRemovals + " sections not in map");
            }
            if (this.chunk2idx.isEmpty()&&!wasEmpty) {//When going from stuff to nothing need to clear the depth buffer
                viewport.depthBoundingBuffer.clear(this.properties.inverseClearDepth());
            }
        }

        this.frameUsesVisibleSections = this.refreshVisibleSections();
    }

    /** GPU side: rasterises the vanilla section boxes into the chunk-bound depth (only quads.frag reads it). */
    public void raster(Viewport<?> viewport) {
        boolean useVisibleSections = this.frameUsesVisibleSections;
        int count = useVisibleSections ? this.visibleSectionCount : this.chunk2idx.size();
        if (count == 0) {
            viewport.depthBoundingBuffer.clear(this.properties.inverseClearDepth());
            return;
        }

        viewport.depthBoundingBuffer.clear(this.properties.inverseClearDepth());

        long ptr = UploadStream.INSTANCE.upload(this.uniformBuffer, 0, 128);
        long matPtr = ptr; ptr += 4*4*4;

        final float renderDistance = Minecraft.getInstance().options.getEffectiveRenderDistance()*16;//In blocks

        {//This is recomputed to be in chunk section space not worldsection

            //Camera block pos
            int bx = (int)Math.floor(viewport.cameraX);
            int by = (int)Math.floor(viewport.cameraY);
            int bz = (int)Math.floor(viewport.cameraZ);
            MemoryUtil.memPutInt(ptr, bx); ptr += 4;
            MemoryUtil.memPutInt(ptr, by); ptr += 4;
            MemoryUtil.memPutInt(ptr, bz); ptr += 4;
            MemoryUtil.memPutInt(ptr, 0);  ptr += 4;

            float innerX = (float) (viewport.cameraX - bx);
            float innerY = (float) (viewport.cameraY - by);
            float innerZ = (float) (viewport.cameraZ - bz);
            MemoryUtil.memPutFloat(ptr, innerX); ptr += 4;
            MemoryUtil.memPutFloat(ptr, innerY); ptr += 4;
            MemoryUtil.memPutFloat(ptr, innerZ); ptr += 4;

            this.cameraRelativeMvp.set(viewport.MVP)
                    .translate(-innerX, -innerY, -innerZ)
                    .getToAddress(matPtr);
            MemoryUtil.memPutFloat(ptr, renderDistance); ptr += 4;
        }
        UploadStream.INSTANCE.commit();


        {
            //need to reverse the winding order since we want the back faces of the AABB, not the front

            glFrontFace(GL_CW);//Reverse winding order

            //"reverse depth buffer" it goes from 0->1 where 1 is far away
            glEnable(GL_CULL_FACE);
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(this.properties.furtherDepthCompare());
        }

        glBindVertexArray(GlVertexArray.STATIC_VAO);
        viewport.depthBoundingBuffer.bind();
        GlBuffer positionBuffer = useVisibleSections ? this.visiblePosBuffer : this.chunkPosBuffer;
        if (this.boundPositionBuffer != positionBuffer) {
            ((AutoBindingShader)this.rasterShader).ssbo(1, positionBuffer);
            this.boundPositionBuffer = positionBuffer;
        }
        this.rasterShader.bind();
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE_BB_BYTE.id());
        if (this.pipeline != null) this.pipeline.bindUniforms();//shader TAA

        //Batch the draws into groups of size 32
        if (count >= 32) {
            glDrawElementsInstanced(GL_TRIANGLES, 6 * 2 * 3 * 32, GL_UNSIGNED_BYTE, 0, count/32);
        }
        if (count%32 != 0) {
            glDrawElementsInstancedBaseInstance(GL_TRIANGLES, 6 * 2 * 3 * (count%32), GL_UNSIGNED_BYTE, 0, 1, (count/32)*32);
        }

        {
            glFrontFace(GL_CCW);//Restore winding order

            glDepthFunc(this.properties.closerEqualDepthCompare());

            //TODO: check this is correct
            glEnable(GL_CULL_FACE);
            glEnable(GL_DEPTH_TEST);
        }
    }

    /** Sections added this frame join the next frame's boxes (after the stamp for this frame was taken). */
    public void finishFrame() {
        this.flushAddQueue();
    }

    private boolean refreshVisibleSections() {
        try {
            var sodium = SodiumWorldRenderer.instanceNullable();
            if (sodium == null) return false;
            var manager = ((AccessorSodiumWorldRenderer)(Object)sodium).getRenderSectionManager();
            if (manager == null) return false;
            var renderLists = manager.getRenderLists();

            // Embeddium publishes its visibility graph before every terrain pass has
            // completed. Activating that graph immediately can remove LOD one frame
            // before vanilla terrain (especially translucent water) reaches the
            // framebuffer. Commit the graph observed on the previous render instead.
            // This is a one-frame hand-off barrier, not a timed scan: unchanged graphs
            // have no traversal or upload cost.
            if (this.hasPendingVisibleSections) {
                //Sodium hands out a new render list whenever any section is rebuilt; the same visible set needs no
                // upload and must not bump the change stamp (that defeated culling and image reuse next to farms)
                int ints = this.pendingVisibleSectionCount << 1;
                boolean same = this.pendingVisibleSectionCount == this.visibleSectionCount
                        && java.util.Arrays.equals(this.visiblePositions, 0, ints, this.pendingVisiblePositions, 0, ints);
                int[] swap = this.visiblePositions;
                this.visiblePositions = this.pendingVisiblePositions;
                this.pendingVisiblePositions = swap;
                this.visibleSectionCount = this.pendingVisibleSectionCount;
                if (!same) {
                    this.uploadVisibleSections();
                }
                this.hasPendingVisibleSections = false;
            }
            this.visibleSetNanos = System.nanoTime();

            if (renderLists == this.pendingVisibleRenderLists) {
                return true;
            }
            this.pendingVisibleRenderLists = renderLists;
            this.pendingVisibleSectionCount = 0;
            this.pendingVisibleSet.clear();

            var lists = renderLists.iterator();
            while (lists.hasNext()) {
                var list = lists.next();
                var sections = list.sectionsWithGeometryIterator(false);
                if (sections == null) continue;
                var region = list.getRegion();
                int baseX = region.getChunkX();
                int baseY = region.getChunkY();
                int baseZ = region.getChunkZ();
                while (sections.hasNext()) {
                    int localIndex = sections.nextByteAsInt();
                    this.ensurePendingVisibleCapacity(this.pendingVisibleSectionCount + 1);
                    //Same key as chunk2idx (includes the Mine in Abyss remap)
                    long pos = sectionKey(
                            baseX + LocalSectionIndex.unpackX(localIndex),
                            baseY + LocalSectionIndex.unpackY(localIndex),
                            baseZ + LocalSectionIndex.unpackZ(localIndex));
                    this.pendingVisibleSet.add(pos);
                    int outputIndex = this.pendingVisibleSectionCount++ << 1;
                    this.pendingVisiblePositions[outputIndex] = (int)pos;
                    this.pendingVisiblePositions[outputIndex + 1] = (int)(pos >>> 32);
                }
            }
            this.retainCurrentlyVisibleSections();
            this.hasPendingVisibleSections = true;
            return true;
        } catch (Throwable failure) {
            if (!this.visibleListFailureLogged) {
                this.visibleListFailureLogged = true;
                Logger.warn("Unable to use Embeddium visible-section bounds; using built-section bounds instead: " + failure);
            }
            this.pendingVisibleRenderLists = null;
            this.hasPendingVisibleSections = false;
            return false;
        }
    }

    private void retainCurrentlyVisibleSections() {
        int retained = 0;
        for (int index = 0; index < this.visibleSectionCount; index++) {
            int inputIndex = index << 1;
            long pos = ((long)this.visiblePositions[inputIndex + 1] << 32)
                    | (this.visiblePositions[inputIndex] & 0xFFFFFFFFL);
            if (!this.pendingVisibleSet.contains(pos)) continue;

            int outputIndex = retained++ << 1;
            this.visiblePositions[outputIndex] = this.visiblePositions[inputIndex];
            this.visiblePositions[outputIndex + 1] = this.visiblePositions[inputIndex + 1];
        }
        if (retained != this.visibleSectionCount) {
            this.visibleSectionCount = retained;
            this.uploadVisibleSections();
        }
    }

    private void ensurePendingVisibleCapacity(int sectionCount) {
        int requiredInts = sectionCount << 1;
        if (requiredInts <= this.pendingVisiblePositions.length) return;
        int newLength = Math.max(requiredInts, this.pendingVisiblePositions.length + (this.pendingVisiblePositions.length >> 1));
        int[] replacement = new int[newLength];
        System.arraycopy(this.pendingVisiblePositions, 0, replacement, 0, this.pendingVisibleSectionCount << 1);
        this.pendingVisiblePositions = replacement;
    }

    //Bumped whenever the set of vanilla sections masking LODs changes (vanilla terrain loaded/unloaded/rebuilt)
    private int changeStamp;

    public int getChangeStamp() {
        return this.changeStamp;
    }

    private void uploadVisibleSections() {
        this.changeStamp++;
        long requiredBytes = this.visibleSectionCount * 8L;
        if (requiredBytes > this.visiblePosBuffer.size()) {
            UploadStream.INSTANCE.commit();
            long newSize = Math.max(requiredBytes, (long)(requiredBytes * 1.25));
            Logger.info("Resizing visible position buffer to: " + (newSize / 8L) + " sections");
            var old = this.visiblePosBuffer;
            this.visiblePosBuffer = new GlBuffer(newSize);
            if (this.boundPositionBuffer == old) {
                ((AutoBindingShader)this.rasterShader).ssbo(1, this.visiblePosBuffer);
                this.boundPositionBuffer = this.visiblePosBuffer;
            }
            old.free();
        }
        if (requiredBytes == 0) return;

        long ptr = UploadStream.INSTANCE.upload(this.visiblePosBuffer, 0, requiredBytes);
        int intCount = this.visibleSectionCount << 1;
        for (int index = 0; index < intCount; index++) {
            MemoryUtil.memPutInt(ptr + index * 4L, this.visiblePositions[index]);
        }
        UploadStream.INSTANCE.commit();
    }

    private void flushAddQueue() {
        if (!this.addQueue.isEmpty()) {
            this.addQueue.forEach(this::_addPos);
            this.addQueue.clear();
            UploadStream.INSTANCE.commit();
        }
    }

    private int missingRemovals;

    private void _remPos(long pos) {
        this.changeStamp++;
        int idx = this.chunk2idx.remove(pos);
        if (idx == -1) {
            this.missingRemovals++;
            return;
        }
        if (idx == this.chunk2idx.size()) {
            //Dont need to do anything as heap is already compact
            return;
        }
        if (this.idx2chunk[idx] != pos) {
            throw new IllegalStateException();
        }

        //Move last entry on heap to this index
        long ePos = this.idx2chunk[this.chunk2idx.size()];// since is already removed size is correct end idx
        if (this.chunk2idx.put(ePos, idx) == -1) {
            throw new IllegalStateException();
        }
        this.idx2chunk[idx] = ePos;

        //Put the end pos into the new idx
        this.put(idx, ePos);
    }

    private void _addPos(long pos) {
        this.changeStamp++;
        if (this.chunk2idx.containsKey(pos)) {
            Logger.warn("Chunk already in map: " + pos);
            return;
        }
        this.ensureSize1();//Resize if needed

        int idx = this.chunk2idx.size();
        this.chunk2idx.put(pos, idx);
        this.idx2chunk[idx] = pos;

        this.put(idx, pos);
    }

    private void ensureSize1() {
        if (this.chunk2idx.size() < this.idx2chunk.length) return;
        //Commit any copies, ensures is synced to new buffer
        UploadStream.INSTANCE.commit();

        int size = (int) (this.idx2chunk.length*1.5);
        Logger.info("Resizing chunk position buffer to: " + size);
        //Need to resize
        var old = this.chunkPosBuffer;
        this.chunkPosBuffer = new GlBuffer(size * 8L);
        glCopyNamedBufferSubData(old.id, this.chunkPosBuffer.id, 0, 0, old.size());
        var old2 = this.idx2chunk;
        this.idx2chunk = new long[size];
        System.arraycopy(old2, 0, this.idx2chunk, 0, old2.length);
        //Replace the old buffer with the new one, but only if the shader is sourcing from it, when the visible list is
        // bound it must stay bound (render() rebinds the chunk buffer itself when it switches back to it)
        if (this.boundPositionBuffer == old) {
            ((AutoBindingShader)this.rasterShader).ssbo(1, this.chunkPosBuffer);
            this.boundPositionBuffer = this.chunkPosBuffer;
        }
        old.free();
    }

    private void put(int idx, long pos) {
        long ptr2 = UploadStream.INSTANCE.upload(this.chunkPosBuffer, 8L*idx, 8);
        //Need to do it in 2 parts because ivec2 is 2 parts
        MemoryUtil.memPutInt(ptr2, (int)(pos&0xFFFFFFFFL)); ptr2 += 4;
        MemoryUtil.memPutInt(ptr2, (int)((pos>>>32)&0xFFFFFFFFL));
    }

    public void reset() {
        //Queued events belong to the previous Sodium section manager; the new one re-adds every section it builds
        this.addQueue.clear();
        this.remQueue.clear();
        this.chunk2idx.clear();
        this.visibleSectionCount = 0;
        this.pendingVisibleSectionCount = 0;
        this.pendingVisibleRenderLists = null;
        this.hasPendingVisibleSections = false;
        this.pendingVisibleSet.clear();
        this.visibleSetNanos = 0;//unknown until the next refresh
    }

    public void free() {
        if (active == this) active = null;
        this.rasterShader.free();
        this.uniformBuffer.free();
        this.chunkPosBuffer.free();
        this.visiblePosBuffer.free();
    }
}
