package me.cortex.voxy.client.core.beacon;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.compat.LodPipelineHooks;
import me.cortex.voxy.client.compat.distant.DistantBeamShader;
import me.cortex.voxy.client.compat.distant.DistantCulling;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.rendering.Viewport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;

public final class DistantBeaconRenderer implements LodPipelineHooks.Renderer {
    public static final DistantBeaconRenderer INSTANCE = new DistantBeaconRenderer();
    private static final float RADIUS = 0.12f;
    // Beacons stay remembered while out of block entity range; checked against the world this often
    private static final int VALIDATE_INTERVAL_TICKS = 20;
    private final Long2ObjectOpenHashMap<Beam> beams = new Long2ObjectOpenHashMap<>();
    private final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
    // Beams belong to this exact ClientLevel instance: a new world or dimension (even with the same key) starts empty
    private Level level;
    private int ticks;

    private record Segment(int bottom, int top, int rgb) {}
    private record Beam(int x, int y, int z, int signature, DistantMesh mesh) {}
    private DistantBeaconRenderer() {}

    public static void observe(BeaconBlockEntity beacon) { INSTANCE.observe0(beacon); }

    private void observe0(BeaconBlockEntity beacon) {
        Level current = beacon.getLevel();
        if (current == null) return;
        if (current != this.level) {
            this.clear();
            this.level = current;
        }
        var sections = beacon.getBeamSections();
        long key = beacon.getBlockPos().asLong();
        if (sections.isEmpty()) {
            free(this.beams.remove(key));
            return;
        }
        // Called every frame per visible beacon: compare the signature before building anything
        int signature = 1;
        for (var section : sections) {
            signature = 31 * signature + rgb(section.getColor());
            signature = 31 * signature + section.getHeight();
        }
        Beam old = this.beams.get(key);
        if (old != null && old.signature == signature) return;
        int y = beacon.getBlockPos().getY();
        int cursor = y + 1;
        List<Segment> segments = new ArrayList<>(sections.size());
        for (var section : sections) {
            int top = cursor + section.getHeight();
            segments.add(new Segment(cursor, top, rgb(section.getColor())));
            cursor = top;
        }
        DistantMesh mesh = bake(segments, y);
        free(old);
        var pos = beacon.getBlockPos();
        this.beams.put(key, new Beam(pos.getX(), y, pos.getZ(), signature, mesh));
    }

    private static int rgb(float[] color) {
        return channel(color[0]) << 16 | channel(color[1]) << 8 | channel(color[2]);
    }

    //1.48.0 (L7): clamped, a colour above 1 from another mod's glass spilled into the next channel
    private static int channel(float value) {
        return Math.max(0, Math.min(255, (int) (value * 255.0f)));
    }

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var mc = Minecraft.getInstance();
        if (mc.level != this.level) {
            // World left or switched: forget its beams (and the old level reference)
            this.clear();
            this.level = null;
            return;
        }
        if (this.beams.isEmpty() || ++this.ticks < VALIDATE_INTERVAL_TICKS) return;
        this.ticks = 0;
        var level = this.level;
        var iterator = this.beams.values().iterator();
        while (iterator.hasNext()) {
            Beam beam = iterator.next();
            // Only loaded chunks can prove the beacon is gone; unloaded ones are what distant beams are for
            if (!level.hasChunk(beam.x >> 4, beam.z >> 4)) continue;
            if (level.getBlockEntity(this.scratch.set(beam.x, beam.y, beam.z)) instanceof BeaconBlockEntity) continue;
            free(beam);
            iterator.remove();
        }
    }

    @SubscribeEvent
    public void logout(ClientPlayerNetworkEvent.LoggingOut event) {
        this.clear();
        this.level = null;
    }

    private final List<Beam> visible = new ArrayList<>();
    private final Matrix4f transform = new Matrix4f();

    @Override
    public boolean prepare(Viewport<?> viewport) {
        this.visible.clear();
        var mc = Minecraft.getInstance();
        if (this.beams.isEmpty() || mc.level == null || mc.level != this.level || !VoxyConfig.CONFIG.distantBeacons) return false;
        double vanilla = Math.min(256.0, mc.options.getEffectiveRenderDistance() * 16.0);
        double min = Math.max(16.0, vanilla - 8.0), minSq = min * min;
        double max = VoxyConfig.CONFIG.distantBeaconMaxChunks == 0
                ? VoxyConfig.CONFIG.getLodRenderDistanceBlocks()
                : VoxyConfig.CONFIG.distantBeaconMaxChunks * 16.0;
        double maxSq = max * max;
        for (Beam beam : this.beams.values()) {
            double dx = beam.x + 0.5 - viewport.cameraX;
            double dy = beam.y - viewport.cameraY;
            double dz = beam.z + 0.5 - viewport.cameraZ;
            double distanceSq = dx * dx + dz * dz;
            if (distanceSq < minSq || distanceSq > maxSq || beam.mesh == null
                    || DistantCulling.meshOutside(viewport, beam.mesh, dx, dy, dz)) continue;
            this.visible.add(beam);
        }
        return !this.visible.isEmpty();
    }

    @Override
    public void render(AbstractRenderPipeline pipeline, Viewport<?> viewport, int depthFunc) {
        if (this.visible.isEmpty()) return;
        Matrix4f transform = this.transform;
        pipeline.setupAndBindOpaque(viewport);
        DistantBeamShader.get().bind();
        DistantBeamShader.bindTextures(BeaconRenderer.BEAM_LOCATION);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(depthFunc);
        glDepthMask(false);
        glDisable(GL_CULL_FACE);
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE);
        for (Beam beam : this.visible) {
            transform.set(viewport.MVP).translate((float) (beam.x + 0.5 - viewport.cameraX),
                    (float) (beam.y - viewport.cameraY), (float) (beam.z + 0.5 - viewport.cameraZ));
            DistantBeamShader.uploadTransform(transform);
            beam.mesh.draw();
        }
        this.visible.clear();
        glBindVertexArray(0);
        glUseProgram(0);
    }

    private static DistantMesh bake(List<Segment> segments, int baseY) {
        var b = new DistantMesh.Builder();
        try {//1.47.6: freed on a throw
            for (Segment s : segments) {
                float y0 = s.bottom - baseY, y1 = s.top - baseY;
                side(b, -RADIUS, y0, -RADIUS, RADIUS, y1, -RADIUS, s.bottom, s.top, s.rgb, 2);
                side(b, RADIUS, y0, RADIUS, -RADIUS, y1, RADIUS, s.bottom, s.top, s.rgb, 3);
                side(b, RADIUS, y0, -RADIUS, RADIUS, y1, RADIUS, s.bottom, s.top, s.rgb, 4);
                side(b, -RADIUS, y0, RADIUS, -RADIUS, y1, -RADIUS, s.bottom, s.top, s.rgb, 5);
            }
            return b.build();
        } catch (Throwable t) {
            b.discard();
            throw t;
        }
    }

    private static void side(DistantMesh.Builder b, float x0, float y0, float z0,
                             float x1, float y1, float z1, float v0, float v1, int rgb, int face) {
        b.vertex(x0, y0, z0, 0, v0, rgb, face);
        b.vertex(x1, y0, z1, 1, v0, rgb, face);
        b.vertex(x1, y1, z1, 1, v1, rgb, face);
        b.vertex(x0, y1, z0, 0, v1, rgb, face);
    }

    private static void free(Beam beam) {
        if (beam != null && beam.mesh != null) beam.mesh.free();
    }

    private void clear() {
        for (Beam beam : this.beams.values()) free(beam);
        this.beams.clear();
        this.visible.clear();
        this.ticks = 0;
    }
}
