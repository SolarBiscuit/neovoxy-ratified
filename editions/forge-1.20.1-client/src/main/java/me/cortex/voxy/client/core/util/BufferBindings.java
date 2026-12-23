package me.cortex.voxy.client.core.util;

import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_BINDING_ARB;
import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL30C.glBindBufferBase;
import static org.lwjgl.opengl.GL30C.glBindBufferRange;
import static org.lwjgl.opengl.GL30C.glGetIntegeri;
import static org.lwjgl.opengl.GL31C.*;
import static org.lwjgl.opengl.GL32C.glGetInteger64i;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.*;

/**
 * Buffer bindings the LOD pass changes, put back after it (range included): SSBO 0-15 (own passes, Iris pack SSBO set,
 * bathymetry, translucent sort), UBO 0/1/7 and the indirect and parameter buffers. Leaving NeoVoxy's buffers there let a
 * shader pack or AMDium run its next pass against them.
 *
 * <p>1.48.0 (M1): vanilla and Embeddium use none of these, but every frame asked the driver for all 22 (each query waits
 * for a threaded driver). A binding is now read every frame only when a pack may own it or once anything was ever found
 * bound there; the others are checked one per frame, in turn, and are left unbound. A mod that starts using one is
 * noticed within 22 frames, and from then on everything is read. Reused arrays, render thread only.
 */
public final class BufferBindings {
    private static final int SSBOS = 16;
    private static final int[] UBOS = {0, 1, 7};
    private static final int INDEXED = SSBOS + UBOS.length;
    private static final int COUNT = INDEXED + 3;

    private final int[] buffer = new int[COUNT];
    private final long[] start = new long[INDEXED];
    private final long[] size = new long[INDEXED];
    private boolean foreign;//something was found bound: read all of them from now on
    private int next;

    /**
     * @param pack    an Iris pack is in use, which may have its storage buffers bound
     * @param glScope a Visus GL scope is open around the pass: it binds the pack's storage buffers again when it closes,
     *                so here they are only unbound
     */
    public void save(boolean pack, boolean glScope) {
        if (this.foreign) {
            this.saveRange(0, COUNT);
            return;
        }
        java.util.Arrays.fill(this.buffer, 0);
        if (pack && !glScope) {
            this.saveRange(0, SSBOS);
        }
        int slot = this.next;
        this.next = (slot + 1) % COUNT;
        if (slot >= SSBOS || !pack) {//a pack's own storage buffers are expected, not a sign of another mod
            this.saveRange(slot, slot + 1);
            if (this.buffer[slot] != 0) {
                this.foreign = true;
                this.saveRange(0, COUNT);
            }
        }
    }

    /** Reads every binding (renderer creation). */
    public void saveAll() {
        this.saveRange(0, COUNT);
    }

    private void saveRange(int from, int to) {
        for (int i = from; i < to; i++) {
            if (i >= INDEXED) {
                this.buffer[i] = glGetInteger(i == INDEXED ? GL_DRAW_INDIRECT_BUFFER_BINDING
                        : i == INDEXED + 1 ? GL_DISPATCH_INDIRECT_BUFFER_BINDING : GL_PARAMETER_BUFFER_BINDING_ARB);
                continue;
            }
            boolean ssbo = i < SSBOS;
            int index = ssbo ? i : UBOS[i - SSBOS];
            this.buffer[i] = glGetIntegeri(ssbo ? GL_SHADER_STORAGE_BUFFER_BINDING : GL_UNIFORM_BUFFER_BINDING, index);
            if (this.buffer[i] != 0) {//Range queries only matter for a bound buffer
                this.start[i] = glGetInteger64i(ssbo ? GL_SHADER_STORAGE_BUFFER_START : GL_UNIFORM_BUFFER_START, index);
                this.size[i] = glGetInteger64i(ssbo ? GL_SHADER_STORAGE_BUFFER_SIZE : GL_UNIFORM_BUFFER_SIZE, index);
            }
        }
    }

    public void restore() {
        for (int i = 0; i < INDEXED; i++) {
            int target = i < SSBOS ? GL_SHADER_STORAGE_BUFFER : GL_UNIFORM_BUFFER;
            int index = i < SSBOS ? i : UBOS[i - SSBOS];
            if (this.buffer[i] != 0 && this.size[i] > 0) {
                glBindBufferRange(target, index, this.buffer[i], this.start[i], this.size[i]);
            } else {
                glBindBufferBase(target, index, this.buffer[i]);
            }
        }
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, this.buffer[INDEXED]);
        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, this.buffer[INDEXED + 1]);
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, this.buffer[INDEXED + 2]);
    }
}
