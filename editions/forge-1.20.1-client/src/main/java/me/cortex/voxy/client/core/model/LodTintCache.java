package me.cortex.voxy.client.core.model;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.concurrent.ConcurrentHashMap;

/**
 * LOD biome tints must never evaluate Polytone ColorResolvers on the bakery thread.
 * Java 25 + ZGC makes that race with Xenon meshing deterministic ({@code POS_Y} unset).
 * Sample the original ColorResolver on the client thread and cache successful results.
 */
public final class LodTintCache {
    private static final ConcurrentHashMap<Key, Integer> RESOLVER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Key, Integer> STATE_CACHE = new ConcurrentHashMap<>();

    private LodTintCache() {
    }

    public static void clear() {
        RESOLVER_CACHE.clear();
        STATE_CACHE.clear();
        me.cortex.voxy.client.compat.polytone.PolytoneFoliageCompat.clear();
    }

    public static BlockPos samplePos() {
        var level = Minecraft.getInstance().level;
        int y = 80;
        if (level != null) {
            int min = level.getMinBuildHeight();
            int max = Math.max(min + 1, level.getMaxBuildHeight()) - 1;
            y = Mth.clamp(Math.max(level.getSeaLevel(), 80), min, max);
        }
        return new BlockPos(0, y, 0);
    }

    public static boolean isWaterTint(BlockState state) {
        if (state == null) {
            return false;
        }
        FluidState fluid = state.getFluidState();
        return (!fluid.isEmpty() && fluid.is(FluidTags.WATER))
                || (state.getBlock() instanceof LiquidBlock && fluid.is(FluidTags.WATER));
    }

    public static int vanillaTint(BlockState state, Biome biome) {
        if (biome == null) {
            return 0xFFFFFF;
        }
        if (isWaterTint(state)) {
            return biome.getWaterColor();
        }
        if (state.is(BlockTags.LEAVES) || state.getBlock() instanceof LeavesBlock) {
            return biome.getFoliageColor();
        }
        return biome.getGrassColor(0, 0);
    }

    public static int blockTint(ColorResolver resolver, Biome biome, BlockState state) {
        if (resolver == null || biome == null) {
            return vanillaTint(state, biome);
        }
        Key key = new Key(resolver, biome);
        Integer cached = RESOLVER_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        int fallback = vanillaTint(state, biome);
        if (!RenderSystem.isOnRenderThread()) {
            return fallback;
        }
        Integer sampled = sampleResolverOnClientThread(resolver, biome,
                isWaterTint(state) && me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.enabled());
        if (sampled == null) {
            return fallback;
        }
        RESOLVER_CACHE.put(key, sampled);
        return sampled;
    }

    public static int stateTint(BlockState state, Biome biome, int fallback) {
        if (state == null || biome == null) {
            return fallback;
        }
        Key key = new Key(state, biome);
        Integer cached = STATE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        if (RenderSystem.isOnRenderThread()) {
            STATE_CACHE.put(key, fallback);
        }
        return fallback;
    }

    public static void rememberStateTint(BlockState state, Biome biome, int colour) {
        if (state == null || biome == null) {
            return;
        }
        STATE_CACHE.put(new Key(state, biome), colour);
    }

    public static int worldHeight() {
        var level = Minecraft.getInstance().level;
        return level != null ? level.getHeight() : 384;
    }

    public static int worldMinY() {
        var level = Minecraft.getInstance().level;
        return level != null ? level.getMinBuildHeight() : -64;
    }

    public static void primePolytoneY() {
        primePolytoneY(samplePos(), BiomeColors.FOLIAGE_COLOR_RESOLVER);
    }

    private static void primePolytoneY(BlockPos pos, ColorResolver registeredResolver) {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        try {
            // Only registered resolvers have a BlockTintCache. A synthetic lambda NPEs.
            level.getBlockTint(pos, registeredResolver);
        } catch (Throwable ignored) {
        }
    }

    private static Integer sampleResolverOnClientThread(ColorResolver resolver, Biome biome, boolean waterHeight) {
        //Water texture pack compat: height-dependent water colormaps (Environmental Water) are sampled where the water
        // is (sea level), not at the generic LOD tint height
        BlockPos pos = waterHeight
                ? me.cortex.voxy.client.compat.environmentalwater.EnvironmentalWaterCompat.waterSamplePos()
                : samplePos();
        try {
            if (waterHeight) {
                primePolytoneY(pos, BiomeColors.WATER_COLOR_RESOLVER);
            }
            // Keep the LOD biome. ClientLevel.getBlockTint only accepts resolvers
            // already in tintCaches (vanilla grass/foliage/water or a Polytone Colormap).
            return resolver.getColor(biome, pos.getX(), pos.getZ());
        } catch (Throwable t) {
            Logger.warn("LOD Polytone tint sample failed; using vanilla biome colour", t);
            return null;
        } finally {
            if (waterHeight) {
                primePolytoneY();
            }
        }
    }

    /**
     * A resolver or block state with a biome, compared by identity. 1.48.0 (M29): the key was their two identity hash
     * codes in a long; those are 31 bits (25 in some JVMs) and not unique, and a clash gave a block another one's colour.
     */
    private record Key(Object source, Biome biome) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && key.source == this.source && key.biome == this.biome;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this.source) * 31 + System.identityHashCode(this.biome);
        }
    }
}
