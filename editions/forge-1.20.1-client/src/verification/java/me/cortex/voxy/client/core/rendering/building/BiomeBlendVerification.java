package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.model.BiomeBlendPalette;

import java.util.Random;

/** verifyBiomeBlend (1.48.0, M13): the summed-area blend gives exactly what adding up every window gave. */
public class BiomeBlendVerification {
    public static void main(String[] args) {
        var random = new Random(1480);
        var window = new BiomeBlendWindow();
        long blended = 0, skipped = 0;
        for (int layer = 0; layer < 3000; layer++) {
            int radius = 1 + random.nextInt(7), side = radius * 2 + 1, extent = 32 + 2 * radius;
            int biomes = 1 + random.nextInt(random.nextBoolean() ? 3 : 512), models = 1 + random.nextInt(9);
            //Biome ids up to 511; now and then white (-1: unknown) colours
            int[] rows = new int[models];
            int[] colours = new int[models * 512];
            for (int m = 0; m < models; m++) rows[m] = m * 512;
            boolean extremes = layer % 5 == 0;
            for (int i = 0; i < colours.length; i++) {
                colours[i] = random.nextInt(layer % 3 == 0 ? 60 : 100000) == 0 ? -1
                        : 0xFF000000 | (extremes ? 0xFFFFFF - random.nextInt(2) : random.nextInt(1 << 24));
            }
            var snapshot = new BiomeBlendPalette.Snapshot(colours, rows, layer % 7 == 0 ? 300 : 512);
            int patch = 1 + random.nextInt(12), base = random.nextInt(512);
            int[] patches = new int[64 * 64];
            for (int i = 0; i < patches.length; i++) {
                patches[i] = random.nextInt(4) == 0 ? -1 : Math.min(511, (base + random.nextInt(biomes)) & 511);
            }
            for (int z = 0; z < extent; z++) {
                for (int x = 0; x < extent; x++) window.grid[x + z * extent] = patches[x / patch + z / patch * 64];
            }
            int[] grid = window.grid.clone();
            boolean mixedLayer = window.beginLayer(extent, side);
            for (int v = 0; v < 700; v++) {
                int x = random.nextInt(32), z = random.nextInt(32), model = random.nextInt(models);
                int center = random.nextInt(3) == 0 ? random.nextInt(512) : Math.max(0, grid[x + radius + (z + radius) * extent]);
                int expected = reference(snapshot, grid, extent, side, model, x, z, center);
                if (!mixedLayer) {
                    //The mesher skips these; the reference then only sees one biome (or the centre is another one)
                    skipped++;
                    continue;
                }
                int got = window.blend(snapshot, model, x, z, center);
                if (got != expected) {
                    System.out.println("FAILED: layer " + layer + " radius " + radius + " at " + x + "," + z + ": " + got + " instead of " + expected);
                    System.exit(1);
                }
                if (got != -1) blended++; else skipped++;
            }
        }
        if (blended < 100_000 || skipped < 100_000) {
            System.out.println("FAILED: too few cases (" + blended + " blended, " + skipped + " skipped)");
            System.exit(1);
        }
        System.out.println("OK: " + blended + " blended voxels identical, " + skipped + " with nothing to blend");
    }

    //RenderDataFactory's loop up to 1.47.8
    private static int reference(BiomeBlendPalette.Snapshot colours, int[] grid, int ext, int window, int modelId,
                                 int x, int z, int centerBiome) {
        boolean mixed = false, unavailable = false;
        int red = 0, green = 0, blue = 0, sampleCount = window * window;
        for (int dz = 0; dz < window && !unavailable; dz++) {
            int row = x + (z + dz) * ext;
            for (int dx = 0; dx < window; dx++) {
                int biome = grid[row + dx];
                if (biome < 0) biome = centerBiome;
                mixed |= biome != centerBiome;
                int colour = colours.colourOf(modelId, biome);
                if (colour == -1) { unavailable = true; break; }
                red += colour & 0xFF;
                green += (colour >>> 8) & 0xFF;
                blue += (colour >>> 16) & 0xFF;
            }
        }
        if (!mixed || unavailable) return -1;
        return red / sampleCount | (green / sampleCount) << 8 | (blue / sampleCount) << 16;
    }
}
