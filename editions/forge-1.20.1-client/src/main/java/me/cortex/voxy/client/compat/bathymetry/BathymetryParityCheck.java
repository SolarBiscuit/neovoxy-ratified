package me.cortex.voxy.client.compat.bathymetry;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldSection;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;

import java.lang.reflect.Method;

/**
 * {@code /voxy debug bathymetry}: compares the depth-tint ramp Bathymetry gives vanilla water with the ramp the LOD
 * shader draws at the same corners, for every LOD level, around the player (loaded chunks only). Bathymetry's own
 * WaterDepthTint computes the vanilla side, so any difference is NeoVoxy's.
 */
public final class BathymetryParityCheck {
    private static final int LEVELS = 5;
    private static final int STEP = 4;
    private static final byte[] NO_GRID = new byte[0];

    private BathymetryParityCheck() {
    }

    public static void run(VoxyRenderSystem rs) {
        var mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null || mc.player == null) return;
        if (!BathymetryConfigBridge.isPresent()) {
            say("Bathymetry is not installed.");
            return;
        }
        var snap = BathymetryConfigBridge.snapshot();
        if (!snap.active()) {
            say("Bathymetry is disabled (mod_enabled / intensity / neutral tints).");
            return;
        }
        Method begin, ramp, end;
        try {
            Class<?> tint = Class.forName("me.zipestudio.bathymetry.water.WaterDepthTint");
            begin = tint.getMethod("beginBlock", Object.class, Level.class, BlockPos.class, FluidState.class);
            ramp = tint.getMethod("rampAtWorldVertex", float.class, float.class);
            end = tint.getMethod("endBlock");
        } catch (Throwable t) {
            say("Bathymetry's WaterDepthTint API was not found: " + t);
            return;
        }

        var engine = rs.getEngine();
        var factory = rs.getModelService().factory;
        @SuppressWarnings("unchecked")
        Long2ObjectOpenHashMap<byte[]>[] grids = new Long2ObjectOpenHashMap[LEVELS];
        for (int i = 0; i < LEVELS; i++) grids[i] = new Long2ObjectOpenHashMap<>();
        int[] count = new int[LEVELS];
        double[] sumAbs = new double[LEVELS];
        double[] sumSigned = new double[LEVELS];
        float[] max = new float[LEVELS];
        int[] maxX = new int[LEVELS], maxZ = new int[LEVELS];
        float[] maxVanilla = new float[LEVELS], maxLod = new float[LEVELS];

        // A fresh region object clears Bathymetry's per-thread column cache, then it reads blocks from the level
        Object region = new Object();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int radius = Math.max(16, Math.min(mc.options.getEffectiveRenderDistance() * 16 - 16, 128));
        int px = mc.player.getBlockX() & ~(STEP - 1);
        int pz = mc.player.getBlockZ() & ~(STEP - 1);
        long start = System.nanoTime();
        for (int cz = pz - radius; cz <= pz + radius; cz += STEP) {
            for (int cx = px - radius; cx <= px + radius; cx += STEP) {
                if (!level.hasChunk(cx >> 4, cz >> 4)) continue;
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, cx, cz) - 1;
                pos.set(cx, top, cz);
                FluidState fluid = level.getFluidState(pos);
                if (!fluid.is(FluidTags.WATER)) continue;
                float vanilla;
                try {
                    begin.invoke(null, region, level, pos.immutable(), fluid);
                    vanilla = (float) ramp.invoke(null, (float) cx, (float) cz);
                    end.invoke(null);
                } catch (Throwable t) {
                    say("Bathymetry ramp failed: " + t);
                    return;
                }
                for (int lvl = 0; lvl < LEVELS; lvl++) {
                    int shift = 5 + lvl;
                    int sx = cx >> shift, sy = top >> shift, sz = cz >> shift;
                    long key = me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(lvl, sx, sy, sz);
                    byte[] grid = grids[lvl].get(key);
                    if (grid == null) {
                        grid = NO_GRID;
                        WorldSection sec = engine.acquireIfExists(lvl, sx, sy, sz);
                        if (sec != null) {
                            try {
                                byte[] built = new LodWaterColumnSampler(factory, engine, sec, snap).buildThicknessGrid();
                                if (built != null) grid = built;
                            } finally {
                                sec.release();
                            }
                        }
                        grids[lvl].put(key, grid);
                    }
                    if (grid == NO_GRID) continue;//no LOD data (or no water) for this section
                    float scale = 1 << lvl;
                    float lod = LodWaterColumnSampler.rampAt(grid, (cx - ((long) sx << shift)) / scale,
                            (cz - ((long) sz << shift)) / scale, snap);
                    float err = lod - vanilla;
                    count[lvl]++;
                    sumAbs[lvl] += Math.abs(err);
                    sumSigned[lvl] += err;
                    if (Math.abs(err) > max[lvl]) {
                        max[lvl] = Math.abs(err);
                        maxX[lvl] = cx;
                        maxZ[lvl] = cz;
                        maxVanilla[lvl] = vanilla;
                        maxLod[lvl] = lod;
                    }
                }
            }
        }
        say(String.format("Bathymetry parity within %d blocks (every %d blocks, %.0f ms). Ramp 0 = no tint, 1 = full deep tint:",
                radius, STEP, (System.nanoTime() - start) / 1e6));
        for (int lvl = 0; lvl < LEVELS; lvl++) {
            if (count[lvl] == 0) {
                say("LOD " + lvl + ": no water corners with LOD data");
                continue;
            }
            say(String.format("LOD %d: %d corners, mean |err| %.3f, bias %+.3f, max %.3f at %d %d (vanilla %.2f, LOD %.2f)",
                    lvl, count[lvl], sumAbs[lvl] / count[lvl], sumSigned[lvl] / count[lvl], max[lvl],
                    maxX[lvl], maxZ[lvl], maxVanilla[lvl], maxLod[lvl]));
        }
    }

    private static void say(String message) {
        Logger.info("[bathymetry parity] " + message);
        var mc = Minecraft.getInstance();
        if (mc.gui != null) mc.gui.getChat().addMessage(Component.literal(message));
    }
}
