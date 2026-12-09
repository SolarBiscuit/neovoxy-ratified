package me.cortex.voxy.common.voxelization;

import net.minecraft.world.level.chunk.DataLayer;

/**
 * Light for one 16^3 section, decoded once into a flat array (1.45.1). {@link WorldConversionFactory#convert} reads
 * the array directly instead of making 4096 interface calls; voxel {@code i} of convert is DataLayer index
 * {@code y<<8 | z<<4 | x}, i.e. nibble {@code i} of each layer, so the decode is one linear pass over 2048 bytes.
 * The result is byte-identical to the per-voxel suppliers it replaces (min(15, value), absent or empty layer = 0).
 * Not thread-safe: use one instance per thread.
 */
public final class ArrayLightingSupplier implements ILightingSupplier {
    final byte[] light = new byte[4096];

    @Override
    public byte supply(int x, int y, int z) {
        return this.light[(y << 8) | (z << 4) | x];
    }

    /** Fills from the sky and block layers (either may be null); returns this. Never writes to the layers. */
    public ArrayLightingSupplier fill(DataLayer skyLayer, DataLayer blockLayer) {
        boolean sl = skyLayer != null && !skyLayer.isEmpty();
        boolean bl = blockLayer != null && !blockLayer.isEmpty();
        //A homogenous layer has no array (getData() would allocate one on it): use its value instead
        byte[] s = sl && !skyLayer.isDefinitelyHomogenous() ? skyLayer.getData() : null;
        byte[] b = bl && !blockLayer.isDefinitelyHomogenous() ? blockLayer.getData() : null;
        int sConst = sl && s == null ? Math.min(15, skyLayer.get(0, 0, 0)) : 0;
        int bConst = bl && b == null ? Math.min(15, blockLayer.get(0, 0, 0)) : 0;
        int sPair = sConst | (sConst << 4), bPair = bConst | (bConst << 4);
        byte[] out = this.light;
        for (int k = 0; k < 2048; k++) {
            int sv = s != null ? s[k] : sPair;
            int bv = b != null ? b[k] : bPair;
            out[k << 1] = (byte) ((sv & 0xF) | ((bv & 0xF) << 4));//Even voxel: low nibbles
            out[(k << 1) | 1] = (byte) (((sv >>> 4) & 0xF) | (bv & 0xF0));//Odd voxel: high nibbles
        }
        return this;
    }
}
