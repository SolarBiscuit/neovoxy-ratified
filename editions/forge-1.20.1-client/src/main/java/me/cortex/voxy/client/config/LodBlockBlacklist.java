package me.cortex.voxy.client.config;

import me.cortex.voxy.common.Logger;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Blocks that get no LOD model (they are drawn as air in LODs and on the Xaero LOD map), like Distant Horizons'
 * ignored-block list. For modded blocks whose LOD looks wrong. Entries in {@code lod_blacklist} in voxy-config.json:
 * <ul>
 *     <li>{@code modid:block} - one block (every state)</li>
 *     <li>{@code modid:*} - every block from a mod</li>
 *     <li>{@code #modid:tag} - every block in a block tag</li>
 * </ul>
 * Applied when models are baked, so changes need a renderer reload; saved LOD data is untouched.
 * <p>
 * Read from the render thread and the Xaero LOD scanner thread. Rules, the list they were parsed from and the decision
 * cache live in one immutable {@link Holder} that {@link #invalidate()} discards as a whole, so a lookup that raced an
 * invalidation can only write its stale answer into the discarded cache.
 */
public final class LodBlockBlacklist {
    private static volatile Holder holder;
    // Bumped by invalidate(); a holder built from a list read before the bump is never used again
    private static final AtomicInteger GENERATION = new AtomicInteger();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private LodBlockBlacklist() {
    }

    private record Rules(Set<ResourceLocation> blocks, Set<String> namespaces, List<TagKey<Block>> tags) {
        boolean isEmpty() {
            return this.blocks.isEmpty() && this.namespaces.isEmpty() && this.tags.isEmpty();
        }
    }

    /**
     * @param source   the config list instance the rules came from (replaced lists are noticed by identity)
     * @param snapshot the copy of that list the rules were parsed from
     */
    private record Holder(int generation, List<String> source, List<String> snapshot, Rules rules,
                          Map<Block, Boolean> cache) {
    }

    public static boolean isBlacklisted(BlockState state) {
        return state != null && isBlacklisted(state.getBlock());
    }

    public static boolean isBlacklisted(Block block) {
        Holder current = currentHolder();
        if (current == null || current.rules.isEmpty()) return false;
        Boolean cached = current.cache.get(block);
        if (cached != null) return cached;
        boolean result = matches(current.rules, block);
        current.cache.put(block, result);
        return result;
    }

    /** Drop cached decisions; call after editing the list in place or when tags reload. */
    public static void invalidate() {
        GENERATION.incrementAndGet();
        holder = null;
    }

    private static Holder currentHolder() {
        var config = VoxyConfig.CONFIG;
        List<String> list = config.lodBlacklist;
        if (!config.lodBlacklistEnabled || list == null || list.isEmpty()) return null;
        int generation = GENERATION.get();
        Holder current = holder;
        if (current != null && current.source == list && current.generation == generation) return current;
        List<String> snapshot;
        try {
            snapshot = new ArrayList<>(list);
        } catch (RuntimeException concurrentEdit) {
            // A command is editing the list right now; it invalidates afterwards, so the next lookup rebuilds
            return null;
        }
        current = new Holder(generation, list, snapshot, parse(snapshot), new ConcurrentHashMap<>());
        holder = current;
        return current;
    }

    private static Rules parse(List<String> entries) {
        Set<ResourceLocation> blocks = new HashSet<>();
        Set<String> namespaces = new HashSet<>();
        List<TagKey<Block>> tags = new ArrayList<>();
        for (String raw : entries) {
            if (raw == null) continue;
            String entry = raw.trim().toLowerCase(Locale.ROOT);
            if (entry.isEmpty()) continue;
            if (entry.startsWith("#")) {
                var id = ResourceLocation.tryParse(entry.substring(1));
                if (id != null) tags.add(TagKey.create(Registries.BLOCK, id));
                else warn(raw);
            } else if (entry.endsWith(":*")) {
                namespaces.add(entry.substring(0, entry.length() - 2));
            } else {
                var id = ResourceLocation.tryParse(entry);
                if (id != null) blocks.add(id);
                else warn(raw);
            }
        }
        return new Rules(blocks, namespaces, tags);
    }

    private static boolean matches(Rules current, Block block) {
        var id = BuiltInRegistries.BLOCK.getKey(block);
        if (id != null && (current.blocks.contains(id) || current.namespaces.contains(id.getNamespace()))) return true;
        if (!current.tags.isEmpty()) {
            var state = block.defaultBlockState();
            for (var tag : current.tags) {
                try {
                    if (state.is(tag)) return true;
                } catch (IllegalStateException tagsNotBound) {
                    return false;
                }
            }
        }
        return false;
    }

    private static void warn(String entry) {
        if (WARNED.add(entry)) Logger.warn("Ignoring invalid LOD blacklist entry '" + entry + "' (use modid:block, modid:* or #modid:tag)");
    }

    /** Normalises a user entry; returns null when it is not a valid id, namespace wildcard or tag. */
    public static String normalise(String raw) {
        if (raw == null) return null;
        String entry = raw.trim().toLowerCase(Locale.ROOT);
        if (entry.isEmpty()) return null;
        if (entry.startsWith("#")) {
            return ResourceLocation.tryParse(entry.substring(1)) == null ? null : entry;
        }
        if (entry.endsWith(":*")) {
            String namespace = entry.substring(0, entry.length() - 2);
            return ResourceLocation.isValidNamespace(namespace) && !namespace.isEmpty() ? entry : null;
        }
        if (!entry.contains(":")) entry = "minecraft:" + entry;
        return ResourceLocation.tryParse(entry) == null ? null : entry;
    }
}
