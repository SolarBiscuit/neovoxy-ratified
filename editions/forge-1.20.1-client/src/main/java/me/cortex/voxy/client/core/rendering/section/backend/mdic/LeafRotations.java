package me.cortex.voxy.client.core.rendering.section.backend.mdic;

import org.lwjgl.system.MemoryUtil;

/**
 * Rainbow's Foliage oak_leaves.json 32 (x, y, z) degree variants (other leaf types share them),
 * uploaded with the scene uniforms as std140 mat3 (Rz*Ry*Rx, columns padded to vec4). A dynamically
 * indexed const array in the vertex shader can spill to per-thread memory on some drivers.
 */
final class LeafRotations {
    static final int STD140_BYTES = 32 * 3 * 16;
    private static final int[][] DEGREES = { {-18, -24, 41}, {-1, 13, 43}, {13, 42, -5}, {-25, -34, -21}, {17, -45, -19}, {30, 41, 16}, {29, 17, 34}, {26, 32, 6}, {-23, 16, 19}, {-35, -31, 8}, {11, 45, -44}, {-8, 21, -9}, {-23, -4, 3}, {35, 16, 4}, {27, -17, 45}, {-17, 2, -23}, {29, 43, -29}, {-7, -17, 4}, {27, -22, 0}, {7, -23, -32}, {32, -32, -24}, {38, -29, 35}, {-19, -43, -8}, {-5, 23, 28}, {-15, 29, 41}, {35, 11, -10}, {-23, -25, 33}, {-20, 45, -45}, {-9, 18, 36}, {-37, -41, 37}, {42, 37, 31}, {-35, 30, -26} };
    private static final float[] COLUMNS = new float[32 * 12];

    static {
        for (int i = 0; i < 32; i++) {
            for (int c = 0; c < 3; c++) {
                float[] v = {c == 0 ? 1 : 0, c == 1 ? 1 : 0, c == 2 ? 1 : 0};
                rotate(v, DEGREES[i]);
                System.arraycopy(v, 0, COLUMNS, i * 12 + c * 4, 3);
            }
        }
    }

    //Same order as the shader's former applyPackLeafRotation: X, then Y, then Z
    private static void rotate(float[] p, int[] deg) {
        double cx = Math.cos(Math.toRadians(deg[0])), sx = Math.sin(Math.toRadians(deg[0]));
        double y = cx * p[1] - sx * p[2], z = sx * p[1] + cx * p[2];
        p[1] = (float) y; p[2] = (float) z;
        double cy = Math.cos(Math.toRadians(deg[1])), sy = Math.sin(Math.toRadians(deg[1]));
        double x = cy * p[0] + sy * p[2]; z = -sy * p[0] + cy * p[2];
        p[0] = (float) x; p[2] = (float) z;
        double cz = Math.cos(Math.toRadians(deg[2])), sz = Math.sin(Math.toRadians(deg[2]));
        x = cz * p[0] - sz * p[1]; y = sz * p[0] + cz * p[1];
        p[0] = (float) x; p[1] = (float) y;
    }

    static void write(long ptr) {
        for (int i = 0; i < COLUMNS.length; i++) {
            MemoryUtil.memPutFloat(ptr + i * 4L, COLUMNS[i]);
        }
    }

    private LeafRotations() {
    }
}
