package me.cortex.voxy.client.mixin.minecraft;

import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.core.Holder;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** Lets LOD tinting tell "no colour provider registered" (vanilla: untinted) from a provider returning -1. */
@Mixin(BlockColors.class)
public interface AccessorBlockColors {
    @Accessor("blockColors")
    Map<Holder.Reference<Block>, BlockColor> voxy$getBlockColors();
}
