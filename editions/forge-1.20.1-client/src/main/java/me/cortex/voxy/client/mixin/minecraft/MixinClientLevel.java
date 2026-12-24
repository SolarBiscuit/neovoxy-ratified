package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.ChunkLeaveIngest;
import me.cortex.voxy.client.ClientSectionReingest;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class MixinClientLevel {
    @Unique
    private static final boolean BOBBY_INSTALLED = VoxyCommon.getPlatformUtil().isModLoaded("bobby");

    //A chunk whose cache slot is overwritten by a newly loaded chunk (the cache centre moved first: teleports, fast
    // flight) leaves without a drop that finds it; ingest it here while its light is still there. Chunks leaving
    // through ClientChunkCache.drop were ingested there already (see ChunkLeaveIngest)
    @Inject(method = "unload", at = @At("HEAD"))
    private void voxy$ingestOnUnload(LevelChunk chunk, CallbackInfo ci) {
        if (BOBBY_INSTALLED || chunk == null) return;
        if (ChunkLeaveIngest.isDropping(chunk.getPos().toLong())) return;
        ChunkLeaveIngest.ingestLeaving((ClientLevel)(Object)this, chunk);
    }

    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void voxy$injectIngestOnStateChange(BlockPos pos, BlockState old, BlockState updated, CallbackInfo cir) {
        if (old == updated) return;
        if (VoxyCommon.getInstance()==null) return;
        if (!VoxyConfig.CONFIG.ingestEnabled) return;//Only ingest if setting enabled
        ClientSectionReingest.markEdited((ClientLevel)(Object)this, SectionPos.asLong(pos));

        //TODO: is this _really_ needed, we should have enough processing power to not need todo it if its only a
        // block removal
        if (!updated.isAir()) return;

        int x = pos.getX()&15;
        int y = pos.getY()&15;
        int z = pos.getZ()&15;
        if (x == 0 || x==15 || y==0 || y==15 || z==0||z==15) {//Update if there is a statechange on the boarder
            //Deduplicated per section and ingested once at the end of the client tick
            ClientSectionReingest.markDirty((ClientLevel)(Object)this, SectionPos.asLong(pos.getX()>>4, pos.getY()>>4, pos.getZ()>>4));
        }
    }
}
