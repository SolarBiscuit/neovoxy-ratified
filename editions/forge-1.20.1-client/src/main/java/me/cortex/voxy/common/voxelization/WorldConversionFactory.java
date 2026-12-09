package me.cortex.voxy.common.voxelization;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;

import java.util.WeakHashMap;

public class WorldConversionFactory {

    private static final class Cache {
        private final int[] biomeCache = new int[4*4*4];
        private final WeakHashMap<Mapper, Reference2IntOpenHashMap<BlockState>> localMapping = new WeakHashMap<>();
        //Identity cache of biome holder -> mapper biome id, avoids allocating the biome key string 64 times per section
        private final WeakHashMap<Mapper, Reference2IntOpenHashMap<Holder<Biome>>> localBiomeMapping = new WeakHashMap<>();
        private int[] paletteCache = new int[1024];
        private final long[] zoomCellCache = new long[5*5*5];
        private Reference2IntOpenHashMap<BlockState> getLocalMapping(Mapper mapper) {
            return this.localMapping.computeIfAbsent(mapper, (a_)->new Reference2IntOpenHashMap<>());
        }
        private Reference2IntOpenHashMap<Holder<Biome>> getLocalBiomeMapping(Mapper mapper) {
            return this.localBiomeMapping.computeIfAbsent(mapper, (a_)->{
                var map = new Reference2IntOpenHashMap<Holder<Biome>>();
                map.defaultReturnValue(-1);
                return map;
            });
        }
        private int[] getPaletteCache(int size) {
            if (this.paletteCache.length < size) {
                this.paletteCache = new int[size];
            }
            return this.paletteCache;
        }
    }

    //TODO: create a mapping for world/mapper -> local mapping
    private static final ThreadLocal<Cache> THREAD_LOCAL = ThreadLocal.withInitial(Cache::new);

    private static int getBiomeId(Reference2IntOpenHashMap<Holder<Biome>> biomeCache, Mapper mapper, Holder<Biome> biome) {
        int id = biomeCache.getInt(biome);
        if (id == -1) {
            id = mapper.getIdForBiome(biome);
            if (biomeCache.size() > 4096) {//Holders can change on registry reload, keep it bounded
                biomeCache.clear();
            }
            biomeCache.put(biome, id);
        }
        return id;
    }

    private static int getBlockId(Reference2IntOpenHashMap<BlockState> blockCache, Mapper mapper, BlockState state) {
        if (state == null) {
            return 0;//Missing palette entry, treat as air
        }
        int blockId = blockCache.getOrDefault(state, -1);
        if (blockId == -1) {
            blockId = mapper.getIdForBlockState(state);
            blockCache.put(state, blockId);
        }
        return blockId;
    }

    //NOTE: unresolvable palette entries map to 0 (air), never a negative sentinel, as the id is packed directly into the voxel
    // (a -1 would corrupt the biome/light bits and break mipping)
    private static int setupLocalPalette(Palette<BlockState> vp, int c, Reference2IntOpenHashMap<BlockState> blockCache, Mapper mapper, int[] pc) {
        pc[0] = 0;//In case the palette is empty, dont read a stale entry from the previous section
        if (vp instanceof LinearPalette<BlockState>) {
            for (int i = 0; i < c; i++) {
                BlockState state = null;
                try { state = vp.valueFor(i); } catch (RuntimeException ignored) {}
                pc[i] = getBlockId(blockCache, mapper, state);
            }
        } else if (vp instanceof HashMapPalette<BlockState> pal) {
            //var map = pal.map;
            //TODO: heavily optimize this by reading the map directly

            for (int i = 0; i < c; i++) {
                BlockState state = null;
                //HashMapPalette throws MissingPaletteEntryException under concurrent modification
                try { state = vp.valueFor(i); } catch (Exception e) {}
                pc[i] = getBlockId(blockCache, mapper, state);
            }

        } else if (vp instanceof SingleValuePalette<BlockState>) {
            BlockState state = null;
            try { state = vp.valueFor(0); } catch (RuntimeException ignored) {}
            pc[0] = getBlockId(blockCache, mapper, state);
        } else {
            // Modded palettes still implement the vanilla Palette contract. Reading through
            // valueFor keeps ingestion compatible without linking against a specific optimizer.
            for (int i = 0; i < c; i++) {
                BlockState state = null;
                try {
                    state = vp.valueFor(i);
                } catch (RuntimeException ignored) {
                }
                pc[i] = getBlockId(blockCache, mapper, state);
            }
        }
        return c;
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier) {
        return convert(section, stateMapper, blockContainer, biomeContainer, lightSupplier, false, 0);
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier,
                                           boolean shouldZoom,
                                           long zoomSeed) {
        //Cheat by creating a local pallet then read the data directly
        var cache = THREAD_LOCAL.get();
        var blockCache = cache.getLocalMapping(stateMapper);
        var biomeCache = cache.getLocalBiomeMapping(stateMapper);

        var biomes = cache.biomeCache;
        var data = section.section;
        var zoomCells = cache.zoomCellCache;

        //Snapshot the container data once, it is volatile and replaced on resize, so the palette and storage
        // must come from the same snapshot else the indices are read against the wrong palette
        var containerData = blockContainer.data;
        var vp = containerData.palette;
        var storage = containerData.storage;
        int paletteSize = vp.getSize();
        var pc = cache.getPaletteCache(Math.max(1, paletteSize));
        GlobalPalette<BlockState> bps = null;

        int pcc = 0;
        if (vp instanceof GlobalPalette<BlockState> _bps) {
            bps = _bps;
            pcc = bps.getSize();
        } else {
            pcc = setupLocalPalette(vp, paletteSize, blockCache, stateMapper, pc);
            pcc = Math.max(0,pcc-1);
        }

        {
            int i = 0;
            int inital = -1;
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        int bid = getBiomeId(biomeCache, stateMapper, biomeContainer.get(x, y, z));
                        biomes[i++] = bid;
                        if (inital==-1) inital = bid;
                        shouldZoom &= inital == bid;//Evil hacky trick, we only need to zoom if on a biome boarder
                    }
                }
            }

            if (shouldZoom) {
                computeZoomCells(biomes, zoomSeed, zoomCells);
            }
        }


        int nonZeroCnt = 0;
        //Pre-decoded light (ingest path): a direct array read per voxel instead of a megamorphic supplier call
        final byte[] lightArray = lightSupplier instanceof ArrayLightingSupplier arrayLight ? arrayLight.light : null;
        if (storage instanceof SimpleBitStorage bStor) {
            var bDat = bStor.getRaw();
            int iterPerLong = (64 / bStor.getBits()) - 1;

            int MSK = (1 << bStor.getBits()) - 1;
            int eBits = bStor.getBits();

            long sample = 0;
            int c = 0;
            int dec = 0;
            for (int i = 0; i <= 0xFFF; i++) {
                if (dec-- == 0) {
                    sample = bDat[c++];
                    dec = iterPerLong;
                }
                int bId;
                if (bps == null) {
                    bId = pc[Math.min((int) (sample & MSK), pcc)];
                } else {
                    BlockState state = null;
                    try { state = bps.valueFor((int) (sample&MSK)); } catch (RuntimeException ignored) {}
                    bId = getBlockId(blockCache, stateMapper, state);//null (unknown global id) -> air
                }
                sample >>>= eBits;

                byte light = (lightArray != null ? lightArray[i] : lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF));
                nonZeroCnt += (bId != 0)?1:0;
                data[i] = Mapper.composeMappingId(light, bId, biomes[me.cortex.voxy.common.util.BitMath.compress(i,0b1100_1100_1100)]);
            }
        } else {
            if (!(storage instanceof ZeroBitStorage)) {
                throw new IllegalStateException();
            }
            int bId = pc[0];
            if (bId == 0) {//Its air
                for (int i = 0; i <= 0xFFF; i++) {
                    data[i] = Mapper.airWithLight((lightArray != null ? lightArray[i] : lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF)));
                }
            } else {
                nonZeroCnt = 4096;
                for (int i = 0; i <= 0xFFF; i++) {
                    byte light = (lightArray != null ? lightArray[i] : lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF));
                    data[i] = Mapper.composeMappingId(light, bId, biomes[me.cortex.voxy.common.util.BitMath.compress(i,0b1100_1100_1100)]);
                }
            }
        }
        section.lvl0NonAirCount = nonZeroCnt;
        return section;
    }


    private static void computeZoomCells(int[] biomes, long zoomSeed, long[] zoomInfo) {
        for (int cy = 0; cy<4; cy++) {
            for (int cz = 0; cz<4; cz++) {
                for (int cx = 0; cx<4; cx++) {

                }
            }
        }
    }

    //Support for other mods etc that use this entry point
    @Deprecated(forRemoval = true)
    public static void mipSection(VoxelizedSection section, Mapper mapper) {
        WorldVoxilizedSectionMipper.mipSection(section, mapper);
    }
}
