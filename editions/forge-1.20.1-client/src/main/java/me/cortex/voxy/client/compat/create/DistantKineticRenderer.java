package me.cortex.voxy.client.compat.create;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import dev.engine_room.flywheel.api.instance.Instance;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBlockShader;
import me.cortex.voxy.client.compat.distant.DistantMesh;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.function.Consumer;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantKineticRenderer implements LodPipelineHooks.Renderer {
    public static final DistantKineticRenderer INSTANCE = new DistantKineticRenderer();
    private static final ThreadLocal<Boolean> CAPTURING = ThreadLocal.withInitial(() -> false);
    private final Long2ObjectOpenHashMap<Snapshot> snapshots = new Long2ObjectOpenHashMap<>();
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

    private record Snapshot(int x, int y, int z, int stateHash, DistantMesh mesh) {}

    private static final class FlywheelState {
        Object visual;
        boolean hidden;
    }

    private DistantKineticRenderer() {}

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
            this.restore(mc.level);
        }
        int radius = mc.options.getEffectiveRenderDistance() + 1;
        int side = radius * 2 + 1;
        int centerX = BlockPos.containing(mc.gameRenderer.getMainCamera().getPosition()).getX() >> 4;
        int centerZ = BlockPos.containing(mc.gameRenderer.getMainCamera().getPosition()).getZ() >> 4;
        for (int i = 0; i < 8; i++) {
            int index = this.scanCursor++ % (side * side);
            int cx = centerX + index % side - radius;
            int cz = centerZ + index / side - radius;
            LevelChunk chunk = mc.level.getChunkSource().getChunk(cx, cz, false);
            if (chunk != null) this.captureChunk(mc.level, chunk, false);
        }
        var camera = mc.gameRenderer.getMainCamera().getPosition();
        double max = (VoxyConfig.CONFIG.distantKineticMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantKineticMaxChunks * 16.0) + 32.0;
        double maxSq = max * max;
        this.snapshots.long2ObjectEntrySet().removeIf(entry -> {
            Snapshot snapshot = entry.getValue();
            double dx = snapshot.x - camera.x;
            double dy = snapshot.y - camera.y;
            double dz = snapshot.z - camera.z;
            if (dx * dx + dy * dy + dz * dz <= maxSq) return false;
            snapshot.mesh.free();
            return true;
        });
        this.syncFlywheelVisibility(mc);
    }

    @SubscribeEvent
    public void chunkUnload(ChunkEvent.Unload event) {
        var mc = Minecraft.getInstance();
        if (mc.level != null && event.getLevel() == mc.level && event.getChunk() instanceof LevelChunk chunk) {
            this.captureChunk(mc.level, chunk, true);
        }
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clear();
        this.dimension = null;
    }

    private void captureChunk(ClientLevel level, LevelChunk chunk, boolean unloading) {
        var present = unloading ? null : new LongOpenHashSet();
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (!(blockEntity instanceof KineticBlockEntity kinetic)) continue;
            long key = kinetic.getBlockPos().asLong();
            if (present != null) present.add(key);
            int stateHash = kinetic.getBlockState().hashCode();
            Snapshot old = this.snapshots.get(key);
            if (old != null && old.stateHash == stateHash) continue;
            DistantMesh.Built built = capture(kinetic);
            if (built.mesh() == null) continue;
            if (old != null) old.mesh.free();
            var pos = kinetic.getBlockPos();
            this.snapshots.put(key, new Snapshot(pos.getX(), pos.getY(), pos.getZ(), stateHash, built.mesh()));
            CreateSnapshotStore.saveKinetic(level, new CreateSnapshotStore.Kinetic(
                    key, pos.getX(), pos.getY(), pos.getZ(), stateHash, built.bytes()));
        }
        if (present != null) {
            int cx = chunk.getPos().x;
            int cz = chunk.getPos().z;
            this.snapshots.long2ObjectEntrySet().removeIf(entry -> {
                Snapshot snapshot = entry.getValue();
                if ((snapshot.x >> 4) != cx || (snapshot.z >> 4) != cz || present.contains(entry.getLongKey())) return false;
                snapshot.mesh.free();
                CreateSnapshotStore.removeKinetic(level, entry.getLongKey());
                return true;
            });
        }
    }

    @SuppressWarnings("unchecked")
    private static DistantMesh.Built capture(KineticBlockEntity kinetic) {
        var dispatcher = Minecraft.getInstance().getBlockEntityRenderDispatcher();
        var renderer = dispatcher.getRenderer(kinetic);
        if (renderer == null) return new DistantMesh.Built(null, null);
        var builder = new DistantMesh.Builder();
        int light = LevelRenderer.getLightColor(kinetic.getLevel(), kinetic.getBlockPos());
        int blockLight = light & 0xFFFF;
        int skyLight = light >>> 16 & 0xFFFF;
        var capture = new DistantVertexCapture(builder, true, blockLight, skyLight);
        CAPTURING.set(true);
        try {
            ((net.minecraft.client.renderer.blockentity.BlockEntityRenderer<KineticBlockEntity>) renderer)
                    .render(kinetic, 1.0f, new PoseStack(), capture, light, OverlayTexture.NO_OVERLAY);
        } catch (Throwable ignored) {
        } finally {
            CAPTURING.set(false);
        }
        return builder.buildPersistent();
    }

    private void restore(ClientLevel level) {
        int restored = 0;
        for (var stored : CreateSnapshotStore.loadKinetics(level)) {
            DistantMesh mesh = DistantMesh.fromBytes(stored.mesh());
            if (mesh == null) continue;
            Snapshot old = this.snapshots.put(stored.key(), new Snapshot(
                    stored.x(), stored.y(), stored.z(), stored.stateHash(), mesh));
            if (old != null) old.mesh.free();
            restored++;
        }
        if (restored != 0) me.cortex.voxy.common.Logger.info("Restored " + restored + " Create kinetic LOD snapshot(s)");
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        var mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(this.dimension)
                || !VoxyConfig.CONFIG.distantKinetics || this.snapshots.isEmpty()) return;
        double min = Math.max(16.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double minSq = min * min;
        double max = VoxyConfig.CONFIG.distantKineticMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantKineticMaxChunks * 16.0;
        double maxSq = max * max;
        boolean bound = false;
        Matrix4f transform = new Matrix4f();
        pipeline.setupAndBindOpaque(viewport);
        for (Snapshot snapshot : this.snapshots.values()) {
            double dx = snapshot.x - viewport.cameraX;
            double dy = snapshot.y - viewport.cameraY;
            double dz = snapshot.z - viewport.cameraZ;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            if (distanceSq < minSq || distanceSq > maxSq) continue;
            if (!bound) {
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
                bound = true;
            }
            transform.set(viewport.MVP).translate((float) dx, (float) dy, (float) dz);
            DistantBlockShader.uploadTransform(transform);
            snapshot.mesh.draw();
        }
        if (bound) {
            glBindVertexArray(0);
            glUseProgram(0);
            glStencilFunc(GL_EQUAL, 1, me.cortex.voxy.client.core.AbstractRenderPipeline.STENCIL_DRAW_MASK);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        }
    }

    private void clear() {
        this.restoreFlywheelVisibility();
        for (Snapshot snapshot : this.snapshots.values()) snapshot.mesh.free();
        this.snapshots.clear();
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
        for (var entry : this.snapshots.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            var visual = storage.visualAtPos(key);
            if (visual == null) {
                this.flywheelStates.remove(key);
                continue;
            }
            Snapshot snapshot = entry.getValue();
            // Same test as shouldCullLive, without the BlockPos
            double dx = snapshot.x + 0.5 - camera.x;
            double dy = snapshot.y + 0.5 - camera.y;
            double dz = snapshot.z + 0.5 - camera.z;
            boolean hidden = dx * dx + dy * dy + dz * dz > reachSq;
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
        // Snapshots that were dropped no longer hide their live visual
        if (!this.flywheelStates.isEmpty()) {
            var iterator = this.flywheelStates.long2ObjectEntrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (this.snapshots.containsKey(entry.getLongKey())) continue;
                showIfSame(storage, entry.getLongKey(), entry.getValue());
                iterator.remove();
            }
        }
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
