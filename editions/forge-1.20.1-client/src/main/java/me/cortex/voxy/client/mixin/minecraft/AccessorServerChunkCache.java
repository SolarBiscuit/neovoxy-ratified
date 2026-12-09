package me.cortex.voxy.client.mixin.minecraft;

import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.CompletableFuture;

/**
 * NeoVoxy chunk generation requests chunks on the server thread. The public getChunkFuture blocks the server thread
 * (managedBlock) until the future completes there; the main-thread variant only schedules the load and returns.
 */
@Mixin(ServerChunkCache.class)
public interface AccessorServerChunkCache {
    @Invoker("getChunkFutureMainThread")
    CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> voxy$getChunkFutureMainThread(int x, int z, ChunkStatus status, boolean create);
}
