package me.cortex.voxy.client.distantgen;

/**
 * Walks chunk positions ring by ring outward from a centre, limited to a circle and the world border,
 * so the nearest LODs are generated first.
 */
final class SpiralPass {
    final int centerX;
    final int centerZ;
    final int radius;
    private final long radiusSq;
    // Inclusive chunk range fully inside the world border (same test as WorldBorder.isWithinBounds(ChunkPos))
    private final int minChunkX, maxChunkX, minChunkZ, maxChunkZ;
    /** Positions in the circle and inside the border. */
    final long total;

    private int ring;
    private int index;
    private boolean finished;
    private int currentX, currentZ;
    private boolean hasCurrent;

    /** Border bounds are in blocks, as WorldBorder.getMinX() etc. return them. */
    SpiralPass(int centerX, int centerZ, int radius, double borderMinX, double borderMinZ, double borderMaxX, double borderMaxZ) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.radius = radius;
        this.radiusSq = (long) radius * radius;
        this.minChunkX = (int) Math.ceil(borderMinX / 16.0);
        this.minChunkZ = (int) Math.ceil(borderMinZ / 16.0);
        this.maxChunkX = (int) Math.ceil((borderMaxX - 15.0) / 16.0) - 1;
        this.maxChunkZ = (int) Math.ceil((borderMaxZ - 15.0) / 16.0) - 1;
        this.total = this.countTotal();
    }

    private long countTotal() {
        long total = 0;
        for (int dx = -this.radius; dx <= this.radius; dx++) {
            int x = this.centerX + dx;
            if (x < this.minChunkX || x > this.maxChunkX) continue;
            int half = this.halfWidth(dx);
            int zLow = Math.max(this.centerZ - half, this.minChunkZ);
            int zHigh = Math.min(this.centerZ + half, this.maxChunkZ);
            if (zHigh >= zLow) total += zHigh - zLow + 1;
        }
        return total;
    }

    private int halfWidth(int dx) {
        long rem = this.radiusSq - (long) dx * dx;
        int half = (int) Math.sqrt((double) rem);
        while ((long) (half + 1) * (half + 1) <= rem) half++;
        while ((long) half * half > rem) half--;
        return half;
    }

    boolean isFinished() {
        return this.finished;
    }

    int currentX() {
        return this.currentX;
    }

    int currentZ() {
        return this.currentZ;
    }

    /**
     * Moves to the next valid position if there is no current one. Skipped (invalid) positions count
     * against {@code budget}; returns false when the budget ran out or the pass finished.
     */
    boolean peek(int[] budget) {
        if (this.hasCurrent) return true;
        while (!this.finished) {
            if (budget[0]-- <= 0) return false;
            int r = this.ring;
            if (r > this.radius || this.ringOutsideBorder(r)) {
                this.finished = true;
                return false;
            }
            int x, z;
            if (r == 0) {
                x = 0;
                z = 0;
            } else {
                int side = this.index / (2 * r);
                int offset = this.index % (2 * r);
                switch (side) {
                    case 0 -> { x = -r + offset; z = -r; }
                    case 1 -> { x = r; z = -r + offset; }
                    case 2 -> { x = r - offset; z = r; }
                    default -> { x = -r; z = r - offset; }
                }
            }
            this.index++;
            if (this.index >= Math.max(1, 8 * r)) {
                this.ring++;
                this.index = 0;
            }
            if ((long) x * x + (long) z * z > this.radiusSq) continue;
            int cx = this.centerX + x;
            int cz = this.centerZ + z;
            if (cx < this.minChunkX || cx > this.maxChunkX || cz < this.minChunkZ || cz > this.maxChunkZ) continue;
            this.currentX = cx;
            this.currentZ = cz;
            this.hasCurrent = true;
            return true;
        }
        return false;
    }

    void advance() {
        this.hasCurrent = false;
    }

    /** Once a whole ring lies outside the border every later ring does too. */
    private boolean ringOutsideBorder(int r) {
        return this.centerX - r < this.minChunkX && this.centerX + r > this.maxChunkX
                && this.centerZ - r < this.minChunkZ && this.centerZ + r > this.maxChunkZ;
    }
}
