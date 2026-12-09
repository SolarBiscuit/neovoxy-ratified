package me.cortex.voxy.client.diag;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Vanilla-to-LOD handoff diagnostics. Compares what the loaded vanilla world holds with what the LOD world data and the
 * LOD node tree hold for the same terrain, so every hole in the handoff can be attributed (LOD-LOD-HANDOFF-PLAN):
 * A coarse/eroded surface over a finer section, B stored light 0 under open sky, C/D node not resident or stuck.
 */
public final class HandoffDiagnostics {
    public static final int LEVELS = 5;

    private HandoffDiagnostics() {
    }

    // ---- probe -------------------------------------------------------------------------------------------------

    public static void probe(VoxyRenderSystem rs) {
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        HitResult hit = mc.player.pick(Math.max(64, mc.options.getEffectiveRenderDistance() * 16 + 32), 1.0f, false);
        if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK) {
            say("probe: no loaded block under the crosshair");
            return;
        }
        BlockPos pos = blockHit.getBlockPos();
        WorldEngine engine = rs.getEngine();
        List<String> lines = new ArrayList<>();
        BlockState state = mc.level.getBlockState(pos);
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        lines.add(String.format("probe %d %d %d: %s, vanilla light above sky %d block %d, camera distance %.1f (3D) %.1f (XZ)",
                pos.getX(), pos.getY(), pos.getZ(), shortName(state),
                mc.level.getBrightness(LightLayer.SKY, pos.above()), mc.level.getBrightness(LightLayer.BLOCK, pos.above()),
                cam.distanceTo(Vec3.atCenterOf(pos)), Math.hypot(cam.x - pos.getX() - 0.5, cam.z - pos.getZ() - 0.5)));
        LongArrayList keys = new LongArrayList();
        var sections = new SectionCache(engine);
        try {
            for (int lvl = 0; lvl < LEVELS; lvl++) {
                int vx = pos.getX() >> lvl, vy = pos.getY() >> lvl, vz = pos.getZ() >> lvl;
                long here = sections.voxel(lvl, vx, vy, vz);
                long above = sections.voxel(lvl, vx, vy + 1, vz);
                long key = WorldEngine.getWorldSectionId(lvl, vx >> 5, vy >> 5, vz >> 5);
                keys.add(key);
                keys.add(WorldEngine.getWorldSectionId(lvl, vx >> 5, (vy >> 5) + 1, vz >> 5));
                keys.add(WorldEngine.getWorldSectionId(lvl, vx >> 5, (vy >> 5) - 1, vz >> 5));
                lines.add(String.format("  L%d section %d %d %d local y %d: voxel %s, above %s (light sky %d block %d)%s",
                        lvl, vx >> 5, vy >> 5, vz >> 5, vy & 31,
                        describeVoxel(engine, here), describeVoxel(engine, above),
                        above == SectionCache.MISSING ? -1 : Mapper.getLightId(above) & 0xF,
                        above == SectionCache.MISSING ? -1 : (Mapper.getLightId(above) >> 4) & 0xF,
                        sections.exists(lvl, vx >> 5, vy >> 5, vz >> 5) ? "" : " [no LOD section]"));
            }
        } finally {
            sections.release();
        }
        nodeStates(rs, keys, states -> {
            for (int lvl = 0; lvl < LEVELS; lvl++) {
                lines.add(String.format("  L%d node: section %s, above %s, below %s", lvl,
                        states.getOrDefault(keys.getLong(lvl * 3), "?"),
                        states.getOrDefault(keys.getLong(lvl * 3 + 1), "?"),
                        states.getOrDefault(keys.getLong(lvl * 3 + 2), "?")));
            }
            Path file = DiagState.logDir().resolve("probe-" + DiagState.stamp() + ".txt");
            try {
                Files.write(file, lines, StandardCharsets.UTF_8);
            } catch (Exception e) {
                Logger.error("Could not write " + file, e);
            }
            for (String line : lines) say(line);
            say("probe written to " + file.getFileName());
        });
    }

    // ---- handoff scan ------------------------------------------------------------------------------------------

    private record Column(int x, int z, int y, String block, boolean water, boolean leaves, double dist, String band,
                          int vSky, int vBlock, boolean lod0Present, boolean lod0Match, int lodSky, int lodBlock,
                          char[] cell, char[] cellAbove, int[] localY, long[] surfaceKey, long[] belowKey, long[] aboveKey) {
    }

    /**
     * Sweeps every loaded column within the vanilla render distance. {@code onDone} runs on the render thread with the
     * summary path (or null) once the node states have come back from the node-manager thread.
     */
    public static void scan(VoxyRenderSystem rs, int step, String label, Consumer<Path> onDone) {
        var mc = Minecraft.getInstance();
        var level = mc.level;
        if (level == null || mc.player == null) return;
        step = Math.max(1, Math.min(16, step));
        WorldEngine engine = rs.getEngine();
        Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
        int rd = mc.options.getEffectiveRenderDistance() * 16;
        var config = VoxyConfig.CONFIG;
        // The handoff band as configured (also when the option is off), see LodBoundaryFade
        float fadeEnd = Math.max(16.0f, rd - config.lodBoundaryInset);
        float fadeStart = Math.max(16.0f, fadeEnd - config.lodBoundaryFadeLength);
        var activeBand = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances();

        List<Column> columns = new ArrayList<>();
        LongOpenHashSet keys = new LongOpenHashSet();
        var sections = new SectionCache(engine);
        long start = System.nanoTime();
        int px = (int) Math.floor(cam.x), pz = (int) Math.floor(cam.z);
        int reach = rd - 8;
        try {
            for (int z = pz - reach; z <= pz + reach; z += step) {
                for (int x = px - reach; x <= px + reach; x += step) {
                    if (!level.hasChunk(x >> 4, z >> 4)) continue;
                    int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                    if (y <= level.getMinBuildHeight()) continue;
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) continue;
                    double dist = me.cortex.voxy.client.core.rendering.LodBoundaryFade.metric(x + 0.5 - cam.x, y + 1.0 - cam.y, z + 0.5 - cam.z);//1.46.0: band metric
                    String band = dist < fadeStart ? "inside" : dist < fadeEnd ? "band" : "beyond";
                    long v0 = sections.voxel(0, x, y, z);
                    long a0 = sections.voxel(0, x, y + 1, z);
                    boolean present = v0 != SectionCache.MISSING;
                    boolean match = present && sameState(engine, v0, state);
                    int lodLight = a0 == SectionCache.MISSING ? -1 : Mapper.getLightId(a0);
                    char[] cell = new char[LEVELS];
                    char[] cellAbove = new char[LEVELS];
                    int[] localY = new int[LEVELS];
                    long[] surfaceKey = new long[LEVELS], belowKey = new long[LEVELS], aboveKey = new long[LEVELS];
                    for (int lvl = 0; lvl < LEVELS; lvl++) {
                        int vx = x >> lvl, vy = y >> lvl, vz = z >> lvl;
                        cell[lvl] = classify(sections.voxel(lvl, vx, vy, vz));
                        cellAbove[lvl] = classify(sections.voxel(lvl, vx, vy + 1, vz));
                        localY[lvl] = vy & 31;
                        surfaceKey[lvl] = WorldEngine.getWorldSectionId(lvl, vx >> 5, vy >> 5, vz >> 5);
                        belowKey[lvl] = WorldEngine.getWorldSectionId(lvl, vx >> 5, (vy >> 5) - 1, vz >> 5);
                        aboveKey[lvl] = WorldEngine.getWorldSectionId(lvl, vx >> 5, (vy >> 5) + 1, vz >> 5);
                        keys.add(surfaceKey[lvl]);
                        keys.add(belowKey[lvl]);
                        keys.add(aboveKey[lvl]);
                    }
                    columns.add(new Column(x, z, y, shortName(state), !state.getFluidState().isEmpty() && state.getFluidState().is(net.minecraft.tags.FluidTags.WATER),
                            state.is(BlockTags.LEAVES), dist, band,
                            level.getBrightness(LightLayer.SKY, pos.above()), level.getBrightness(LightLayer.BLOCK, pos.above()),
                            present, match, lodLight < 0 ? -1 : lodLight & 0xF, lodLight < 0 ? -1 : (lodLight >> 4) & 0xF,
                            cell, cellAbove, localY, surfaceKey, belowKey, aboveKey));
                }
            }
        } finally {
            sections.release();
        }
        double scanMs = (System.nanoTime() - start) / 1e6;
        final int finalStep = step;
        LongArrayList keyList = new LongArrayList(keys);
        nodeStates(rs, keyList, states -> onDone.accept(writeScan(label, finalStep, cam, rd, fadeStart, fadeEnd,
                activeBand.enabled(), scanMs, columns, states)));
    }

    private static Path writeScan(String label, int step, Vec3 cam, int rd, float fadeStart, float fadeEnd, boolean bandActive,
                                  double scanMs, List<Column> columns, Map<Long, String> states) {
        String stamp = DiagState.stamp();
        String safe = label == null || label.isEmpty() ? "" : "-" + label.replaceAll("[^A-Za-z0-9_.-]", "_");
        Path csv = DiagState.logDir().resolve("handoffscan-" + stamp + safe + ".csv");
        Path summary = DiagState.logDir().resolve("handoffscan-" + stamp + safe + "-summary.txt");
        // band -> counters
        Map<String, Map<String, Integer>> counts = new TreeMap<>();
        try (BufferedWriter w = Files.newBufferedWriter(csv, StandardCharsets.UTF_8)) {
            StringBuilder header = new StringBuilder("x,z,y,block,water,leaves,dist3d,band,vanillaSky,vanillaBlock,lod0Present,lod0Match,lodSkyAbove,lodBlockAbove");
            for (int l = 0; l < LEVELS; l++) {
                header.append(",L").append(l).append("cell,L").append(l).append("above,L").append(l).append("localY,L")
                        .append(l).append("node,L").append(l).append("nodeBelow,L").append(l).append("nodeAbove");
            }
            w.write(header.toString());
            w.newLine();
            for (Column c : columns) {
                StringBuilder row = new StringBuilder();
                row.append(c.x).append(',').append(c.z).append(',').append(c.y).append(',').append(c.block).append(',')
                        .append(c.water ? 1 : 0).append(',').append(c.leaves ? 1 : 0).append(',')
                        .append(String.format("%.1f", c.dist)).append(',').append(c.band).append(',')
                        .append(c.vSky).append(',').append(c.vBlock).append(',').append(c.lod0Present ? 1 : 0).append(',')
                        .append(c.lod0Match ? 1 : 0).append(',').append(c.lodSky).append(',').append(c.lodBlock);
                var bandCounts = counts.computeIfAbsent(c.band, k -> new TreeMap<>());
                inc(bandCounts, "columns");
                if (c.water) inc(bandCounts, "water");
                if (c.leaves) inc(bandCounts, "leaves");
                if (!c.lod0Present) inc(bandCounts, "lod0 missing section");
                else if (!c.lod0Match) inc(bandCounts, "lod0 block differs");
                if (!c.water && c.lod0Present && c.vSky >= 12 && c.lodSky == 0) inc(bandCounts, "B lod sky 0 under open sky");
                if (!c.water && c.lod0Present && c.lodSky >= 0 && c.vSky - c.lodSky >= 3) inc(bandCounts, "B lod sky >=3 below vanilla");
                for (int l = 0; l < LEVELS; l++) {
                    String node = states.getOrDefault(c.surfaceKey[l], "?");
                    String below = states.getOrDefault(c.belowKey[l], "?");
                    String above = states.getOrDefault(c.aboveKey[l], "?");
                    row.append(',').append(c.cell[l]).append(',').append(c.cellAbove[l]).append(',').append(c.localY[l])
                            .append(',').append(node).append(',').append(below).append(',').append(above);
                    if (!c.water) {
                        if (l > 0 && c.cell[0] == 'S' && c.cell[l] == 'A') inc(bandCounts, "A L" + l + " surface eroded to air");
                        if (l > 0 && c.cell[l] == 'C') inc(bandCounts, "A L" + l + " surface is a carrier");
                        if (c.localY[l] == 31) inc(bandCounts, "A L" + l + " surface at section top");
                        inc(bandCounts, "C L" + l + " node " + nodeClass(node));
                    }
                }
                w.write(row.toString());
                w.newLine();
            }
        } catch (Exception e) {
            Logger.error("Could not write " + csv, e);
            return null;
        }
        List<String> out = new ArrayList<>();
        out.add(String.format("handoffscan %s: %d columns (step %d, %.0f ms), camera %.1f %.1f %.1f, render distance %d,"
                        + " band %.0f-%.0f (%s), LOD distance falloff %d, hidden LOD coarsening %d, view %s",
                label, columns.size(), step, scanMs, cam.x, cam.y, cam.z, rd, fadeStart, fadeEnd,
                bandActive ? "active" : "not active", VoxyConfig.CONFIG.lodDistanceFalloff, VoxyConfig.CONFIG.hiddenLodCoarsening,
                DiagState.VIEW_NAMES[DiagState.view]));
        for (var e : counts.entrySet()) {
            out.add("[" + e.getKey() + "]");
            for (var c : e.getValue().entrySet()) out.add("  " + c.getKey() + ": " + c.getValue());
        }
        out.add("csv: " + csv.getFileName());
        try {
            Files.write(summary, out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.error("Could not write " + summary, e);
        }
        for (String line : out) Logger.info("[handoffscan] " + line);
        return summary;
    }

    /** "leaf:geo", "inner:nullgeo", "none", "req1"... without the child mask and in-flight flags. */
    private static String nodeClass(String node) {
        int first = node.indexOf(':');
        if (first < 0) return node;
        int second = node.indexOf(':', first + 1);
        return second < 0 ? node : node.substring(0, second);
    }

    private static void inc(Map<String, Integer> map, String key) {
        map.merge(key, 1, Integer::sum);
    }

    // ---- shared helpers ----------------------------------------------------------------------------------------

    /** Node states for {@code keys}, looked up on the node-manager thread; {@code then} runs on the render thread. */
    static void nodeStates(VoxyRenderSystem rs, LongArrayList keys, Consumer<Map<Long, String>> then) {
        var mc = Minecraft.getInstance();
        var nodes = rs.getNodeManager();
        boolean submitted = nodes != null && nodes.submitDiagnostic(manager -> {
            Map<Long, String> states = new java.util.HashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                long key = keys.getLong(i);
                states.put(key, manager.diagDescribe(key));
            }
            mc.execute(() -> then.accept(states));
        });
        if (!submitted) {
            then.accept(Map.of());
        }
    }

    private static char classify(long voxel) {
        if (voxel == SectionCache.MISSING) return '-';
        if (Mapper.isSurfaceCarrier(voxel)) return 'C';
        return Mapper.isAir(voxel) ? 'A' : 'S';
    }

    private static boolean sameState(WorldEngine engine, long voxel, BlockState state) {
        try {
            return engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(voxel)) == state;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String describeVoxel(WorldEngine engine, long voxel) {
        if (voxel == SectionCache.MISSING) return "missing";
        if (Mapper.isSurfaceCarrier(voxel)) return "carrier(" + safeState(engine, Mapper.getBlockId(Mapper.restoreSurfaceCarrier(voxel))) + ")";
        if (Mapper.isAir(voxel)) return "air";
        return safeState(engine, Mapper.getBlockId(voxel));
    }

    private static String safeState(WorldEngine engine, int blockId) {
        try {
            return shortName(engine.getMapper().getBlockStateFromBlockId(blockId));
        } catch (Throwable t) {
            return "#" + blockId;
        }
    }

    static String shortName(BlockState state) {
        String s = state.getBlock().builtInRegistryHolder().key().location().getPath();
        return s.replace(',', ';');
    }

    static void say(String message) {
        Logger.info("[voxy diag] " + message);
        var mc = Minecraft.getInstance();
        if (mc.gui != null) mc.gui.getChat().addMessage(Component.literal(message));
    }

    /** Acquired LOD sections for one diagnostic pass, released together at the end. */
    static final class SectionCache {
        static final long MISSING = Long.MIN_VALUE;
        private final WorldEngine engine;
        private final Long2ObjectOpenHashMap<WorldSection> held = new Long2ObjectOpenHashMap<>();
        private final LongOpenHashSet absent = new LongOpenHashSet();

        SectionCache(WorldEngine engine) {
            this.engine = engine;
        }

        boolean exists(int lvl, int sx, int sy, int sz) {
            return this.section(lvl, sx, sy, sz) != null;
        }

        private WorldSection section(int lvl, int sx, int sy, int sz) {
            long key = WorldEngine.getWorldSectionId(lvl, sx, sy, sz);
            WorldSection sec = this.held.get(key);
            if (sec != null || this.absent.contains(key)) return sec;
            sec = this.engine.acquireIfExists(lvl, sx, sy, sz);
            if (sec == null) {
                this.absent.add(key);
            } else {
                this.held.put(key, sec);
            }
            return sec;
        }

        /** Raw voxel at voxel coordinates of {@code lvl}, or MISSING when that LOD section does not exist. */
        long voxel(int lvl, int vx, int vy, int vz) {
            WorldSection sec = this.section(lvl, vx >> 5, vy >> 5, vz >> 5);
            if (sec == null) return MISSING;
            return sec._unsafeGetRawDataArray()[WorldSection.getIndex(vx & 31, vy & 31, vz & 31)];
        }

        void release() {
            for (WorldSection sec : this.held.values()) sec.release();
            this.held.clear();
        }
    }
}
