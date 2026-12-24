package me.cortex.voxy.client.compat.distant;

import me.cortex.voxy.common.util.AllocationArena;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL15C.*;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL43C.glMultiDrawElementsIndirect;
import static org.lwjgl.opengl.GL45C.*;

/**
 * 1.50.0 (M25): many small unrotated meshes in one vertex buffer, drawn with one call. Create kinetics had a vertex array,
 * a buffer, a matrix upload and a draw call each, for every shaft and cogwheel in view.
 * <p>
 * Each mesh is one indirect command, and its position reaches {@code distant_block.vert} as a per-instance attribute.
 * Render thread only.
 */
public final class DistantMeshBatch {
    //The per-mesh position in distant_block.vert
    static final int OFFSET_ATTRIBUTE = 5;
    private static final int QUAD_BYTES = DistantMesh.STRIDE * 4;
    private static final int COMMAND_BYTES = 5 * 4, OFFSET_BYTES = 3 * 4;
    private static final int INITIAL_QUADS = 4096;

    /** Where a mesh is in the buffer, in quads, and its bounds in its own space (culling). */
    public static final class Mesh {
        private final int at, quads;
        public final float minX, minY, minZ, maxX, maxY, maxZ;

        private Mesh(int at, int quads, float[] bounds) {
            this.at = at;
            this.quads = quads;
            this.minX = bounds[0]; this.minY = bounds[1]; this.minZ = bounds[2];
            this.maxX = bounds[3]; this.maxY = bounds[4]; this.maxZ = bounds[5];
        }
    }

    private final AllocationArena arena = new AllocationArena();
    private int vao, vertices, staging, stream;
    private int capacity;//Quads
    private ByteBuffer commands, offsets;
    private int count;

    /** Copies a mesh in; null when the bytes are not one. */
    public Mesh add(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length % QUAD_BYTES != 0) return null;
        int quads = bytes.length / QUAD_BYTES;
        DistantMesh.ensureIndices(quads);
        ByteBuffer data = MemoryUtil.memAlloc(bytes.length);
        try {
            data.put(bytes).flip();
            float[] bounds = DistantMesh.bounds(data, quads);
            int at = Math.toIntExact(this.arena.alloc(quads));
            this.ensureCapacity(Math.toIntExact(this.arena.getSize()), at);
            //Through a second buffer: the copy is ordered with the draws, writing the shared one directly could wait for them
            glNamedBufferData(this.staging, data, GL_STREAM_COPY);
            glCopyNamedBufferSubData(this.staging, this.vertices, 0, (long) at * QUAD_BYTES, bytes.length);
            return new Mesh(at, quads, bounds);
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    public void remove(Mesh mesh) {
        this.arena.free(mesh.at);
    }

    /** Queues a mesh for {@link #draw}, at a position relative to the camera. */
    public void queue(Mesh mesh, float x, float y, float z) {
        if (this.commands == null) {
            this.commands = MemoryUtil.memAlloc(256 * COMMAND_BYTES);
            this.offsets = MemoryUtil.memAlloc(256 * OFFSET_BYTES);
        } else if (this.commands.remaining() < COMMAND_BYTES) {
            this.commands = MemoryUtil.memRealloc(this.commands, this.commands.capacity() * 2);
            this.offsets = MemoryUtil.memRealloc(this.offsets, this.offsets.capacity() * 2);
        }
        //count, instanceCount, firstIndex, baseVertex, baseInstance (selects the offset)
        this.commands.putInt(mesh.quads * 6).putInt(1).putInt(0).putInt(mesh.at * 4).putInt(this.count++);
        this.offsets.putFloat(x).putFloat(y).putFloat(z);
    }

    /** Draws what was queued, with the bound program. Leaves a vertex array bound, like {@link DistantMesh#draw}. */
    public void draw() {
        if (this.count == 0) return;
        this.commands.flip();
        this.offsets.flip();
        int offsetsAt = this.commands.remaining();
        glNamedBufferData(this.stream, (long) offsetsAt + this.offsets.remaining(), GL_STREAM_DRAW);
        glNamedBufferSubData(this.stream, 0, this.commands);
        glNamedBufferSubData(this.stream, offsetsAt, this.offsets);
        glVertexArrayVertexBuffer(this.vao, 1, this.stream, offsetsAt, OFFSET_BYTES);
        glBindVertexArray(this.vao);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, this.stream);
        glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_INT, 0L, this.count, 0);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
        this.commands.clear();
        this.offsets.clear();
        this.count = 0;
    }

    /** Frees everything, every mesh with it. The batch can be used again. */
    public void clear() {
        this.arena.reset();
        this.count = 0;
        this.capacity = 0;
        if (this.commands != null) {
            MemoryUtil.memFree(this.commands);
            MemoryUtil.memFree(this.offsets);
            this.commands = this.offsets = null;
        }
        if (this.vao == 0) return;
        glDeleteVertexArrays(this.vao);
        glDeleteBuffers(this.vertices);
        glDeleteBuffers(this.staging);
        glDeleteBuffers(this.stream);
        this.vao = this.vertices = this.staging = this.stream = 0;
    }

    /** Room for {@code quads}, of which the first {@code used} are in use. */
    private void ensureCapacity(int quads, int used) {
        if (this.vao == 0) {
            this.staging = glCreateBuffers();
            this.stream = glCreateBuffers();
            this.vao = glCreateVertexArrays();
            DistantMesh.vertexFormat(this.vao);
            glEnableVertexArrayAttrib(this.vao, OFFSET_ATTRIBUTE);
            glVertexArrayAttribFormat(this.vao, OFFSET_ATTRIBUTE, 3, GL_FLOAT, false, 0);
            glVertexArrayAttribBinding(this.vao, OFFSET_ATTRIBUTE, 1);
            glVertexArrayBindingDivisor(this.vao, 1, 1);
        }
        if (quads <= this.capacity) return;
        int grown = Math.max(quads, Math.max(INITIAL_QUADS, (int) Math.min(Integer.MAX_VALUE / 4, this.capacity * 2L)));
        int larger = glCreateBuffers();
        glNamedBufferData(larger, (long) grown * QUAD_BYTES, GL_STATIC_DRAW);
        if (this.vertices != 0) {
            long copy = (long) Math.min(used, this.capacity) * QUAD_BYTES;
            if (copy != 0) glCopyNamedBufferSubData(this.vertices, larger, 0, 0, copy);
            glDeleteBuffers(this.vertices);
        }
        this.vertices = larger;
        this.capacity = grown;
        glVertexArrayVertexBuffer(this.vao, 0, larger, 0, DistantMesh.STRIDE);
    }
}
