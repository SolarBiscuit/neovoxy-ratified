package me.cortex.voxy.client;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;

/**
 * Batches client side block-change reingests. Explosions, /fill or drills can mark the same section dirty
 * thousands of times per tick; instead of copying light and queueing a full section ingest per block, the
 * dirty sections are collected here and each one is ingested once at the end of the client tick.
 * Only touched from the client thread.
 */
public final class ClientSectionReingest {
    private static final LongOpenHashSet PENDING = new LongOpenHashSet();
    private static ClientLevel pendingLevel;

    static {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent.class, ClientSectionReingest::onClientTick);
    }

    private ClientSectionReingest() {}

    public static void markDirty(ClientLevel level, long sectionPos) {
        var mc = Minecraft.getInstance();
        if (!mc.isSameThread()) {
            mc.execute(() -> markDirty(level, sectionPos));
            return;
        }
        if (pendingLevel != level) {
            PENDING.clear();
            pendingLevel = level;
        }
        PENDING.add(sectionPos);
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (PENDING.isEmpty()) return;
        var level = pendingLevel;
        long[] sections = PENDING.toLongArray();
        PENDING.clear();
        pendingLevel = null;
        try {
            flush(level, sections);
        } catch (Exception e) {
            Logger.error("Failed to reingest dirty sections", e);
        }
    }

    private static void flush(ClientLevel level, long[] sections) {
        if (level == null || level != Minecraft.getInstance().level) return;
        if (VoxyCommon.getInstance() == null) return;
        if (!VoxyConfig.CONFIG.ingestEnabled) return;//Only ingest if setting enabled

        var wi = WorldIdentifier.of(level);
        if (wi == null) {
            return;
        }

        int bottomSectionY = level.getMinBuildHeight()>>4;
        var lp = level.getLightEngine();
        for (long key : sections) {
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            //Is not using voxy$cheekyGetChunk as dont think is need
            var chunk = level.getChunk(sx, sz, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }
            int idx = sy - bottomSectionY;
            if (idx < 0 || idx >= chunk.getSections().length) {
                continue;
            }
            var section = chunk.getSection(idx);
            var csp = SectionPos.of(key);

            //Light is copied once per section here instead of once per changed block
            var blp = lp.getLayerListener(LightLayer.BLOCK).getDataLayerData(csp);
            var slp = lp.getLayerListener(LightLayer.SKY).getDataLayerData(csp);

            VoxelIngestService.rawIngest(wi, section, sx, sy, sz, blp == null ? null : blp.copy(), slp == null ? null : slp.copy());
        }
    }
}
