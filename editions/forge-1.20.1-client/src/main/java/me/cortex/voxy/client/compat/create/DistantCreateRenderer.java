package me.cortex.voxy.client.compat.create;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBlockShader;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.compat.distant.DistantVertexCapture;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantCreateRenderer implements LodPipelineHooks.Renderer {
    //Blocks within which an unseen contraption in a loaded chunk counts as disassembled (inside every tracking range)
    private static final double DISASSEMBLY_CHECK_DISTANCE = 64.0;
    public static final DistantCreateRenderer INSTANCE = new DistantCreateRenderer();
    private static final PoseStack POSE = new PoseStack();
    private final Map<UUID, Snapshot> snapshots = new HashMap<>();
    // Signature last written to disk per id, so an unchanged mesh is never queued for saving again
    private final Map<UUID, Long> savedSignatures = new HashMap<>();
    private ResourceKey<Level> dimension;
    //1.48.0 (M25): blocks are hashed at most this often per contraption (every block of every one, every tick before)
    private static final long REHASH_MS = 1000;
    //Client tick time for baking contraptions (at least one per tick)
    private static final long BAKE_BUDGET_NANOS = 3_000_000L;
    //Being read from disk; nothing is tracked before that
    private java.util.concurrent.CompletableFuture<List<CreateSnapshotStore.Contraption>> restoring;
    private int atlasLayout;
    private final HashSet<UUID> seen = new HashSet<>();
    private final Matrix4f transform = new Matrix4f(), liveLocal = new Matrix4f();
    private static final Matrix4f BOGEY_MODEL = new Matrix4f();

    private static final class Snapshot {
        DistantMesh mesh;
        //1.50.0 (M25): only while there is no mesh (stored or out of range), and between a bake and its save. Every
        // contraption that was drawn kept a copy on the heap for the whole session
        byte[] meshBytes;
        //Of the blocks as last hashed, and when; signature is what the mesh was baked from
        long blockSignature;
        long hashedAt;
        int hashedEntity = -1, hashedBlocks;
        //A bake that drew nothing is tried again with the next hash, not every tick
        boolean bakedEmpty;
        final Matrix4f local = new Matrix4f();
        double x;
        double y;
        double z;
        long signature;
        long lastSeen;
        boolean train;
        boolean live;
        int entityId = -1;
        int light = net.minecraft.client.renderer.LightTexture.FULL_BRIGHT;
        long lightSampledAt;
        List<IntegratedContraptionTracker.BogeyInfo> bogeyInfo = List.of();
        List<IntegratedContraptionTracker.BogeyPose> previousBogeys = List.of();
        List<IntegratedContraptionTracker.BogeyPose> currentBogeys = List.of();
        long bogeyReceivedNanos;
        long bogeyIntervalNanos = 250_000_000L;
        IntegratedContraptionTracker.Track remoteTrack;
    }

    private DistantCreateRenderer() {}

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || !VoxyConfig.CONFIG.isRenderingEnabled()
                || (!VoxyConfig.CONFIG.distantContraptions && !VoxyConfig.CONFIG.distantTrains)) {
            this.clear();
            return;
        }
        if (!mc.level.dimension().equals(this.dimension)) {
            this.clear();
            this.dimension = mc.level.dimension();
            this.atlasLayout = DistantKineticRenderer.hashAtlasLayout();
            this.restoring = CreateSnapshotStore.loadContraptions(mc.level);
        }
        if (this.restoring != null) {
            if (!this.restoring.isDone()) return;
            var stored = this.restoring.isCompletedExceptionally() ? List.<CreateSnapshotStore.Contraption>of() : this.restoring.join();
            this.restoring = null;
            this.restore(stored);
        }

        long now = System.currentTimeMillis();
        long bakeDeadline = System.nanoTime() + BAKE_BUDGET_NANOS;
        boolean baked = false;
        var seen = this.seen;
        seen.clear();
        for (var entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof AbstractContraptionEntity contraptionEntity)) continue;
            var contraption = contraptionEntity.getContraption();
            if (contraption == null || contraption.getBlocks().isEmpty()) continue;
            UUID id = snapshotId(contraptionEntity);
            seen.add(id);
            Snapshot snapshot = this.snapshots.computeIfAbsent(id, ignored -> new Snapshot());
            snapshot.train = entity instanceof CarriageContraptionEntity;
            snapshot.live = true;
            snapshot.x = entity.getX();
            snapshot.y = entity.getY();
            snapshot.z = entity.getZ();
            snapshot.lastSeen = now;
            snapshot.entityId = entity.getId();
            if (now - snapshot.lightSampledAt >= 1000) {
                snapshot.light = sampleLight(mc.level, snapshot.x, snapshot.y, snapshot.z);
                snapshot.lightSampledAt = now;
            }

            var blocks = contraption.getBlocks();
            if (now - snapshot.hashedAt >= REHASH_MS || snapshot.hashedEntity != entity.getId() || snapshot.hashedBlocks != blocks.size()) {
                snapshot.blockSignature = signature(blocks, this.atlasLayout);
                snapshot.hashedAt = now;
                snapshot.hashedEntity = entity.getId();
                snapshot.hashedBlocks = blocks.size();
                snapshot.bakedEmpty = false;
            }
            long signature = snapshot.blockSignature;
            boolean meshChanged = false;
            if (snapshot.mesh == null && snapshot.signature == signature) uploadLazy(snapshot);
            if ((snapshot.mesh == null || snapshot.signature != signature) && !snapshot.bakedEmpty
                    && (!baked || System.nanoTime() < bakeDeadline)) {
                baked = true;
                DistantMesh.Built replacement = bake(contraptionEntity);
                snapshot.bakedEmpty = replacement.mesh() == null;
                if (replacement.mesh() != null) {
                    if (snapshot.mesh != null) snapshot.mesh.free();
                    snapshot.mesh = replacement.mesh();
                    snapshot.meshBytes = replacement.bytes();
                    snapshot.signature = signature;
                    meshChanged = true;
                }
            }

            POSE.pushPose();
            try {
                contraptionEntity.applyLocalTransforms(POSE, 1.0f);
                snapshot.local.set(POSE.last().pose());
            } catch (Throwable ignored) {
            } finally {
                POSE.popPose();
            }
            if (meshChanged) {
                this.saveIfChanged(mc.level, id, snapshot);
                snapshot.meshBytes = null;
            }
        }

        var camera = mc.gameRenderer.getMainCamera().getPosition();
        IntegratedContraptionTracker.update(mc, this.snapshots, seen, camera);

        double reach = mc.options.getEffectiveRenderDistance() * 16.0;
        double reachSq = reach * reach;
        this.snapshots.entrySet().removeIf(entry -> {
            Snapshot snapshot = entry.getValue();
            if (seen.contains(entry.getKey())) return false;
            if (snapshot.live) this.save(mc.level, entry.getKey(), snapshot);
            snapshot.live = false;
            double dx = snapshot.x - camera.x;
            double dy = snapshot.y - camera.y;
            double dz = snapshot.z - camera.z;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            if (now - snapshot.lastSeen >= 2000 && distanceSq < reachSq) {
                if (snapshot.mesh != null) snapshot.mesh.free();
                // Gone although its chunk is loaded (disassembled): forget the stored snapshot too. Only this close: Create's
                // entity tracking (minecart contraptions 5 chunks, capped by the server's broadcast range) is often
                // shorter than the render distance, and an untracked contraption is not a disassembled one
                if (distanceSq < DISASSEMBLY_CHECK_DISTANCE * DISASSEMBLY_CHECK_DISTANCE
                        && mc.level.hasChunk(net.minecraft.core.SectionPos.blockToSectionCoord(snapshot.x),
                        net.minecraft.core.SectionPos.blockToSectionCoord(snapshot.z))) {
                    CreateSnapshotStore.removeContraption(mc.level, entry.getKey());
                    this.savedSignatures.remove(entry.getKey());
                }
                return true;
            }
            double drawMax = distanceFor(snapshot.train);
            double max = drawMax + 32.0;
            if (distanceSq > max * max) {
                // Out of range: keep only the bytes; the mesh is uploaded again when it comes back in range
                if (snapshot.mesh == null) {
                    if (snapshot.meshBytes == null) return true;
                } else {
                    snapshot.meshBytes = snapshot.mesh.toBytes();
                    snapshot.mesh.free();
                    snapshot.mesh = null;
                }
            } else if (distanceSq <= drawMax * drawMax) {
                uploadLazy(snapshot);
            }
            return false;
        });
    }

    /**
     * What a contraption's mesh is baked from, the same in every session: registry ids, not the identity hash codes used
     * before 1.48.0 (each contraption was baked and written to disk again after every join), and the atlas layout its
     * texture coordinates point into. Summed, the block map has no fixed order.
     */
    private static long signature(Map<BlockPos, net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo> blocks,
                                  int atlasLayout) {
        long sum = 0;
        for (var entry : blocks.entrySet()) {
            sum += it.unimi.dsi.fastutil.HashCommon.mix(entry.getKey().asLong() * 31
                    + net.minecraft.world.level.block.Block.getId(entry.getValue().state()));
        }
        return sum * 31 + atlasLayout;
    }

    /** Uploads a mesh kept only as bytes (restored or moved out of range); the bytes are not needed after. */
    private static void uploadLazy(Snapshot snapshot) {
        if (snapshot.mesh != null || snapshot.meshBytes == null) return;
        snapshot.mesh = DistantMesh.fromBytes(snapshot.meshBytes);
        snapshot.meshBytes = null;
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        var level = Minecraft.getInstance().level;
        if (level != null) {
            for (var entry : this.snapshots.entrySet()) this.save(level, entry.getKey(), entry.getValue());
        }
        CreateSnapshotStore.flush();
        this.clear();
        this.dimension = null;
    }

    //Set while the last render drew a contraption/train that moves (live entity or remote track)
    private boolean drewMoving;

    @Override
    public boolean animating() {
        return this.drewMoving;
    }

    //Blocks a train's bogeys can reach past its carriage's own bounds
    private static final float BOGEY_CULL_MARGIN = 8.0f;

    @Override
    public boolean prepare(Viewport<?> viewport) {
        this.drewMoving = false;
        var mc = Minecraft.getInstance();
        return mc.level != null && !this.snapshots.isEmpty() && mc.level.dimension().equals(this.dimension);
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        var mc = Minecraft.getInstance();
        double vanilla = Math.max(16.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double vanillaSq = vanilla * vanilla;
        boolean bound = false;
        Matrix4f transform = this.transform;
        Matrix4f liveLocal = this.liveLocal;
        pipeline.setupAndBindOpaque(viewport);
        for (Snapshot snapshot : this.snapshots.values()) {
            if (snapshot.mesh == null || snapshot.train && !VoxyConfig.CONFIG.distantTrains
                    || !snapshot.train && !VoxyConfig.CONFIG.distantContraptions) continue;
            double worldX = snapshot.x;
            double worldY = snapshot.y;
            double worldZ = snapshot.z;
            Matrix4f local = snapshot.local;
            var entity = snapshot.entityId < 0 ? null : mc.level.getEntity(snapshot.entityId);
            if (entity instanceof AbstractContraptionEntity contraptionEntity && !entity.isRemoved()) {
                this.drewMoving = true;
                float partial = mc.getFrameTime();
                worldX = net.minecraft.util.Mth.lerp(partial, entity.xOld, entity.getX());
                worldY = net.minecraft.util.Mth.lerp(partial, entity.yOld, entity.getY());
                worldZ = net.minecraft.util.Mth.lerp(partial, entity.zOld, entity.getZ());
                POSE.pushPose();
                try {
                    contraptionEntity.applyLocalTransforms(POSE, partial);
                    local = liveLocal.set(POSE.last().pose());
                } catch (Throwable ignored) {
                } finally {
                    POSE.popPose();
                }
            } else if (snapshot.remoteTrack != null && snapshot.remoteTrack.current != null) {
                this.drewMoving = true;
                var current = snapshot.remoteTrack.current;
                var previous = snapshot.remoteTrack.previous == null ? current : snapshot.remoteTrack.previous;
                float amount = Math.max(0.0f, Math.min(1.25f,
                        (float) (System.nanoTime() - current.receivedNanos()) / snapshot.remoteTrack.intervalNanos));
                worldX = net.minecraft.util.Mth.lerp(amount, previous.x(), current.x());
                worldY = net.minecraft.util.Mth.lerp(amount, previous.y(), current.y());
                worldZ = net.minecraft.util.Mth.lerp(amount, previous.z(), current.z());
                if (current.train()) {
                    float yaw = previous.yaw() + net.minecraft.util.Mth.wrapDegrees(
                            current.yaw() - previous.yaw()) * amount;
                    float pitch = net.minecraft.util.Mth.lerp(amount, previous.pitch(), current.pitch());
                    local = liveLocal.identity().translate(0.0f, 0.5f, 0.0f)
                            .rotateY((float) Math.toRadians(-yaw))
                            .rotateZ((float) Math.toRadians(pitch))
                            .rotateY((float) Math.toRadians(current.initialYaw()))
                            .translate(-0.5f, -0.5f, -0.5f);
                }
            }
            double dx = worldX - viewport.cameraX;
            double dy = worldY - viewport.cameraY;
            double dz = worldZ - viewport.cameraZ;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            double max = distanceFor(snapshot.train);
            boolean liveOwns = entity instanceof AbstractContraptionEntity
                    && !entity.isRemoved()
                    && (!(entity instanceof CarriageContraptionEntity carriage) || carriage.validForRender);
            if (liveOwns && distanceSq < vanillaSq || distanceSq > max * max) continue;
            //After drewMoving: a mover off screen may come into view, so the image still has to follow it
            if (me.cortex.voxy.client.compat.distant.DistantCulling.meshOutside(viewport, snapshot.mesh, local,
                    dx, dy, dz, snapshot.train ? BOGEY_CULL_MARGIN : 0.0f)) continue;
            if (!bound) {
                DistantBlockShader.get(pipeline, true).bind();
                DistantBlockShader.bindTextures();
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(depthFunc);
                glDepthMask(true);
                glDisable(GL_CULL_FACE);
                glDisable(GL_BLEND);
                glEnable(GL_STENCIL_TEST);
                glStencilFunc(GL_ALWAYS, 3, 0xFF);
                glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                bound = true;
            }
            transform.set(viewport.MVP).translate((float) dx, (float) dy, (float) dz).mul(local);
            DistantBlockShader.uploadTransform(transform);
            DistantBlockShader.uploadLight(snapshot.light);
            snapshot.mesh.draw();
            if (snapshot.train && !snapshot.currentBogeys.isEmpty() && !snapshot.bogeyInfo.isEmpty()) {
                renderBogeys(snapshot, viewport, transform);
            }
        }
        if (bound) {
            glBindVertexArray(0);
            glUseProgram(0);
            glStencilFunc(GL_EQUAL, 1, me.cortex.voxy.client.core.AbstractRenderPipeline.STENCIL_DRAW_MASK);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        }
    }

    public static boolean shouldCullLive(AbstractContraptionEntity entity,
                                         net.minecraft.world.phys.Vec3 camera) {
        Snapshot snapshot = INSTANCE.snapshots.get(snapshotId(entity));
        if (snapshot == null || snapshot.mesh == null) return false;
        if (snapshot.train ? !VoxyConfig.CONFIG.distantTrains : !VoxyConfig.CONFIG.distantContraptions) return false;
        double reach = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0;
        return entity.position().distanceToSqr(camera) > reach * reach;
    }

    private static double distanceFor(boolean train) {
        int chunks = train ? VoxyConfig.CONFIG.distantTrainMaxChunks
                : VoxyConfig.CONFIG.distantContraptionMaxChunks;
        return chunks == 0 ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks() : chunks * 16.0;
    }

    private static UUID snapshotId(AbstractContraptionEntity entity) {
        if (entity instanceof CarriageContraptionEntity carriage && carriage.trainId != null) {
            return IntegratedContraptionTracker.carriageId(carriage.trainId, carriage.carriageIndex);
        }
        return entity.getUUID();
    }

    private static void renderBogeys(Snapshot snapshot, Viewport<?> viewport, Matrix4f transform) {
        long now = System.nanoTime();
        float amount = snapshot.bogeyReceivedNanos == 0 ? 1.0f : Math.max(0.0f, Math.min(1.25f,
                (float) (now - snapshot.bogeyReceivedNanos) / snapshot.bogeyIntervalNanos));
        int count = Math.min(snapshot.bogeyInfo.size(), snapshot.currentBogeys.size());
        Matrix4f model = BOGEY_MODEL;
        for (int i = 0; i < count; i++) {
            var info = snapshot.bogeyInfo.get(i);
            DistantMesh mesh = DistantBogeyMeshes.get(info.styleId(), info.sizeId(), info.data());
            if (mesh == null) continue;
            var current = snapshot.currentBogeys.get(i);
            var previous = i < snapshot.previousBogeys.size() ? snapshot.previousBogeys.get(i) : current;
            double x = net.minecraft.util.Mth.lerp(amount, previous.x(), current.x());
            double y = net.minecraft.util.Mth.lerp(amount, previous.y(), current.y());
            double z = net.minecraft.util.Mth.lerp(amount, previous.z(), current.z());
            float yaw = previous.yaw() + net.minecraft.util.Mth.wrapDegrees(current.yaw() - previous.yaw()) * amount;
            float pitch = net.minecraft.util.Mth.lerp(amount, previous.pitch(), current.pitch());
            model.identity()
                    .translate((float) (x - viewport.cameraX), (float) (y - viewport.cameraY + 0.5),
                            (float) (z - viewport.cameraZ))
                    .rotateY((float) Math.toRadians(yaw))
                    .rotateX((float) Math.toRadians(pitch));
            if (current.upsideDown()) model.rotateZ((float) Math.PI);
            DistantBlockShader.uploadTransform(transform.set(viewport.MVP).mul(model));
            mesh.draw();
        }
    }

    private static DistantMesh.Built bake(AbstractContraptionEntity entity) {
        var contraption = entity.getContraption();
        var builder = new DistantMesh.Builder();
        try {//1.47.6: the builder's native buffer is freed if anything here throws
            var capture = new DistantVertexCapture(builder, true);
            var clientContraption = contraption.getOrCreateClientContraptionLazy();
            var renderWorld = clientContraption.getRenderLevel();
            var pose = new PoseStack();
            for (var layer : net.minecraft.client.renderer.RenderType.chunkBufferLayers()) {
                try {
                    var buffer = com.simibubi.create.content.contraptions.render.ContraptionEntityRenderer
                            .getBuffer(contraption, renderWorld, layer);
                    if (!buffer.isEmpty()) buffer.renderInto(pose, capture);
                } catch (Throwable ignored) {}
            }
            return builder.buildPersistent();
        } catch (Throwable t) {
            builder.discard();
            throw t;
        }
    }

    private static DistantMesh.Built bakeRemote(java.util.List<IntegratedContraptionTracker.RemoteBlock> blocks) {
        var builder = new DistantMesh.Builder();
        try {//1.47.6: freed on a throw
            var shaper = Minecraft.getInstance().getModelManager().getBlockModelShaper();
            for (var block : blocks) {
                if (block.state().isAir() || block.state().getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL) continue;
                builder.blockModelLit(block.state(), shaper.getBlockModel(block.state()), BlockPos.ZERO,
                        block.x(), block.y(), block.z(), 0, 240);
            }
            return builder.buildPersistent();
        } catch (Throwable t) {
            builder.discard();
            throw t;
        }
    }

    private void save(net.minecraft.client.multiplayer.ClientLevel level, UUID id, Snapshot snapshot) {
        if (snapshot.mesh == null) return;
        byte[] bytes = snapshot.meshBytes != null ? snapshot.meshBytes : snapshot.mesh.toBytes();
        CreateSnapshotStore.saveContraption(level, id, snapshot.x, snapshot.y, snapshot.z,
                snapshot.signature, snapshot.train, snapshot.local, snapshot.light, bytes);
        this.savedSignatures.put(id, snapshot.signature);
    }

    /** Saves a freshly baked mesh only when it differs from what is already stored for this id. */
    private void saveIfChanged(net.minecraft.client.multiplayer.ClientLevel level, UUID id, Snapshot snapshot) {
        Long saved = this.savedSignatures.get(id);
        if (saved != null && saved == snapshot.signature) return;
        this.save(level, id, snapshot);
    }

    private void restore(List<CreateSnapshotStore.Contraption> contraptions) {
        int restored = 0;
        var mc = Minecraft.getInstance();
        var view = mc.player != null ? mc.player.position() : mc.gameRenderer.getMainCamera().getPosition();
        for (var stored : contraptions) {
            this.savedSignatures.put(stored.id(), stored.signature());
            double dx = stored.x() - view.x;
            double dy = stored.y() - view.y;
            double dz = stored.z() - view.z;
            double max = distanceFor(stored.train());
            // Out of range snapshots keep only their bytes; the mesh is uploaded when they come into range
            DistantMesh mesh = null;
            if (dx * dx + dy * dy + dz * dz <= max * max) {
                mesh = DistantMesh.fromBytes(stored.mesh());
                if (mesh == null) continue;
            }
            var snapshot = new Snapshot();
            snapshot.mesh = mesh;
            snapshot.meshBytes = mesh == null ? stored.mesh() : null;
            snapshot.x = stored.x();
            snapshot.y = stored.y();
            snapshot.z = stored.z();
            snapshot.signature = stored.signature();
            snapshot.train = stored.train();
            snapshot.local.set(stored.local());
            snapshot.light = stored.light();
            snapshot.lastSeen = System.currentTimeMillis();
            Snapshot old = this.snapshots.put(stored.id(), snapshot);
            if (old != null && old.mesh != null) old.mesh.free();
            restored++;
        }
        if (restored != 0) me.cortex.voxy.common.Logger.info("Restored " + restored + " Create contraption LOD snapshot(s)");
    }

    private static int sampleLight(net.minecraft.client.multiplayer.ClientLevel level, double x, double y, double z) {
        var pos = BlockPos.containing(x, y, z);
        if (!level.isLoaded(pos)) return net.minecraft.client.renderer.LightTexture.FULL_BRIGHT;
        int above = net.minecraft.client.renderer.LevelRenderer.getLightColor(level, pos.above());
        if (above != 0) return above;
        return net.minecraft.client.renderer.LevelRenderer.getLightColor(level, pos);
    }

    private static final class IntegratedContraptionTracker {
        private record Pose(ResourceKey<Level> dimension, double x, double y, double z,
                            byte axis, float angle, float yaw, float pitch, float initialYaw, float[] matrix,
                            boolean train, int light, List<BogeyPose> bogeys, long receivedNanos) {}
        private record RemoteBlock(int x, int y, int z, net.minecraft.world.level.block.state.BlockState state) {}
        private record BogeyInfo(ResourceLocation styleId, ResourceLocation sizeId, CompoundTag data) {}
        private record BogeyPose(double x, double y, double z, float yaw, float pitch, boolean upsideDown) {}

        private static final class Track {
            volatile Pose previous;
            volatile Pose current;
            volatile long intervalNanos = 250_000_000L;
            volatile long signature;
            volatile java.util.List<RemoteBlock> blocks;
            volatile List<BogeyInfo> bogeyInfo = List.of();
            //Server thread only: when the blocks could not be read, and when the bogeys were
            long blocksFailedAt, bogeysReadAt;
        }

        //1.48.0 (M25): a carriage stored as NBT that cannot be built is parsed again this often, not four times a second
        private static final long RETRY_NANOS = 10_000_000_000L;
        private static final long BOGEY_INFO_NANOS = 2_000_000_000L;
        private record CarriageKey(UUID trainId, int index) {}
        //carriageId is an MD5 of a string; asked for every carriage on every tick, frame and server sample
        private static final java.util.concurrent.ConcurrentHashMap<CarriageKey, UUID> CARRIAGE_IDS =
                new java.util.concurrent.ConcurrentHashMap<>();

        private static final java.util.concurrent.ConcurrentHashMap<UUID, Track> TRACKS =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final java.util.concurrent.atomic.AtomicBoolean PENDING =
                new java.util.concurrent.atomic.AtomicBoolean();
        private static int ticks;

        static void update(Minecraft mc, Map<UUID, Snapshot> snapshots, java.util.Set<UUID> seen,
                           net.minecraft.world.phys.Vec3 camera) {
            var server = mc.getSingleplayerServer();
            if (server != null && ++ticks % 5 == 0 && PENDING.compareAndSet(false, true)) {
                UUID[] ids = snapshots.keySet().toArray(UUID[]::new);
                var dimension = mc.level.dimension();
                int atlasLayout = INSTANCE.atlasLayout;
                server.execute(() -> {
                    try {
                        long now = System.nanoTime();
                        //Only the dimension the player sees; the client drops tracks of others after a moment
                        var level = server.getLevel(dimension);
                        if (level == null) return;
                        for (UUID id : ids) {
                            var entity = level.getEntity(id);
                            if (!(entity instanceof com.simibubi.create.content.contraptions.ControlledContraptionEntity controlled)) continue;
                            var axis = controlled.getRotationAxis();
                            if (axis == null) continue;
                            Pose pose = new Pose(level.dimension(), controlled.getX(), controlled.getY(), controlled.getZ(),
                                    (byte) axis.ordinal(), controlled.getAngle(1.0f), 0, 0, 0, null, false,
                                    serverLight(level, controlled.blockPosition()), List.of(), now);
                            publish(id, pose, 0, null, null);
                        }
                        var railways = com.simibubi.create.Create.RAILWAYS.sided(level);
                        for (var train : railways.trains.values()) {
                            for (int carriageIndex = 0; carriageIndex < train.carriages.size(); carriageIndex++) {
                                var carriageData = train.carriages.get(carriageIndex);
                                var dimensional = carriageData.getDimensionalIfPresent(level.dimension());
                                if (dimensional == null || dimensional.positionAnchor == null) continue;
                                UUID id = carriageId(train.id, carriageIndex);
                                Track known = TRACKS.get(id);
                                boolean resolve = known == null
                                        || known.blocks == null && now - known.blocksFailedAt > RETRY_NANOS;
                                var contraption = resolve ? resolveContraption(level, carriageData) : null;
                                long signature = known == null ? 0 : known.signature;
                                java.util.List<RemoteBlock> blocks = null;
                                if (contraption != null && !contraption.getBlocks().isEmpty()) {
                                    signature = signature(contraption.getBlocks(), atlasLayout);
                                }
                                if (contraption != null && (known == null || known.signature != signature || known.blocks == null)) {
                                    var copied = new java.util.ArrayList<RemoteBlock>(
                                            Math.min(32768, contraption.getBlocks().size()));
                                    for (var block : contraption.getBlocks().entrySet()) {
                                        if (copied.size() >= 32768) break;
                                        var pos = block.getKey();
                                        copied.add(new RemoteBlock(pos.getX(), pos.getY(), pos.getZ(), block.getValue().state()));
                                    }
                                    blocks = java.util.List.copyOf(copied);
                                }
                                var leading = dimensional.rotationAnchors.getFirst();
                                var trailing = dimensional.rotationAnchors.getSecond();
                                float yaw = 0;
                                float pitch = 0;
                                if (leading != null && trailing != null) {
                                    var diff = leading.subtract(trailing);
                                    yaw = (float) (Math.atan2(diff.z, diff.x) * (180.0 / Math.PI)) + 180.0f;
                                    pitch = (float) (-Math.atan2(diff.y,
                                            Math.sqrt(diff.x * diff.x + diff.z * diff.z)) * (180.0 / Math.PI));
                                }
                                boolean readBogeys = known == null || now - known.bogeysReadAt > BOGEY_INFO_NANOS;
                                List<BogeyInfo> info = readBogeys ? bogeyInfo(carriageData) : null;
                                List<BogeyPose> bogeys = bogeyPoses(train, carriageData, level.dimension());
                                var anchor = dimensional.positionAnchor;
                                Pose pose = new Pose(level.dimension(), anchor.x, anchor.y, anchor.z,
                                        (byte) -1, 0.0f, yaw, pitch, initialYaw(carriageData), null, true,
                                        serverLight(level, BlockPos.containing(anchor)), bogeys, now);
                                Track track = publish(id, pose, signature, blocks, info);
                                if (resolve && track.blocks == null) track.blocksFailedAt = now;
                                if (readBogeys) track.bogeysReadAt = now;
                            }
                        }
                    } finally {
                        PENDING.set(false);
                    }
                });
            }

            long now = System.nanoTime();
            long nowMs = System.currentTimeMillis();
            TRACKS.entrySet().removeIf(entry -> {
                Track track = entry.getValue();
                Pose current = track.current;
                if (current == null || now - current.receivedNanos() > 1_500_000_000L) return true;
                if (!mc.level.dimension().equals(current.dimension())) return false;
                Pose previous = track.previous == null ? current : track.previous;
                float amount = Math.max(0.0f, Math.min(1.0f,
                        (float) (now - current.receivedNanos()) / track.intervalNanos));
                double x = net.minecraft.util.Mth.lerp(amount, previous.x(), current.x());
                double y = net.minecraft.util.Mth.lerp(amount, previous.y(), current.y());
                double z = net.minecraft.util.Mth.lerp(amount, previous.z(), current.z());
                Snapshot snapshot = snapshots.get(entry.getKey());
                if (!seen.contains(entry.getKey())) {
                    double dx = x - camera.x;
                    double dy = y - camera.y;
                    double dz = z - camera.z;
                    double max = distanceFor(current.train()) + 32.0;
                    if (dx * dx + dy * dy + dz * dz > max * max) {
                        // Too far to draw: keep the track, build nothing. A snapshot it already has is moved here
                        // so the range check in tick() unloads its mesh instead of drawing it at a stale position
                        if (snapshot != null) {
                            snapshot.x = x;
                            snapshot.y = y;
                            snapshot.z = z;
                        }
                        return false;
                    }
                }
                if (snapshot == null) {
                    snapshot = new Snapshot();
                    snapshots.put(entry.getKey(), snapshot);
                }
                if (current.train()) {
                    snapshot.remoteTrack = track;
                    snapshot.bogeyInfo = track.bogeyInfo;
                    snapshot.previousBogeys = track.previous == null ? current.bogeys() : track.previous.bogeys();
                    snapshot.currentBogeys = current.bogeys();
                    snapshot.bogeyReceivedNanos = current.receivedNanos();
                    snapshot.bogeyIntervalNanos = track.intervalNanos;
                }
                if (seen.contains(entry.getKey())) return false;
                boolean meshChanged = false;
                if (snapshot.mesh == null && snapshot.signature == track.signature) uploadLazy(snapshot);
                if (current.train() && track.blocks != null
                        && (snapshot.mesh == null || snapshot.signature != track.signature)) {
                    DistantMesh.Built built = bakeRemote(track.blocks);
                    if (built.mesh() != null) {
                        if (snapshot.mesh != null) snapshot.mesh.free();
                        snapshot.mesh = built.mesh();
                        snapshot.meshBytes = built.bytes();
                        snapshot.signature = track.signature;
                        snapshot.train = true;
                        meshChanged = true;
                    }
                }
                snapshot.x = x;
                snapshot.y = y;
                snapshot.z = z;
                if (current.train()) {
                    float yaw = previous.yaw() + net.minecraft.util.Mth.wrapDegrees(
                            current.yaw() - previous.yaw()) * amount;
                    float pitch = net.minecraft.util.Mth.lerp(amount, previous.pitch(), current.pitch());
                    snapshot.local.identity().translate(0.0f, 0.5f, 0.0f)
                            .rotateY((float) Math.toRadians(-yaw))
                            .rotateZ((float) Math.toRadians(pitch))
                            .rotateY((float) Math.toRadians(current.initialYaw()))
                            .translate(-0.5f, -0.5f, -0.5f);
                } else if (current.matrix() != null) {
                    snapshot.local.set(current.matrix());
                } else {
                    float angle = previous.angle() + net.minecraft.util.Mth.wrapDegrees(
                            current.angle() - previous.angle()) * amount;
                    snapshot.local.identity().translate(0.5f, 0.5f, 0.5f);
                    switch (current.axis()) {
                        case 0 -> snapshot.local.rotateX((float) Math.toRadians(angle));
                        case 1 -> snapshot.local.rotateY((float) Math.toRadians(angle));
                        default -> snapshot.local.rotateZ((float) Math.toRadians(angle));
                    }
                    snapshot.local.translate(-0.5f, -0.5f, -0.5f);
                }
                snapshot.train = current.train();
                snapshot.light = current.light();
                snapshot.lastSeen = nowMs;
                if (meshChanged) {
                    INSTANCE.saveIfChanged(mc.level, entry.getKey(), snapshot);
                    snapshot.meshBytes = null;
                }
                return false;
            });
        }

        private static Track publish(UUID id, Pose pose, long signature, java.util.List<RemoteBlock> blocks,
                                    List<BogeyInfo> bogeyInfo) {
            return TRACKS.compute(id, (ignored, track) -> {
                if (track == null) track = new Track();
                if (track.current != null) {
                    track.previous = track.current;
                    track.intervalNanos = Math.max(50_000_000L,
                            Math.min(1_000_000_000L, pose.receivedNanos() - track.current.receivedNanos()));
                } else {
                    track.previous = pose;
                }
                track.current = pose;
                if (blocks != null && signature != track.signature) {
                    track.signature = signature;
                    track.blocks = blocks;
                }
                if (bogeyInfo != null) track.bogeyInfo = bogeyInfo;
                return track;
            });
        }

        static UUID carriageId(UUID trainId, int carriageIndex) {
            return CARRIAGE_IDS.computeIfAbsent(new CarriageKey(trainId, carriageIndex), key ->
                    UUID.nameUUIDFromBytes((key.trainId() + ":" + key.index())
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }

        private static List<BogeyInfo> bogeyInfo(com.simibubi.create.content.trains.entity.Carriage carriage) {
            var result = new java.util.ArrayList<BogeyInfo>(2);
            addBogeyInfo(carriage.bogeys.getFirst(), result);
            if (carriage.isOnTwoBogeys()) addBogeyInfo(carriage.bogeys.getSecond(), result);
            return List.copyOf(result);
        }

        private static void addBogeyInfo(com.simibubi.create.content.trains.entity.CarriageBogey bogey,
                                         java.util.List<BogeyInfo> result) {
            var style = bogey.getStyle();
            var size = bogey.getSize();
            result.add(new BogeyInfo(style.id, size.id(),
                    bogey.bogeyData == null ? new CompoundTag() : bogey.bogeyData.copy()));
        }

        private static List<BogeyPose> bogeyPoses(com.simibubi.create.content.trains.entity.Train train,
                                                   com.simibubi.create.content.trains.entity.Carriage carriage,
                                                   ResourceKey<Level> dimension) {
            if (train.derailed || train.graph == null) return List.of();
            var result = new java.util.ArrayList<BogeyPose>(2);
            if (!addBogeyPose(train, carriage.bogeys.getFirst(), dimension, result)) return List.of();
            if (carriage.isOnTwoBogeys()
                    && !addBogeyPose(train, carriage.bogeys.getSecond(), dimension, result)) return List.of();
            return List.copyOf(result);
        }

        private static boolean addBogeyPose(com.simibubi.create.content.trains.entity.Train train,
                                             com.simibubi.create.content.trains.entity.CarriageBogey bogey,
                                             ResourceKey<Level> dimension, java.util.List<BogeyPose> result) {
            var leading = bogey.leading();
            var trailing = bogey.trailing();
            if (leading.edge == null || trailing.edge == null || !dimension.equals(bogey.getDimension())) return false;
            var first = leading.getPosition(train.graph);
            var second = trailing.getPosition(train.graph);
            var anchor = first.add(second).scale(0.5);
            double dx = first.x - second.x;
            double dy = first.y - second.y;
            double dz = first.z - second.z;
            float yRot = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) + 90.0f;
            float xRot = (float) (Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * (180.0 / Math.PI));
            result.add(new BogeyPose(anchor.x, anchor.y, anchor.z, -yRot, xRot, bogey.isUpsideDown()));
            return true;
        }

        private static java.lang.reflect.Field serializedEntity;

        private static com.simibubi.create.content.contraptions.Contraption resolveContraption(
                net.minecraft.server.level.ServerLevel level,
                com.simibubi.create.content.trains.entity.Carriage carriage) {
            try {
                var entity = carriage.anyAvailableEntity();
                if (entity != null && entity.getContraption() != null) return entity.getContraption();
                CompoundTag serialized = serializedEntity(carriage);
                if (serialized == null || !serialized.contains("Contraption")) return null;
                return com.simibubi.create.content.contraptions.Contraption.fromNBT(
                        level, serialized.getCompound("Contraption"), false);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static float initialYaw(com.simibubi.create.content.trains.entity.Carriage carriage) {
            try {
                var entity = carriage.anyAvailableEntity();
                if (entity != null) return entity.getInitialYaw();
                CompoundTag serialized = serializedEntity(carriage);
                if (serialized != null && serialized.contains("InitialOrientation")) {
                    return net.minecraft.core.Direction.valueOf(serialized.getString("InitialOrientation")
                            .toUpperCase(java.util.Locale.ROOT)).toYRot();
                }
            } catch (Throwable ignored) {}
            return 0;
        }

        private static CompoundTag serializedEntity(com.simibubi.create.content.trains.entity.Carriage carriage)
                throws ReflectiveOperationException {
            if (serializedEntity == null) {
                serializedEntity = com.simibubi.create.content.trains.entity.Carriage.class
                        .getDeclaredField("serialisedEntity");
                serializedEntity.setAccessible(true);
            }
            return (CompoundTag) serializedEntity.get(carriage);
        }

        private static int serverLight(net.minecraft.server.level.ServerLevel level, BlockPos pos) {
            BlockPos sample = pos.above();
            int block = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, sample);
            int sky = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, sample);
            return block << 4 | sky << 20;
        }

        static void clear() {
            TRACKS.clear();
            CARRIAGE_IDS.clear();
            ticks = 0;
        }
    }

    private void clear() {
        this.dimension = null;//Whatever comes next is read from disk again, also after the option was off for a while
        this.restoring = null;
        this.seen.clear();
        IntegratedContraptionTracker.clear();
        DistantBogeyMeshes.clear();
        for (Snapshot snapshot : this.snapshots.values()) {
            if (snapshot.mesh != null) snapshot.mesh.free();
        }
        this.snapshots.clear();
        this.savedSignatures.clear();
    }
}
