package me.cortex.voxy.client.compat.create;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import dev.engine_room.flywheel.api.instance.Instance;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBlockShader;
import me.cortex.voxy.client.compat.distant.DistantCulling;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.compat.distant.DistantMeshBatch;
import me.cortex.voxy.client.compat.distant.DistantVertexCapture;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.function.Consumer;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantKineticRenderer implements LodPipelineHooks.Renderer {
    public static final DistantKineticRenderer INSTANCE = new DistantKineticRenderer();
    private static final ThreadLocal<Boolean> CAPTURING = ThreadLocal.withInitial(() -> false);
    private static final int PRUNE_INTERVAL_TICKS = 20;
    private static final int RETRY_EMPTY_PRUNES = 60;//Every block once a minute
    //1.48.0 (M25): client tick time for captures and for meshes restored from disk (at least one of each)
    private static final long CAPTURE_BUDGET_NANOS = 3_000_000L;
    private final Long2ObjectOpenHashMap<Snapshot> snapshots = new Long2ObjectOpenHashMap<>();
    //1.47.0: the same snapshots by chunk. The scan, the Flywheel sync and the culling work on one chunk's; each of them
    // used to walk every snapshot of the dimension, the scan eight times a tick
    private final Long2ObjectOpenHashMap<ChunkSnapshots> chunks = new Long2ObjectOpenHashMap<>();
    //Kinetics whose renderer draws nothing (Flywheel-only blocks), with the state that was tried, so that they are not
    // captured again at every scan. Forgotten with their chunk, and now and then: a renderer may start drawing later
    private final Long2IntOpenHashMap withoutMesh = new Long2IntOpenHashMap();
    private final ArrayList<Snapshot> visible = new ArrayList<>();
    //Every snapshot's mesh
    private final DistantMeshBatch batch = new DistantMeshBatch();
    private final LongOpenHashSet present = new LongOpenHashSet();
    private boolean snapshotsRemoved;
    private int pruneTicks;
    private int prunes;
    // Flywheel visuals this renderer changed the visibility of; only touched again when the visual or state changes
    private final Long2ObjectOpenHashMap<FlywheelState> flywheelStates = new Long2ObjectOpenHashMap<>();
    private static final Consumer<Instance> SHOW = instance -> {
        if (instance != null) {
            instance.setVisible(true);
            instance.setChanged();
        }
    };
    private static final Consumer<Instance> HIDE = instance -> {
        if (instance != null) instance.setVisible(false);
    };
    private ResourceKey<Level> dimension;
    private int scanCursor;
    //Being read from disk, then uploaded a few per tick. Nothing is scanned before, it would all be captured again
    private java.util.concurrent.CompletableFuture<java.util.List<CreateSnapshotStore.Kinetic>> restoring;
    private int restoreCursor, restored;
    private final Matrix4f transform = new Matrix4f();

    private static final class Snapshot {
        final long key;
        final int x, y, z;
        final DistantMeshBatch.Mesh mesh;
        //What the stored copy was captured from (see storedHash)
        final int storedHash;
        //Block state id, -1 for one restored from disk and not compared with the world yet
        int stateId;

        Snapshot(long key, int x, int y, int z, int storedHash, int stateId, DistantMeshBatch.Mesh mesh) {
            this.key = key;
            this.x = x;
            this.y = y;
            this.z = z;
            this.storedHash = storedHash;
            this.stateId = stateId;
            this.mesh = mesh;
        }
    }

    private static final class ChunkSnapshots {
        final int chunkX, chunkZ;
        final Long2ObjectOpenHashMap<Snapshot> snapshots = new Long2ObjectOpenHashMap<>();
        //World bounds of every mesh that was in here (only grows) and of the blocks themselves
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        //Some Flywheel visual in here is hidden by this renderer
        boolean anyHidden;

        ChunkSnapshots(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        void add(Snapshot s) {
            this.snapshots.put(s.key, s);
            this.minX = Math.min(this.minX, s.x + Math.min(0, s.mesh.minX));
            this.minY = Math.min(this.minY, s.y + Math.min(0, s.mesh.minY));
            this.minZ = Math.min(this.minZ, s.z + Math.min(0, s.mesh.minZ));
            this.maxX = Math.max(this.maxX, s.x + Math.max(1, s.mesh.maxX));
            this.maxY = Math.max(this.maxY, s.y + Math.max(1, s.mesh.maxY));
            this.maxZ = Math.max(this.maxZ, s.z + Math.max(1, s.mesh.maxZ));
        }

        /** Squared distance from the point to the closest point of the bounds. */
        double nearestSq(double x, double y, double z) {
            double dx = Math.max(0, Math.max(this.minX - x, x - this.maxX));
            double dy = Math.max(0, Math.max(this.minY - y, y - this.maxY));
            double dz = Math.max(0, Math.max(this.minZ - z, z - this.maxZ));
            return dx * dx + dy * dy + dz * dz;
        }

        /** Squared distance from the point to the furthest corner of the bounds. */
        double furthestSq(double x, double y, double z) {
            double dx = Math.max(Math.abs(this.minX - x), Math.abs(this.maxX - x));
            double dy = Math.max(Math.abs(this.minY - y), Math.abs(this.maxY - y));
            double dz = Math.max(Math.abs(this.minZ - z), Math.abs(this.maxZ - z));
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private void put(Snapshot snapshot) {
        Snapshot old = this.snapshots.put(snapshot.key, snapshot);
        if (old != null) this.batch.remove(old.mesh);
        long chunk = ChunkPos.asLong(snapshot.x >> 4, snapshot.z >> 4);
        var bucket = this.chunks.get(chunk);
        if (bucket == null) {
            this.chunks.put(chunk, bucket = new ChunkSnapshots(snapshot.x >> 4, snapshot.z >> 4));
        }
        bucket.add(snapshot);
    }

    private static final class FlywheelState {
        Object visual;
        boolean hidden;
    }

    private DistantKineticRenderer() {
        this.withoutMesh.defaultReturnValue(-1);
    }

    public static boolean isCapturing() {
        return CAPTURING.get();
    }

    public static boolean shouldCullLive(BlockPos pos, net.minecraft.world.phys.Vec3 camera) {
        Snapshot snapshot = INSTANCE.snapshots.get(pos.asLong());
        if (snapshot == null || snapshot.mesh == null || !VoxyConfig.CONFIG.distantKinetics) return false;
        double reach = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0;
        return pos.distToCenterSqr(camera.x, camera.y, camera.z) > reach * reach;
    }

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !VoxyConfig.CONFIG.isRenderingEnabled() || !VoxyConfig.CONFIG.distantKinetics) {
            this.clear();
            return;
        }
        if (!mc.level.dimension().equals(this.dimension)) {
            this.clear();
            this.dimension = mc.level.dimension();
            this.atlasLayout = hashAtlasLayout();
            this.restoring = CreateSnapshotStore.loadKinetics(mc.level);
        }
        long deadline = System.nanoTime() + CAPTURE_BUDGET_NANOS;
        if (this.restoring != null && !this.restore(deadline)) return;
        int radius = mc.options.getEffectiveRenderDistance() + 1;
        int side = radius * 2 + 1;
        int centerX = BlockPos.containing(mc.gameRenderer.getMainCamera().getPosition()).getX() >> 4;
        int centerZ = BlockPos.containing(mc.gameRenderer.getMainCamera().getPosition()).getZ() >> 4;
        for (int i = 0; i < 8; i++) {
            int index = this.scanCursor++ % (side * side);
            int cx = centerX + index % side - radius;
            int cz = centerZ + index / side - radius;
            LevelChunk chunk = mc.level.getChunkSource().getChunk(cx, cz, false);
            if (chunk != null && !this.captureChunk(mc.level, chunk, false, deadline)) {
                this.scanCursor--;//The rest of this chunk next tick
                break;
            }
        }
        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double max = (VoxyConfig.CONFIG.distantKineticMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantKineticMaxChunks * 16.0) + 32.0;
        double maxSq = max * max;
        if (++this.pruneTicks >= PRUNE_INTERVAL_TICKS) {
            this.pruneTicks = 0;
            //A sixtieth of them each second: all at once made every one of them be captured again in the same few ticks
            int retry = ++this.prunes % RETRY_EMPTY_PRUNES;
            this.withoutMesh.keySet().removeIf((long key) -> (int) Long.remainderUnsigned(
                    it.unimi.dsi.fastutil.HashCommon.mix(key), RETRY_EMPTY_PRUNES) == retry);
            this.chunks.values().removeIf(chunk -> {
                if (chunk.furthestSq(camera.x, camera.y, camera.z) <= maxSq) return false;
                chunk.snapshots.values().removeIf(snapshot -> {
                    double dx = snapshot.x - camera.x;
                    double dy = snapshot.y - camera.y;
                    double dz = snapshot.z - camera.z;
                    if (dx * dx + dy * dy + dz * dz <= maxSq) return false;
                    this.forget(snapshot);
                    return true;
                });
                return chunk.snapshots.isEmpty();
            });
        }
        this.syncFlywheelVisibility(mc);
    }

    @SubscribeEvent
    public void chunkUnload(ChunkEvent.Unload event) {
        var mc = Minecraft.getInstance();
        if (mc.level != null && event.getLevel() == mc.level && event.getChunk() instanceof LevelChunk chunk) {
            this.captureChunk(mc.level, chunk, true, Long.MAX_VALUE);
        }
    }

    //The caller removes it from its chunk
    private void forget(Snapshot snapshot) {
        this.batch.remove(snapshot.mesh);
        this.snapshots.remove(snapshot.key);
        this.snapshotsRemoved = true;
    }

    /**
     * Identifies what a stored snapshot was captured from, across sessions: the block state's registry id, the light baked
     * into it and the block atlas layout its texture coordinates point into. The identity hash used before 1.47.0 never
     * matched in the next session, so every kinetic was captured and written to disk again after each join.
     */
    private int storedHash(int stateId, int light) {
        return (stateId * 31 + light) * 31 + this.atlasLayout;
    }

    private int atlasLayout;

    static int hashAtlasLayout() {
        var atlas = Minecraft.getInstance().getModelManager()
                .getAtlas(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS);
        int hash = 1;
        for (var name : atlas.getTextureLocations()) {
            var sprite = atlas.getSprite(name);
            //Summed: the set has no fixed order
            hash += name.hashCode() * (Float.floatToIntBits(sprite.getU0()) * 31 + Float.floatToIntBits(sprite.getV0()) | 1);
        }
        return hash;
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clear();
        this.dimension = null;
    }

    /** False when the deadline passed with blocks left to capture (at least one was). */
    private boolean captureChunk(ClientLevel level, LevelChunk chunk, boolean unloading, long deadline) {
        var present = this.present;
        present.clear();
        boolean captured = false, complete = true;
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (!(blockEntity instanceof KineticBlockEntity kinetic)) continue;
            long key = kinetic.getBlockPos().asLong();
            present.add(key);
            int stateId = Block.getId(kinetic.getBlockState());
            Snapshot old = this.snapshots.get(key);
            if (old != null && old.stateId == stateId) continue;
            if (old == null && this.withoutMesh.get(key) == stateId) continue;
            int light = LevelRenderer.getLightColor(level, kinetic.getBlockPos());
            int storedHash = this.storedHash(stateId, light);
            if (old != null && old.stateId == -1 && old.storedHash == storedHash) {
                old.stateId = stateId;//The copy from disk is still right
                continue;
            }
            if (captured && System.nanoTime() > deadline) {
                complete = false;
                continue;//Still counts as present below
            }
            captured = true;
            byte[] bytes = capture(kinetic, light);
            var mesh = this.batch.add(bytes);
            if (mesh == null) {
                if (old == null) this.withoutMesh.put(key, stateId);
                else old.stateId = stateId;//Keeps the last mesh that worked
                continue;
            }
            var pos = kinetic.getBlockPos();
            this.put(new Snapshot(key, pos.getX(), pos.getY(), pos.getZ(), storedHash, stateId, mesh));
            CreateSnapshotStore.saveKinetic(level, new CreateSnapshotStore.Kinetic(
                    key, pos.getX(), pos.getY(), pos.getZ(), storedHash, bytes));
        }
        long chunkKey = chunk.getPos().toLong();
        var known = this.chunks.get(chunkKey);
        if (unloading) {
            if (!this.withoutMesh.isEmpty()) present.forEach(key -> this.withoutMesh.remove(key));
            if (known != null) {
                //Its visuals go with the chunk
                for (long key : known.snapshots.keySet()) this.flywheelStates.remove(key);
                known.anyHidden = false;
            }
        } else if (known != null) {
            known.snapshots.values().removeIf(snapshot -> {
                if (present.contains(snapshot.key)) return false;
                this.forget(snapshot);
                CreateSnapshotStore.removeKinetic(level, snapshot.key);
                return true;
            });
            if (known.snapshots.isEmpty()) this.chunks.remove(chunkKey);
        }
        return complete;
    }

    @SuppressWarnings("unchecked")
    private static byte[] capture(KineticBlockEntity kinetic, int light) {
        var dispatcher = Minecraft.getInstance().getBlockEntityRenderDispatcher();
        var renderer = dispatcher.getRenderer(kinetic);
        if (renderer == null) return null;
        var builder = new DistantMesh.Builder();
        CAPTURING.set(true);
        try {
            //1.47.6: the capture is made inside the try, so a throw there no longer skips the reset or leaks the builder
            var capture = new DistantVertexCapture(builder, true, light & 0xFFFF, light >>> 16 & 0xFFFF);
            ((net.minecraft.client.renderer.blockentity.BlockEntityRenderer<KineticBlockEntity>) renderer)
                    .render(kinetic, 1.0f, new PoseStack(), capture, light, OverlayTexture.NO_OVERLAY);
        } catch (Throwable ignored) {
        } finally {
            CAPTURING.set(false);
        }
        return builder.buildBytes();
    }

    /** Uploads what was read from disk until the deadline; true when there is nothing left. */
    private boolean restore(long deadline) {
        if (!this.restoring.isDone()) return false;
        var stored = this.restoring.isCompletedExceptionally() ? java.util.List.<CreateSnapshotStore.Kinetic>of() : this.restoring.join();
        while (this.restoreCursor < stored.size()) {
            var kinetic = stored.get(this.restoreCursor++);
            //Captured in the meantime, when its chunk unloaded
            if (!this.snapshots.containsKey(kinetic.key())) {
                var mesh = this.batch.add(kinetic.mesh());
                if (mesh != null) {
                    this.put(new Snapshot(kinetic.key(), kinetic.x(), kinetic.y(), kinetic.z(), kinetic.stateHash(), -1, mesh));
                    this.restored++;
                }
            }
            if (System.nanoTime() > deadline && this.restoreCursor < stored.size()) return false;
        }
        if (this.restored != 0) me.cortex.voxy.common.Logger.info("Restored " + this.restored + " Create kinetic LOD snapshot(s)");
        this.stopRestoring();
        return true;
    }

    private void stopRestoring() {
        this.restoring = null;
        this.restoreCursor = 0;
        this.restored = 0;
    }

    @Override
    public boolean prepare(Viewport<?> viewport) {
        this.visible.clear();
        var mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(this.dimension)
                || !VoxyConfig.CONFIG.distantKinetics || this.snapshots.isEmpty()) return false;
        double min = Math.max(16.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double minSq = min * min;
        double max = VoxyConfig.CONFIG.distantKineticMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantKineticMaxChunks * 16.0;
        double maxSq = max * max;
        double cameraX = viewport.cameraX, cameraY = viewport.cameraY, cameraZ = viewport.cameraZ;
        for (ChunkSnapshots chunk : this.chunks.values()) {
            if (chunk.furthestSq(cameraX, cameraY, cameraZ) < minSq || chunk.nearestSq(cameraX, cameraY, cameraZ) > maxSq
                    || DistantCulling.boxOutside(viewport, chunk.minX - cameraX, chunk.minY - cameraY, chunk.minZ - cameraZ,
                    chunk.maxX - cameraX, chunk.maxY - cameraY, chunk.maxZ - cameraZ)) continue;
            for (Snapshot snapshot : chunk.snapshots.values()) {
                double dx = snapshot.x - cameraX;
                double dy = snapshot.y - cameraY;
                double dz = snapshot.z - cameraZ;
                double distanceSq = dx * dx + dy * dy + dz * dz;
                if (distanceSq < minSq || distanceSq > maxSq
                        || DistantCulling.boxOutside(viewport, dx + snapshot.mesh.minX, dy + snapshot.mesh.minY, dz + snapshot.mesh.minZ,
                        dx + snapshot.mesh.maxX, dy + snapshot.mesh.maxY, dz + snapshot.mesh.maxZ)) continue;
                this.visible.add(snapshot);
            }
        }
        return !this.visible.isEmpty();
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.visible.isEmpty()) return;
        pipeline.setupAndBindOpaque(viewport);
        DistantBlockShader.get(pipeline).bind();
        DistantBlockShader.bindTextures();
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(true);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_ALWAYS, 3, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        for (Snapshot snapshot : this.visible) {
            this.batch.queue(snapshot.mesh, (float) (snapshot.x - viewport.cameraX),
                    (float) (snapshot.y - viewport.cameraY), (float) (snapshot.z - viewport.cameraZ));
        }
        DistantBlockShader.uploadTransform(this.transform.set(viewport.MVP));
        this.batch.draw();
        this.visible.clear();
        glBindVertexArray(0);
        glUseProgram(0);
        glStencilFunc(GL_EQUAL, 1, me.cortex.voxy.client.core.AbstractRenderPipeline.STENCIL_DRAW_MASK);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
    }

    private void clear() {
        this.dimension = null;//Whatever comes next is read from disk again, also after the option was off for a while
        this.stopRestoring();
        this.restoreFlywheelVisibility();
        this.batch.clear();
        this.snapshots.clear();
        this.chunks.clear();
        this.visible.clear();
        this.withoutMesh.clear();
        this.snapshotsRemoved = false;
        this.pruneTicks = 0;
        this.scanCursor = 0;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage flywheelStorage(ClientLevel level) {
        if (level == null) return null;
        var manager = dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl.get(level);
        if (manager == null) return null;
        var visualManager = (dev.engine_room.flywheel.impl.visualization.VisualManagerImpl) manager.blockEntities();
        return (dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage) visualManager.getStorage();
    }

    /** Hides Flywheel instances of kinetics drawn as LODs; only visuals whose hidden state flipped are touched. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void syncFlywheelVisibility(Minecraft mc) {
        var storage = flywheelStorage(mc.level);
        if (storage == null) return;
        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double reach = mc.options.getEffectiveRenderDistance() * 16.0;
        double reachSq = reach * reach;
        for (var chunk : this.chunks.values()) {
            // The usual case, a base around the player: every block is drawn live and none was hidden
            if (!chunk.anyHidden && chunk.furthestSq(camera.x, camera.y, camera.z) <= reachSq) continue;
            // Only loaded chunks have visuals; the unload event dropped the states of the others
            if (!chunk.anyHidden && !mc.level.getChunkSource().hasChunk(chunk.chunkX, chunk.chunkZ)) continue;
            boolean anyHidden = false;
            for (Snapshot snapshot : chunk.snapshots.values()) {
                long key = snapshot.key;
                var visual = storage.visualAtPos(key);
                if (visual == null) {
                    this.flywheelStates.remove(key);
                    continue;
                }
                // Same test as shouldCullLive, without the BlockPos
                double dx = snapshot.x + 0.5 - camera.x;
                double dy = snapshot.y + 0.5 - camera.y;
                double dz = snapshot.z + 0.5 - camera.z;
                boolean hidden = dx * dx + dy * dy + dz * dz > reachSq;
                anyHidden |= hidden;
                FlywheelState state = this.flywheelStates.get(key);
                if (state == null) {
                    if (!hidden) continue;// New visuals start visible
                    state = new FlywheelState();
                    this.flywheelStates.put(key, state);
                } else if (state.visual == visual && state.hidden == hidden) {
                    continue;
                }
                state.visual = visual;
                state.hidden = hidden;
                visual.collectCrumblingInstances(hidden ? HIDE : SHOW);
            }
            chunk.anyHidden = anyHidden;
        }
        // Snapshots that were dropped no longer hide their live visual
        if (this.snapshotsRemoved && !this.flywheelStates.isEmpty()) {
            var iterator = this.flywheelStates.long2ObjectEntrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (this.snapshots.containsKey(entry.getLongKey())) continue;
                showIfSame(storage, entry.getLongKey(), entry.getValue());
                iterator.remove();
            }
        }
        this.snapshotsRemoved = false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void showIfSame(dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage storage,
                                   long key, FlywheelState state) {
        if (!state.hidden) return;
        var visual = storage.visualAtPos(key);
        if (visual != null && visual == state.visual) visual.collectCrumblingInstances(SHOW);
    }

    /** Makes every visual this renderer hid visible again. */
    @SuppressWarnings("rawtypes")
    private void restoreFlywheelVisibility() {
        if (this.flywheelStates.isEmpty()) return;
        try {
            var storage = flywheelStorage(Minecraft.getInstance().level);
            if (storage != null) {
                for (var entry : this.flywheelStates.long2ObjectEntrySet()) {
                    showIfSame(storage, entry.getLongKey(), entry.getValue());
                }
            }
        } finally {
            this.flywheelStates.clear();
        }
    }
}
