package me.cortex.voxy.client.mixin.sodium;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.ChunkLeaveIngest;
import me.cortex.voxy.client.ICheekyClientChunkCache;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager;
import me.jellysquid.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import me.jellysquid.mods.sodium.client.render.chunk.map.ChunkTrackerHolder;
//? if 1.21.1
//import me.jellysquid.mods.sodium.client.render.chunk.translucent_sorting.SortBehavior;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSectionManager.class, remap = false)
public class MixinRenderSectionManager {
    @Unique
    private static final boolean BOBBY_INSTALLED = VoxyCommon.getPlatformUtil().isModLoaded("bobby");

    @Shadow(aliases = "world") @Final private ClientLevel level;

    @Shadow @Final private ChunkBuilder builder;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void voxy$resetChunkTracker(
        ClientLevel level,
        int renderDistance,
        //? if 1.21.1
        //SortBehavior sortBehavior,
        CommandList commandList,
        CallbackInfo ci
    ) {
        if (level.levelRenderer != null) {
            var system = ((IGetVoxyRenderSystem)(level.levelRenderer)).voxy$getRenderSystem();
            if (system != null && system.chunkBoundRenderer != null) {
                system.chunkBoundRenderer.reset();
            }
        }
        this.bottomSectionY = this.level.getMinBuildHeight()>>4;
    }

    @Inject(method = "onChunkRemoved", at = @At("HEAD"))
    private void voxy$injectIngest(int x, int z, CallbackInfo ci) {
        //Fallback only: by now ClientChunkCache.drop has normally cleared the slot, so the chunk is ingested when it leaves
        // the cache instead (ChunkLeaveIngest); skip the ones already ingested there
        if (VoxyConfig.CONFIG.ingestEnabled && !BOBBY_INSTALLED
                && !ChunkLeaveIngest.consume(this.level, ChunkPos.asLong(x, z))) {
            var cccm = (ICheekyClientChunkCache)this.level.getChunkSource();
            if (cccm != null) {
                var chunk = cccm.voxy$cheekyGetChunk(x, z);
                if (chunk != null) {
                    VoxelIngestService.tryAutoIngestChunk(chunk);
                }
            }
        }
    }


    @Inject(method = "onChunkAdded", at = @At("HEAD"))
    private void voxy$ingestOnAdd(int x, int z, CallbackInfo ci) {
        if (this.level.levelRenderer != null && VoxyConfig.CONFIG.ingestEnabled) {
            var cccm = this.level.getChunkSource();
            if (cccm != null) {
                var chunk = cccm.getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk != null) {
                    VoxelIngestService.tryAutoIngestChunk(chunk);
                }
            }
        }
    }

    /*
    @Inject(method = "onChunkRemoved", at = @At("HEAD"))
    private void voxy$trackChunkRemove(int x, int z, CallbackInfo ci) {
        if (this.level.worldRenderer != null) {
            var system = ((IGetVoxyRenderSystem)(this.level.worldRenderer)).getVoxyRenderSystem();
            if (system != null) {
                system.chunkBoundRenderer.removeSection(ChunkPos.toLong(x, z));
            }
        }
    }*/

    //1.47.4: a flag, not a sentinel: ChunkPos.asLong(-1, -1) is -1, so chunk (-1,-1) asked first read status 0
    @Unique private boolean cachedChunkValid;
    @Unique private long cachedChunkPos;
    @Unique private int cachedChunkStatus;
    @Unique private int bottomSectionY;

    // Single Stonecutter-driven redirect: annotation target, return type, and final return are generated
    // based on the `1.21.1` flag so we only keep one copy of the body.
    //? if 1.21.1 {
    /*@WrapOperation(method = "updateSectionInfo", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setInfo(Lme/jellysquid/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)Z"))
    *///? } else {
    @WrapOperation(method = "updateSectionInfo", at = @At(value = "INVOKE", target = "Lme/jellysquid/mods/sodium/client/render/chunk/RenderSection;setInfo(Lme/jellysquid/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)V"))
    //? }
    //? if 1.21.1 {
    /*private boolean
    *///? } else {
    private void
    //? }
    voxy$updateOnUpload(RenderSection instance, BuiltSectionInfo info,
        //? if 1.21.1 {
        /*Operation<Boolean> original
        *///? } else {
        Operation<Void> original
        //? }
    ) {
        //LOD image reuse: vanilla terrain changed. Only a section on screen can change the image (its depth masks LODs),
        // so farms and machines behind the camera or out of sight no longer force a full LOD redraw every frame
        if (ChunkBoundRenderer.isVisibleSection(instance.getChunkX(), instance.getChunkY(), instance.getChunkZ())) {
            me.cortex.voxy.client.core.AbstractRenderPipeline.vanillaTerrainEpoch++;
        }
        boolean wasBuilt = instance.getFlags() != 0;
        int flags = instance.getFlags();
        original.call(instance, info);
        if (wasBuilt != (instance.getFlags() != 0)) {
            me.cortex.voxy.client.core.AbstractRenderPipeline.vanillaTerrainEpoch++;//appeared or vanished: always
        }
        if (wasBuilt == (instance.getFlags() != 0)) { // Only want to do stuff on change
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }
        }

        flags |= instance.getFlags();
        if (flags == 0) // Only process things with stuff
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }

        VoxyRenderSystem system = ((IGetVoxyRenderSystem) (this.level.levelRenderer)).voxy$getRenderSystem();
        if (system == null) {
            //? if 1.21.1 {
            /*return true;
            *///? } else {
            return;
            //? }
        }
        int x = instance.getChunkX(), y = instance.getChunkY(), z = instance.getChunkZ();

        if (wasBuilt && VoxyConfig.CONFIG.ingestEnabled) {
            var tracker = ((AccessorChunkTracker) ChunkTrackerHolder.get(this.level)).getChunkStatus();
            //in theory the cache value could be wrong but is so soso unlikely and at worst means we either duplicate ingest a chunk
            // which... could be bad ;-; or we dont ingest atall which is ok!
            long key = ChunkPos.asLong(x, z);
            if (!this.cachedChunkValid || key != this.cachedChunkPos) {
                this.cachedChunkValid = true;
                this.cachedChunkPos = key;
                this.cachedChunkStatus = tracker.getOrDefault(key, 0);
            }
            if (this.cachedChunkStatus == 3) { //If this chunk still has surrounding chunks
                var cccm = this.level.getChunkSource();
                //var chunk = ((ICheekyClientChunkCache)cccm).voxy$cheekyGetChunk(x, z);
                //Dont thinks need to use cheekyGetChunk here as thats handled by the inject into head of onChunkRemoved
                // but only ingest if the chunkstatus is full and exists
                var chunk = cccm.getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk != null) {
                    var section = chunk.getSection(y - this.bottomSectionY);
                    var lp = this.level.getLightEngine();

                    var csp = SectionPos.of(x, y, z);
                    var blp = lp.getLayerListener(LightLayer.BLOCK).getDataLayerData(csp);
                    var slp = lp.getLayerListener(LightLayer.SKY).getDataLayerData(csp);

                    //Note: we dont do this check and just blindly ingest, it shouldbe ok :tm:
                    //if (blp != null || slp != null)
                    VoxelIngestService.rawIngest(system.getEngine(), section, x, y, z, blp == null ? null : blp.copy(), slp == null ? null : slp.copy());
                }
            }
        }

        long pos = ChunkBoundRenderer.sectionKey(x, y, z);
        if (system.chunkBoundRenderer != null) {
            if (wasBuilt) {//Remove
                //TODO: on chunk remove do ingest if is surrounded by built chunks (or when the tracker says is ok)

                system.chunkBoundRenderer.removeSection(pos);
            } else {//Add
                system.chunkBoundRenderer.addSection(pos);
            }
        }
        //? if 1.21.1 {
        /*return true;
        *///? } else {
        return;
        //? }
    }
}
