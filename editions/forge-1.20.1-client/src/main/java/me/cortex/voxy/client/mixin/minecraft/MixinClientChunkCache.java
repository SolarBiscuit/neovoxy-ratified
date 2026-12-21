package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.ChunkLeaveIngest;
import me.cortex.voxy.client.ICheekyClientChunkCache;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import org.jetbrains.annotations.Nullable;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientChunkCache.class)
public class MixinClientChunkCache implements ICheekyClientChunkCache {
    @Unique
    private static final boolean BOBBY_INSTALLED = VoxyCommon.getPlatformUtil().isModLoaded("bobby");

    @Shadow
    private volatile ClientChunkCache.Storage storage;

    @Shadow @Final
    ClientLevel level;

    @Override
    public @Nullable LevelChunk voxy$cheekyGetChunk(int x, int z) {
        //This doesnt do the in range check stuff, it just gets the chunk at all costs
        //1.47.4: one read of the volatile field; updateViewRadius can swap it between getIndex and getChunk
        var storage = this.storage;
        var chunk = storage.getChunk(storage.getIndex(x, z));
        if (chunk == null) {
            return null;
        }
        //Verify that the position of the chunk is the same as the requested position
        if (chunk.getPos().x == x && chunk.getPos().z == z) {
            return chunk;//The chunk is at the requested position
        }
        //Otherwise return null
        return null;
    }

    @Inject(method = "drop", at = @At("HEAD"))
    public void voxy$captureChunkBeforeUnload(
        //? if 1.20.1 {
        int x, int z,
        //?} else {
        /*ChunkPos pos,
        *///? }
        CallbackInfo ci) {
        if (VoxyConfig.CONFIG.ingestEnabled && BOBBY_INSTALLED) {
            var chunk = this.voxy$cheekyGetChunk(
            //? if 1.20.1 {
                x, z
            //?} else {
                /*pos.x, pos.z
            *///?}
            );
            if (chunk != null) {
                VoxelIngestService.tryAutoIngestChunk(chunk);
            }
        } else if (VoxyConfig.CONFIG.ingestEnabled) {
            //Ingest while the chunk is still in its slot and lit: Sodium's onChunkRemoved comes after drop cleared it
            // (see ChunkLeaveIngest). Out of the cache range drop does nothing, but the chunk may still sit in its slot
            //? if 1.20.1 {
            ChunkLeaveIngest.beginDrop(ChunkPos.asLong(x, z));
            ChunkLeaveIngest.ingestLeaving(this.level, this.voxy$cheekyGetChunk(x, z));
            //?} else {
            /*ChunkLeaveIngest.beginDrop(pos.toLong());
            ChunkLeaveIngest.ingestLeaving(this.level, this.voxy$cheekyGetChunk(pos.x, pos.z));
            *///?}
        }
    }

    @Inject(method = "drop", at = @At("RETURN"))
    private void voxy$endDrop(
        //? if 1.20.1 {
        int x, int z,
        //?} else {
        /*ChunkPos pos,
        *///? }
        CallbackInfo ci) {
        ChunkLeaveIngest.endDrop();
    }
}
