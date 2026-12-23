package me.cortex.voxy.client.compat.create;

import com.simibubi.create.AllPartialModels;
import com.simibubi.create.CreateClient;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackShape;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBlockShader;
import me.cortex.voxy.client.compat.distant.DistantCulling;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantTrackRenderer implements LodPipelineHooks.Renderer {
    public static final DistantTrackRenderer INSTANCE = new DistantTrackRenderer();
    private static final long RECHECK_MS = 5000;
    //Client tick time spent baking changed pieces (at least one per tick)
    private static final long BAKE_BUDGET_NANOS = 3_000_000L;
    //What is drawn, by piece (section key or curve)
    private Map<Object, Piece> pieces = new HashMap<>();
    private final List<MeshUnit> visible = new ArrayList<>();
    private final Matrix4f transform = new Matrix4f();
    //The network being baked: complete except for toBake. Replaces pieces in one go when done, so a half-baked network is
    // never shown and the replaced-track table always matches the meshes
    private Map<Object, Piece> nextPieces;
    private final ArrayDeque<Piece> toBake = new ArrayDeque<>();
    //Curve anchors read from the world while their chunk was loaded: a rebuild from afar keeps them
    private final Map<BlockPos, BlockState> anchors = new HashMap<>();
    private ResourceKey<Level> dimension;
    private long lastCheck;
    private long checksum;
    private final java.util.Set<BlockPos> replacementBlocks = new java.util.HashSet<>();

    private record MeshUnit(DistantMesh mesh, double x, double y, double z) {}
    private record Turn(TrackGraph graph, TrackEdge edge,
                        com.simibubi.create.content.trains.track.BezierConnection curve) {}
    private record Straight(TrackNode node, TrackNode other, TrackEdge edge) {}
    private record TrackBlockAt(BlockPos pos, BlockState state) {}
    private record CurveKey(BlockPos first, BlockPos second) {}

    /**
     * One mesh of the network, the straight tracks of a 16 block section or one curve, with everything it was baked from.
     * 1.47.0: a changed track rebakes only the pieces it touches; before, any change rebaked the whole network in one tick.
     */
    private static final class Piece {
        final Object key;
        final List<?> content;
        //Packed light per sampled position, null while its chunk is not loaded (the light is not known then)
        final int[] light;
        final com.simibubi.create.content.trains.track.BezierConnection curve;
        MeshUnit unit;

        Piece(Object key, List<?> content, int[] light, com.simibubi.create.content.trains.track.BezierConnection curve) {
            this.key = key;
            this.content = content;
            this.light = light;
            this.curve = curve;
        }

        boolean sameAs(Piece other) {
            return this.content.equals(other.content)
                    && (other.light == null || java.util.Arrays.equals(this.light, other.light));
        }
    }

    private DistantTrackRenderer() {}

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !VoxyConfig.CONFIG.isRenderingEnabled() || !VoxyConfig.CONFIG.distantTracks) {
            this.clear();
            return;
        }
        if (this.nextPieces != null) {
            try {
                this.bakePending(mc);
            } catch (Throwable t) {
                this.bakeFailed(mc, this.checksum, t);
                return;
            }
        }
        long now = System.currentTimeMillis();
        boolean changedDimension = !mc.level.dimension().equals(this.dimension);
        if (!changedDimension && now - this.lastCheck < RECHECK_MS) return;
        this.lastCheck = now;
        long next = 1;
        try {
            for (TrackGraph graph : CreateClient.RAILWAYS.trackNetworks.values()) {
                next = next * 31 + graph.getChecksum();
            }
        } catch (Throwable ignored) {
            return;
        }
        if (!changedDimension && next == this.checksum) return;
        if (changedDimension) this.clear();
        this.dimension = mc.level.dimension();
        this.lastCheck = now;
        this.checksum = next;
        try {
            this.rebuild(mc);
        } catch (Throwable t) {
            this.bakeFailed(mc, next, t);
        }
    }

    //Draws no tracks until the network changes; with the state reset to "never baked" it would fail again every tick
    private void bakeFailed(Minecraft mc, long failedChecksum, Throwable t) {
        this.clear();
        this.dimension = mc.level.dimension();
        this.checksum = failedChecksum;
        this.lastCheck = System.currentTimeMillis();
        Logger.error("Distant Create track bake failed", t);
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clear();
    }

    @Override
    public boolean prepare(Viewport<?> viewport) {
        this.visible.clear();
        var mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(this.dimension)
                || !VoxyConfig.CONFIG.distantTracks || this.pieces.isEmpty()) return false;
        double min = Math.max(16.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double minSq = min * min;
        double max = VoxyConfig.CONFIG.distantTrackMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantTrackMaxChunks * 16.0;
        double maxSq = max * max;
        for (Piece piece : this.pieces.values()) {
            MeshUnit unit = piece.unit;
            if (unit == null) continue;
            double dx = unit.x - viewport.cameraX;
            double dy = unit.y - viewport.cameraY;
            double dz = unit.z - viewport.cameraZ;
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance < minSq || distance > maxSq
                    || DistantCulling.meshOutside(viewport, unit.mesh, dx, dy, dz)) continue;
            this.visible.add(unit);
        }
        return !this.visible.isEmpty();
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.visible.isEmpty()) return;
        Matrix4f transform = this.transform;
        pipeline.setupAndBindOpaque(viewport);
        DistantBlockShader.get(pipeline).bind();
        DistantBlockShader.bindTextures();
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(true);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_EQUAL, 1, 0x1);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        for (MeshUnit unit : this.visible) {
            transform.set(viewport.MVP).translate((float) (unit.x - viewport.cameraX),
                    (float) (unit.y - viewport.cameraY), (float) (unit.z - viewport.cameraZ));
            DistantBlockShader.uploadTransform(transform);
            unit.mesh.draw();
        }
        this.visible.clear();
        glBindVertexArray(0);
        glUseProgram(0);
        glStencilFunc(GL_EQUAL, 1, me.cortex.voxy.client.core.AbstractRenderPipeline.STENCIL_DRAW_MASK);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
    }

    //Collects the network and queues the pieces that differ from what is already baked
    private void rebuild(Minecraft mc) {
        Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
        List<Turn> turns = new ArrayList<>();
        List<Straight> straights = new ArrayList<>();
        for (TrackGraph graph : new ArrayList<>(CreateClient.RAILWAYS.trackNetworks.values())) {
            for (TrackNodeLocation location : new ArrayList<>(graph.getNodes())) {
                if (!this.dimension.equals(location.getDimension())) continue;
                TrackNode node = graph.locateNode(location);
                if (node == null) continue;
                for (var connection : graph.getConnectionsFrom(node).entrySet()) {
                    TrackNode other = connection.getKey();
                    if (!this.dimension.equals(other.getLocation().getDimension())) continue;
                    TrackEdge edge = connection.getValue();
                    if (edge.isTurn()) {
                        var curve = edge.getTurn();
                        if (curve != null && curve.isPrimary()) turns.add(new Turn(graph, edge, curve));
                    } else if (node.getNetId() < other.getNetId()) {
                        straights.add(new Straight(node, other, edge));
                    }
                }
            }
        }
        for (Turn turn : turns) {
            putAnchor(mc, turn.curve.bePositions.getFirst(), blocks);
            putAnchor(mc, turn.curve.bePositions.getSecond(), blocks);
        }
        var excluded = new java.util.HashSet<BlockPos>();
        for (Turn turn : turns) collectCurveBlocks(turn, excluded);
        for (Straight straight : straights) collectStraight(straight, blocks, excluded);
        Map<Long, List<TrackBlockAt>> sections = new HashMap<>();
        for (var entry : blocks.entrySet()) {
            BlockPos pos = entry.getKey();
            long key = BlockPos.asLong(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
            sections.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new TrackBlockAt(pos, entry.getValue()));
        }
        Map<Object, Piece> next = new LinkedHashMap<>();
        for (var entry : sections.entrySet()) {
            List<TrackBlockAt> content = entry.getValue();
            content.sort(java.util.Comparator.comparingLong(block -> block.pos.asLong()));//The graph's own order varies
            int[] light = new int[content.size()];
            for (int i = 0; i < light.length && light != null; i++) {
                BlockPos pos = content.get(i).pos;
                if (!mc.level.isLoaded(pos)) light = null;
                else light[i] = LevelRenderer.getLightColor(mc.level, pos.above());
            }
            next.put(entry.getKey(), new Piece(entry.getKey(), content, light, null));
        }
        for (Turn turn : turns) {
            var curve = turn.curve;
            BlockPos first = curve.bePositions.getFirst(), second = curve.bePositions.getSecond();
            //The fields the baked segments and girders are computed from
            List<?> content = List.of(curve.starts.getFirst(), curve.starts.getSecond(), curve.axes.getFirst(),
                    curve.axes.getSecond(), curve.normals.getFirst(), curve.normals.getSecond(),
                    curve.getMaterial().id, curve.hasGirder);
            int[] light = mc.level.isLoaded(first) && mc.level.isLoaded(second) ? new int[]{
                    LevelRenderer.getLightColor(mc.level, first.above()),
                    LevelRenderer.getLightColor(mc.level, second.above())} : null;
            var key = new CurveKey(first, second);
            next.put(key, new Piece(key, content, light, curve));
        }
        //Pieces an interrupted bake already finished count as baked too
        Map<Object, Piece> interrupted = this.nextPieces;
        this.nextPieces = next;
        this.toBake.clear();
        for (var entry : next.entrySet()) {
            Piece wanted = entry.getValue();
            Piece baked = reusable(interrupted, wanted);
            if (baked == null) baked = reusable(this.pieces, wanted);
            if (baked != null) entry.setValue(baked);
            else this.toBake.add(wanted);
        }
        if (interrupted != null) this.freeUnused(interrupted);
        this.bakePending(mc);
    }

    private static Piece reusable(Map<Object, Piece> from, Piece wanted) {
        Piece baked = from == null ? null : from.get(wanted.key);
        //No unit: not baked yet, or its bake failed and is worth another try
        return baked != null && baked.unit != null && baked.sameAs(wanted) ? baked : null;
    }

    //Frees the meshes of from that neither the drawn nor the coming network uses
    private void freeUnused(Map<Object, Piece> from) {
        for (var entry : from.entrySet()) {
            Piece piece = entry.getValue();
            if (piece.unit == null || this.pieces.get(entry.getKey()) == piece
                    || this.nextPieces != null && this.nextPieces.get(entry.getKey()) == piece) continue;
            piece.unit.mesh.free();
            piece.unit = null;
        }
    }

    private void bakePending(Minecraft mc) {
        long deadline = System.nanoTime() + BAKE_BUDGET_NANOS;
        Piece piece;
        while ((piece = this.toBake.poll()) != null) {
            if (piece.curve != null) this.bakeTurn(mc, piece);
            else this.bakeSection(mc, piece);
            if (System.nanoTime() >= deadline) break;
        }
        if (!this.toBake.isEmpty()) return;
        Map<Object, Piece> old = this.pieces;
        this.pieces = this.nextPieces;
        this.nextPieces = null;
        this.visible.clear();
        this.freeUnused(old);
        this.replacementBlocks.clear();
        for (Piece shown : this.pieces.values()) {
            if (shown.unit == null || shown.curve != null) continue;
            for (Object entry : shown.content) this.replacementBlocks.add(((TrackBlockAt) entry).pos);
        }
        me.cortex.voxy.client.compat.distant.TrackLodReplacement.upload(this.replacementBlocks);
    }

    private void putAnchor(Minecraft mc, BlockPos pos, Map<BlockPos, BlockState> blocks) {
        BlockState state;
        if (mc.level.isLoaded(pos)) {
            state = mc.level.getBlockState(pos);
            if (state.getBlock() instanceof TrackBlock) this.anchors.put(pos, state);
            else this.anchors.remove(pos);
        } else {
            state = this.anchors.get(pos);
        }
        if (state != null && state.getBlock() instanceof TrackBlock) blocks.put(pos, state);
    }

    private static void collectCurveBlocks(Turn turn, java.util.Set<BlockPos> out) {
        double length = turn.edge.getLength();
        if (length < 0.5) return;
        double reach = Math.min(1.2, length / 2);
        for (double d = 0.4; d <= reach; d += 0.4) {
            out.add(BlockPos.containing(turn.edge.getPosition(turn.graph, d / length)));
            out.add(BlockPos.containing(turn.edge.getPosition(turn.graph, 1.0 - d / length)));
        }
    }

    private static void collectStraight(Straight straight, Map<BlockPos, BlockState> blocks,
                                        java.util.Set<BlockPos> excluded) {
        Vec3 from = straight.node.getLocation().getLocation();
        Vec3 to = straight.other.getLocation().getLocation();
        Vec3 diff = to.subtract(from);
        double length = diff.length();
        if (length < 0.05) return;
        BlockState state;
        try {
            state = straight.edge.getTrackMaterial().getBlock().defaultBlockState()
                    .setValue(TrackBlock.SHAPE, shape(diff));
        } catch (Throwable ignored) {
            return;
        }
        var visited = new LinkedHashSet<BlockPos>();
        int steps = Math.max(1, (int) Math.ceil(length / 0.4));
        for (int i = 0; i <= steps; i++) visited.add(BlockPos.containing(from.add(diff.scale((double) i / steps))));
        boolean placed = false;
        for (BlockPos pos : visited) {
            if (!excluded.contains(pos)) {
                blocks.putIfAbsent(pos, state);
                placed = true;
            }
        }
        if (!placed) for (BlockPos pos : visited) blocks.putIfAbsent(pos, state);
    }

    private static TrackShape shape(Vec3 diff) {
        if (Math.abs(diff.y) > 0.25) {
            Vec3 ascent = diff.y > 0 ? diff : diff.scale(-1);
            if (Math.abs(ascent.x) > Math.abs(ascent.z)) return ascent.x > 0 ? TrackShape.AE : TrackShape.AW;
            return ascent.z > 0 ? TrackShape.AS : TrackShape.AN;
        }
        double x = Math.abs(diff.x), z = Math.abs(diff.z);
        if (x < z * 0.1) return TrackShape.ZO;
        if (z < x * 0.1) return TrackShape.XO;
        return (diff.x > 0) == (diff.z > 0) ? TrackShape.PD : TrackShape.ND;
    }

    private void bakeSection(Minecraft mc, Piece piece) {
        long key = (Long) piece.key;
        int sx = BlockPos.getX(key) << 4, sy = BlockPos.getY(key) << 4, sz = BlockPos.getZ(key) << 4;
        var builder = new DistantMesh.Builder();
        try {
            for (int i = 0; i < piece.content.size(); i++) {
                TrackBlockAt entry = (TrackBlockAt) piece.content.get(i);
                int light = piece.light != null ? piece.light[i] : LevelRenderer.getLightColor(mc.level, entry.pos.above());
                builder.blockModelLit(entry.state, mc.getBlockRenderer().getBlockModel(entry.state), entry.pos,
                        entry.pos.getX() - sx, entry.pos.getY() - sy, entry.pos.getZ() - sz,
                        light & 0xFFFF, light >>> 16 & 0xFFFF);
            }
        } catch (Throwable t) {
            builder.discard();
            throw t;
        }
        DistantMesh mesh = builder.build();
        if (mesh != null) piece.unit = new MeshUnit(mesh, sx, sy, sz);
    }

    private void bakeTurn(Minecraft mc, Piece piece) {
        var curve = piece.curve;
        BlockPos anchor = curve.bePositions.getFirst();
        BlockPos far = curve.bePositions.getSecond();
        int lightA = piece.light != null ? piece.light[0] : LevelRenderer.getLightColor(mc.level, anchor.above());
        int lightB = piece.light != null ? piece.light[1] : LevelRenderer.getLightColor(mc.level, far.above());
        var builder = new DistantMesh.Builder();
        try {
            var segments = curve.getBakedSegments();
            var holder = curve.getMaterial().getModelHolder();
            for (int i = 1; i < segments.length; i++) {
                float t = (float) i / (segments.length - 1);
                int block = Math.round(net.minecraft.util.Mth.lerp(t, lightA & 0xFFFF, lightB & 0xFFFF));
                int sky = Math.round(net.minecraft.util.Mth.lerp(t, lightA >>> 16 & 0xFFFF, lightB >>> 16 & 0xFFFF));
                builder.transformedModel(holder.tie().get(), segments.tieTransform[i].pose(), block, sky);
                builder.transformedModel(holder.leftSegment().get(), segments.railTransforms[i].getFirst().pose(), block, sky);
                builder.transformedModel(holder.rightSegment().get(), segments.railTransforms[i].getSecond().pose(), block, sky);
            }
            if (curve.hasGirder) {
                var girders = curve.getBakedGirders();
                for (int i = 1; i < girders.length; i++) {
                    float t = (float) i / (girders.length - 1);
                    int block = Math.round(net.minecraft.util.Mth.lerp(t, lightA & 0xFFFF, lightB & 0xFFFF));
                    int sky = Math.round(net.minecraft.util.Mth.lerp(t, lightA >>> 16 & 0xFFFF, lightB >>> 16 & 0xFFFF));
                    for (boolean first : new boolean[]{true, false}) {
                        builder.transformedModel(AllPartialModels.GIRDER_SEGMENT_MIDDLE.get(), girders.beams[i].get(first).pose(), block, sky);
                        for (boolean top : new boolean[]{true, false}) {
                            builder.transformedModel((top ? AllPartialModels.GIRDER_SEGMENT_TOP
                                    : AllPartialModels.GIRDER_SEGMENT_BOTTOM).get(),
                                    girders.beamCaps[i].get(top).get(first).pose(), block, sky);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Logger.error("Distant curved track bake failed at " + anchor, t);
            builder.discard();//1.47.6: freed without uploading a partial mesh to the GPU first
            return;
        }
        DistantMesh mesh = builder.build();
        if (mesh != null) piece.unit = new MeshUnit(mesh, anchor.getX(), anchor.getY(), anchor.getZ());
    }

    private void clear() {
        // Called every tick while tracks are disabled: nothing to do once empty
        if (this.dimension == null && this.pieces.isEmpty() && this.nextPieces == null
                && this.checksum == 0 && this.lastCheck == 0) return;
        me.cortex.voxy.client.compat.distant.TrackLodReplacement.clear();
        this.replacementBlocks.clear();
        Map<Object, Piece> drawn = this.pieces, coming = this.nextPieces;
        this.pieces = new HashMap<>();
        this.nextPieces = null;
        this.toBake.clear();
        this.visible.clear();
        this.freeUnused(drawn);
        if (coming != null) this.freeUnused(coming);//unit is null on the ones both held
        this.anchors.clear();
        this.dimension = null;
        this.checksum = 0;
        this.lastCheck = 0;
    }
}
