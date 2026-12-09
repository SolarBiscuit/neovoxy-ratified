package me.cortex.voxy.client.compat.polytone;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.world.level.block.Block;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional Polytone bridge so LOD leaf tints use pack colormaps (Rainbow's Foliage)
 * instead of vanilla {@code Biome.getFoliageColor}. No compile dependency on Polytone.
 */
public final class PolytoneFoliageCompat {
    private static final ConcurrentHashMap<Block, BlockColor> COLORMAP_CACHE = new ConcurrentHashMap<>();
    private static final BlockColor MISSING = (state, getter, pos, tint) -> -1;
    private static final BlockColor NOT_READY = (state, getter, pos, tint) -> -2;
    private static volatile boolean lookupFailed;
    //One immutable snapshot: clear() runs on the render thread while the bake thread looks colormaps up, and nulling
    // three separate fields under it turned a lookup into an NPE that disabled pack colormaps for the session
    private record Access(Field modifiersField, Object blockModifiers, Method getColormap) {}
    private static volatile Access access;

    private PolytoneFoliageCompat() {
    }

    public static boolean isActive() {
        return VoxyConfig.CONFIG.applyResourcePackLeaves
                && ModList.get().isLoaded("polytone")
                && !lookupFailed;
    }

    public static void clear() {
        COLORMAP_CACHE.clear();
        lookupFailed = false;
        access = null;
    }

    public static BlockColor colormapFor(Block block) {
        if (!isActive() || block == null) {
            return null;
        }
        BlockColor cached = COLORMAP_CACHE.get(block);
        if (cached != null) {
            return cached == MISSING ? null : cached;
        }
        BlockColor found = lookup(block);
        if (found == NOT_READY) {
            return null;
        }
        if (found != null) {
            COLORMAP_CACHE.put(block, found);
            return found;
        }
        COLORMAP_CACHE.put(block, MISSING);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static BlockColor lookup(Block block) {
        try {
            Access handles = ensureAccess();
            if (handles == null) {
                return null;
            }
            Map<Block, Object> modifiers = (Map<Block, Object>) handles.modifiersField().get(handles.blockModifiers());
            if (modifiers == null || modifiers.isEmpty()) {
                return NOT_READY;
            }
            Object modifier = modifiers.get(block);
            if (modifier == null) {
                return null;
            }
            Object colormap = handles.getColormap().invoke(modifier);
            return colormap instanceof BlockColor color ? color : null;
        } catch (Throwable t) {
            Logger.warn("Polytone leaf colormap lookup failed", t);
            lookupFailed = true;
            return null;
        }
    }

    private static Access ensureAccess() {
        Access current = access;
        if (current != null) {
            return current;
        }
        try {
            Class<?> polytone = Class.forName("net.mehvahdjukaar.polytone.Polytone");
            Object blockModifiers = polytone.getField("BLOCK_MODIFIERS").get(null);
            if (blockModifiers == null) {
                return null;
            }
            Field modifiersField = blockModifiers.getClass().getDeclaredField("modifiers");
            modifiersField.setAccessible(true);
            Class<?> modifierClz = Class.forName("net.mehvahdjukaar.polytone.block.BlockPropertyModifier");
            current = new Access(modifiersField, blockModifiers, modifierClz.getMethod("getColormap"));
            access = current;
            return current;
        } catch (Throwable t) {
            Logger.warn("Polytone is loaded but BLOCK_MODIFIERS is unavailable", t);
            lookupFailed = true;
            return null;
        }
    }
}
