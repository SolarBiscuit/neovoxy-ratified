package me.cortex.voxy.common.world.other;

import com.mojang.serialization.Dynamic;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.other.Mapper.BiomeEntry;
import me.cortex.voxy.common.world.other.Mapper.StateEntry;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;


//There are independent mappings for biome and block states, these get combined in the shader and allow for more
// variaty of things
/** 1.20.1 Forge 的方块/生物群系 ID 映射器，编码布局与主版本一致。 */
public class Mapper {
    //1.47.4: mapping entries are read with a byte budget. NbtIo.readCompressed(InputStream) reads with no limit, so a
    // corrupt or crafted entry (shared Redis storage, a copied save) could exhaust the heap. A real entry is a few KB
    private static final long MAX_MAPPING_NBT_BYTES = 4L * 1024L * 1024L;

    static net.minecraft.nbt.CompoundTag readMappingNbt(byte[] data) throws IOException {
        try (var in = new java.io.DataInputStream(new java.io.BufferedInputStream(
                new java.util.zip.GZIPInputStream(new ByteArrayInputStream(data))))) {
            return NbtIo.read(in, new NbtAccounter(MAX_MAPPING_NBT_BYTES));
        }
    }

    private static final long SURFACE_CARRIER_BLOCK_MASK = (1L << 20) - 1L;
    private static final long SURFACE_CARRIER_FLAG = 1L << 20;
    private static final long SURFACE_CARRIER_MASK = SURFACE_CARRIER_FLAG | SURFACE_CARRIER_BLOCK_MASK;
    private static final int BLOCK_STATE_TYPE = 1;
    private static final int BIOME_TYPE = 2;

    private static final java.util.concurrent.atomic.AtomicLong NEXT_INSTANCE_ID = new java.util.concurrent.atomic.AtomicLong();
    /** Unique per mapper, for caches that must notice another world without holding on to this one. */
    public final long instanceId = NEXT_INSTANCE_ID.getAndIncrement();

    private final IMappingStorage storage;
    public static final long UNKNOWN_MAPPING = -1;
    public static final long AIR = 0;

    //Biome ids are packed into 9 bits (<<47, mask 0x1FF) of the mapping id
    private static final int MAX_BIOME_ID = 0x1FF;
    private static final String PLACEHOLDER_BIOME = "minecraft:plains";

    //The id -> entry arrays are copy on write snapshots, they are only ever written (grown/set) while holding the lock
    // and then published by assigning the volatile field, so lock free readers always see fully constructed entries
    private final ReentrantLock blockLock = new ReentrantLock();
    private final ConcurrentHashMap<BlockState, StateEntry> block2stateEntry = new ConcurrentHashMap<>(2000,0.75f, 10);
    private volatile StateEntry[] blockId2stateEntry = new StateEntry[1024];
    private volatile int blockStateCount = 0;


    private final ReentrantLock biomeLock = new ReentrantLock();
    private final ConcurrentHashMap<String, BiomeEntry> biome2biomeEntry = new ConcurrentHashMap<>(2000,0.75f, 10);
    private volatile BiomeEntry[] biomeId2biomeEntry = new BiomeEntry[64];
    private volatile int biomeCount = 0;
    private volatile boolean loggedBiomeOverflow = false;

    //Volatile as these can be swapped from other threads, always read into a local
    private volatile Consumer<StateEntry> newStateCallback;
    private volatile Consumer<BiomeEntry> newBiomeCallback;
    public Mapper(IMappingStorage storage) {
        this.storage = storage;
        //Insert air since its a special entry (index 0)
        var airEntry = new StateEntry(0, Blocks.AIR.defaultBlockState());
        this.block2stateEntry.put(airEntry.state, airEntry);
        this.appendStateEntry(airEntry);

        this.loadFromStorage();
    }

    //Must hold blockLock (or be in the constructor)
    private void appendStateEntry(StateEntry entry) {
        int id = this.blockStateCount;
        if (entry.id != id) {
            throw new IllegalStateException("State entry id " + entry.id + " does not match next id " + id);
        }
        var arr = this.blockId2stateEntry;
        if (id >= arr.length) {
            arr = Arrays.copyOf(arr, arr.length*2);
        }
        arr[id] = entry;
        this.blockId2stateEntry = arr;//Publish
        this.blockStateCount = id + 1;
    }

    //Must hold biomeLock (or be in the constructor)
    private void appendBiomeEntry(BiomeEntry entry) {
        int id = this.biomeCount;
        if (entry.id != id) {
            throw new IllegalStateException("Biome entry id " + entry.id + " does not match next id " + id);
        }
        var arr = this.biomeId2biomeEntry;
        if (id >= arr.length) {
            arr = Arrays.copyOf(arr, arr.length*2);
        }
        arr[id] = entry;
        this.biomeId2biomeEntry = arr;//Publish
        this.biomeCount = id + 1;
    }


    public static boolean isAir(long id) {
        //Note: air can mean void, cave or normal air, as the block state is remapped during ingesting
        return (id&(((1L<<20)-1)<<27)) == 0;
    }

    public static int getBlockId(long id) {
        return (int) ((id>>27)&((1<<20)-1));
    }

    public static int getBiomeId(long id) {
        return (int) ((id>>47)&0x1FF);
    }

    public static int getLightId(long id) {
        return (int) ((id>>56)&0xFF);
    }

    public static long withLight(long id, int light) {
        return (id&(~(0xFFL<<56)))|(Integer.toUnsignedLong(light&0xFF)<<56);
    }

    public static long withBlockBiome(long id, int block, int biome) {
        return (id&(0xFFL<<56))|(Integer.toUnsignedLong(block)<<27)|(Integer.toUnsignedLong(biome)<<47);
    }

    public static long airWithLight(int light) {
        return Integer.toUnsignedLong(light&0xFF)<<56;
    }

    public static long makeSurfaceCarrier(long voxel) {
        int block = getBlockId(voxel);
        return (voxel & ~((((1L << 20) - 1L) << 27) | SURFACE_CARRIER_MASK))
                | SURFACE_CARRIER_FLAG | Integer.toUnsignedLong(block);
    }

    public static boolean isSurfaceCarrier(long voxel) {
        return (voxel & SURFACE_CARRIER_FLAG) != 0;
    }

    public static long clearSurfaceCarrier(long voxel) {
        return voxel & ~SURFACE_CARRIER_MASK;
    }

    public static long restoreSurfaceCarrier(long voxel) {
        return withBlockBiome(voxel, (int) (voxel & SURFACE_CARRIER_BLOCK_MASK), getBiomeId(voxel));
    }

    public static long applySurfaceCarrier(long below, long carrier) {
        return withLight(
                withBlockBiome(below, (int) (carrier & SURFACE_CARRIER_BLOCK_MASK), getBiomeId(carrier)),
                getLightId(carrier));
    }

    public void setStateCallback(Consumer<StateEntry> stateCallback) {
        this.newStateCallback = stateCallback;
    }

    public void setBiomeCallback(Consumer<BiomeEntry> biomeCallback) {
        this.newBiomeCallback = biomeCallback;
    }

    private void loadFromStorage() {
        //TODO: FIXME: have/store the minecraft version the mappings are from (the data version)
        // SharedConstants.getGameVersion().dataVersion().id()
        // then use this to create an update path instead

        var mappings = this.storage.getIdMappingsData();
        List<StateEntry> sentries = new ArrayList<>();
        List<BiomeEntry> bentries = new ArrayList<>();
        List<Pair<byte[], Integer>> sentryErrors = new ArrayList<>();

        boolean[] forceResave = new boolean[1];
        for (var entry : mappings.int2ObjectEntrySet()) {
            int entryType = entry.getIntKey()>>>30;
            int id = entry.getIntKey() & ((1<<30)-1);
            if (entryType == BLOCK_STATE_TYPE) {
                var sentry = StateEntry.deserialize(id, entry.getValue(), forceResave);
                if (sentry.state.isAir()) {
                    Logger.error("Deserialization was air, removed block");
                    sentryErrors.add(new Pair<>(entry.getValue(), id));
                    continue;
                }
                sentries.add(sentry);
                var oldEntry = this.block2stateEntry.putIfAbsent(sentry.state, sentry);
                if (oldEntry != null) {
                    //forceResave[0] |= true;
                    Logger.warn("Multiple mappings for blockstate, using old state, expect things to possibly go really badly. " + oldEntry.id + ":" + sentry.id + ":" + sentry.state );
                }
            } else if (entryType == BIOME_TYPE) {
                var bentry = BiomeEntry.deserialize(id, entry.getValue());
                bentries.add(bentry);
                if (this.biome2biomeEntry.put(bentry.biome, bentry) != null) {
                    throw new IllegalStateException("Multiple mappings for biome entry");
                }
            } else {
                throw new IllegalStateException("Unknown entryType");
            }
        }

        //1.45.1: block states that no longer decode (a removed mod) become air placeholders, as missing ids already did,
        // instead of a random block state (which drew random blocks, and could pick one whose model bake throws). Their
        // stored mapping is left as it is, so the blocks come back if the mod does
        int maxErrorId = -1;
        for (var error : sentryErrors) {
            maxErrorId = Math.max(maxErrorId, error.right());
        }
        if (!sentryErrors.isEmpty()) {
            Logger.warn(sentryErrors.size() + " stored block state mappings no longer decode; those voxels load as air");
        }

        //Insert into the arrays, if ids are missing (e.g. a crash mid registration) fill the gaps with placeholders
        // instead of making the dimension unloadable
        sentries.sort(Comparator.comparing(a->a.id));
        for (var entry : sentries) {
            if (entry.id < this.blockStateCount) {
                Logger.warn("Duplicate block state mapping id " + entry.id + ", ignoring " + entry.state);
                continue;
            }
            if (this.blockStateCount != entry.id) {
                Logger.warn("Block mapping ids " + this.blockStateCount + " to " + (entry.id-1) + " are missing from storage, filling with air placeholders");
                while (this.blockStateCount < entry.id) {
                    this.appendStateEntry(new StateEntry(this.blockStateCount, Blocks.AIR.defaultBlockState()));
                }
            }
            this.appendStateEntry(entry);
        }
        while (this.blockStateCount <= maxErrorId) {
            this.appendStateEntry(new StateEntry(this.blockStateCount, Blocks.AIR.defaultBlockState()));
        }

        bentries.sort(Comparator.comparing(a->a.id));
        for (var entry : bentries) {
            if (entry.id < this.biomeCount) {
                Logger.warn("Duplicate biome mapping id " + entry.id + ", ignoring " + entry.biome);
                continue;
            }
            if (this.biomeCount != entry.id) {
                Logger.warn("Biome mapping ids " + this.biomeCount + " to " + (entry.id-1) + " are missing from storage, filling with placeholder biome " + PLACEHOLDER_BIOME);
                while (this.biomeCount < entry.id) {
                    this.appendBiomeEntry(new BiomeEntry(this.biomeCount, PLACEHOLDER_BIOME));
                }
            }
            this.appendBiomeEntry(entry);
        }

        if (forceResave[0]) {
            Logger.warn("Forced state resave triggered");
            this.forceResaveStates();
        }
    }

    public final int getBlockStateCount() {
        return this.blockStateCount;
    }

    private StateEntry registerNewBlockState(BlockState state) {
        this.blockLock.lock();
        var entry = this.block2stateEntry.get(state);
        if (entry != null) {
            this.blockLock.unlock();
            return entry;
        }

        try {
            entry = new StateEntry(this.blockStateCount, state);
            this.appendStateEntry(entry);//Publish the id -> entry mapping before the state -> entry mapping
            this.block2stateEntry.put(state, entry);
        } finally {
            this.blockLock.unlock();
        }

        this.persistNewMapping(entry.id | (BLOCK_STATE_TYPE<<30), entry.serialize());

        var callback = this.newStateCallback;
        if (callback!=null)callback.accept(entry);
        return entry;
    }

    private BiomeEntry registerNewBiome(String biome) {
        this.biomeLock.lock();
        var entry = this.biome2biomeEntry.get(biome);
        if (entry != null) {
            this.biomeLock.unlock();
            return entry;
        }
        try {
            if (this.biomeCount > MAX_BIOME_ID) {
                //Out of biome id bits, using a larger id would corrupt the light byte, alias to the fallback biome instead
                if (!this.loggedBiomeOverflow) {
                    this.loggedBiomeOverflow = true;
                    Logger.error("Too many biomes registered (max " + (MAX_BIOME_ID+1) + "), mapping " + biome + " and any further new biomes to biome id 0");
                }
                entry = this.biomeId2biomeEntry[0];
                this.biome2biomeEntry.put(biome, entry);//Cache the alias, NOTE: not persisted
                return entry;
            }
            entry = new BiomeEntry(this.biomeCount, biome);
            this.appendBiomeEntry(entry);//Publish the id -> entry mapping before the biome -> entry mapping
            this.biome2biomeEntry.put(biome, entry);
        } finally {
            this.biomeLock.unlock();
        }

        this.persistNewMapping(entry.id | (BIOME_TYPE<<30), entry.serialize());

        var callback = this.newBiomeCallback;
        if (callback!=null)callback.accept(entry);
        return entry;
    }


    //TODO:FIXME: IS VERY SLOW NEED TO MAKE IT LOCK FREE, or at minimum use a concurrent map
    public long getBaseId(byte light, BlockState state, Holder<Biome> biome) {
        if (state.isAir()) return Byte.toUnsignedLong(light) <<56;//Special case and fast return for air, dont care about the biome
        return composeMappingId(light, this.getIdForBlockState(state), this.getIdForBiome(biome));
    }

    public BlockState getBlockStateFromBlockId(int blockId) {
        return this.blockId2stateEntry[blockId].state;
    }

    public int getIdForBlockState(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        var mapping = this.block2stateEntry.get(state);
        if (mapping == null) {
            mapping = this.registerNewBlockState(state);
        }
        return mapping.id;
    }

    public int getBlockStateOpacity(long mappingId) {
        return this.getBlockStateOpacity(getBlockId(mappingId));
    }

    public int getBlockStateOpacity(int blockId) {
        return this.blockId2stateEntry[blockId].opacity;
    }

    public int getIdForBiome(Holder<Biome> biome) {
        String biomeId = biome.unwrapKey().get().location().toString();
        var entry = this.biome2biomeEntry.get(biomeId);
        if (entry == null) {
            entry = this.registerNewBiome(biomeId);
        }
        return entry.id;
    }

    public static long composeMappingId(byte light, int blockId, int biomeId) {
        if (blockId == AIR) {//Dont care about biome for air
            return Byte.toUnsignedLong(light)<<56;
        }
        return (Byte.toUnsignedLong(light)<<56)|(Integer.toUnsignedLong(biomeId) << 47)|(Integer.toUnsignedLong(blockId)<<27);
    }

    public StateEntry[] getStateEntries() {
        this.blockLock.lock();
        try {
            StateEntry[] out = Arrays.copyOf(this.blockId2stateEntry, this.blockStateCount);
            for (int i = 0; i < out.length; i++) {
                if (out[i].id != i) {
                    throw new IllegalStateException();
                }
            }
            return out;
        } finally {
            this.blockLock.unlock();
        }
    }

    public BiomeEntry[] getBiomeEntries() {
        this.biomeLock.lock();
        try {
            BiomeEntry[] out = Arrays.copyOf(this.biomeId2biomeEntry, this.biomeCount);
            for (int i = 0; i < out.length; i++) {
                if (out[i].id != i) {
                    throw new IllegalStateException();
                }
            }
            return out;
        } finally {
            this.biomeLock.unlock();
        }
    }

    public void forceResaveStates() {
        var blocks = new ArrayList<>(this.block2stateEntry.values());
        var biomes = new ArrayList<>(this.biome2biomeEntry.values());


        for (var entry : blocks) {
            if (entry.state.isAir() && entry.id == 0) {
                continue;
            }
            var stateArr = this.blockId2stateEntry;
            if (entry.id >= stateArr.length || stateArr[entry.id] != entry) {
                throw new IllegalStateException("State Id NOT THE SAME, very critically bad. entry: " + entry.id);
            }
            this.putMapping(entry.id | (BLOCK_STATE_TYPE<<30), entry.serialize());
        }

        for (var entry : biomes) {
            var biomeArr = this.biomeId2biomeEntry;
            if (entry.id >= biomeArr.length || biomeArr[entry.id] != entry) {
                throw new IllegalStateException("Biome Id NOT THE SAME, very critically bad");
            }

            this.putMapping(entry.id | (BIOME_TYPE<<30), entry.serialize());
        }

        this.storage.flush();
        this.mappingsDirty = false;
    }

    //1.45.1: a mapping whose write failed (storage closed by a forced shutdown, disk full); rewritten with the next one
    private volatile boolean mappingsDirty;
    private volatile boolean loggedMappingFailure;

    /** Writes one id mapping; the native buffer is freed even when the write throws. */
    private void putMapping(int key, byte[] serialized) {
        ByteBuffer buffer = MemoryUtil.memAlloc(serialized.length);
        try {
            buffer.put(serialized);
            buffer.rewind();
            this.storage.putIdMapping(key, buffer);
        } finally {
            MemoryUtil.memFree(buffer);
        }
    }

    /**
     * Persists a newly registered mapping. The id is already in use in memory; if the write fails it is retried (with
     * every mapping) on the next registration, instead of leaking the buffer and losing the mapping for good (sections
     * saved with that id would load it as a placeholder).
     */
    private void persistNewMapping(int key, byte[] serialized) {
        try {
            if (this.mappingsDirty) {
                this.forceResaveStates();
            }
            this.putMapping(key, serialized);
        } catch (RuntimeException e) {
            this.mappingsDirty = true;
            if (!this.loggedMappingFailure) {
                this.loggedMappingFailure = true;
                Logger.error("Failed to store a LOD id mapping; retrying with the next one", e);
            }
        }
    }

    public void close() {

    }


    public static final class StateEntry {
        public final int id;
        public final BlockState state;
        public final int opacity;
        public StateEntry(int id, BlockState state) {
            this.id = id;
            this.state = state;
            //Override opacity of leaves to be solid
            if (state.getBlock() instanceof LeavesBlock) {
                this.opacity = 15;
            } else {
                this.opacity = state.getLightBlock(new BlockGetter() {

                    @Override
                    public int getHeight() {
                        return 0;
                    }

                    @Override
                    public int getMinBuildHeight() {
                        return 0;
                    }

                    @Override
                    public BlockEntity getBlockEntity(BlockPos arg0) {
                        return null;
                    }

                    @Override
                    public BlockState getBlockState(BlockPos blockPos) {
                        return state;
                    }

                    @Override
                    public FluidState getFluidState(BlockPos blockPos) {
                        return state.getFluidState();
                    }

                }, BlockPos.ZERO);
            }
        }

        public byte[] serialize() {
            try {
                var serialized = new CompoundTag();
                serialized.putInt("id", this.id);
                serialized.put("block_state", BlockState.CODEC.encodeStart(NbtOps.INSTANCE, this.state).result().get());
                var out = new ByteArrayOutputStream();
                NbtIo.writeCompressed(serialized, out);
                return out.toByteArray();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public static StateEntry deserialize(int id, byte[] data, boolean[] forceResave) {
            try {
                var compound = readMappingNbt(data);
                if (compound.getInt("id") != id) {
                    throw new IllegalStateException("Encoded id != expected id");
                }
                var bsc = compound.getCompound("block_state");
                var state = BlockState.CODEC.parse(NbtOps.INSTANCE, bsc);
                if (state.error().isPresent()) {
                    Logger.info("Could not decode blockstate, attempting fixes, error: "+ state.error().get().message());
                    bsc = (CompoundTag) DataFixers.getDataFixer().update(References.BLOCK_STATE, new Dynamic<>(NbtOps.INSTANCE,bsc),0, SharedConstants.getCurrentVersion().getDataVersion().getVersion()).getValue();
                    state = BlockState.CODEC.parse(NbtOps.INSTANCE, bsc);
                    if (state.error().isPresent()) {
                        Logger.error("Could not decode blockstate setting to air. id:" + id + " error: " + state.error().get().message());
                        return new StateEntry(id, Blocks.AIR.defaultBlockState());
                    } else {
                        Logger.info("Fixed blockstate to: " + state.getOrThrow(false, Logger::error));
                        forceResave[0] |= true;
                        return new StateEntry(id, state.getOrThrow(false, Logger::error));
                    }
                } else {
                    return new StateEntry(id, state.getOrThrow(false, Logger::error));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static final class BiomeEntry {
        public final int id;
        public final String biome;

        public BiomeEntry(int id, String biome) {
            this.id = id;
            this.biome = biome;
        }

        public byte[] serialize() {
            try {
                var serialized = new CompoundTag();
                serialized.putInt("id", this.id);
                serialized.putString("biome_id", this.biome);
                var out = new ByteArrayOutputStream();
                NbtIo.writeCompressed(serialized, out);
                return out.toByteArray();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public static BiomeEntry deserialize(int id, byte[] data) {
            try {
                var compound = readMappingNbt(data);
                if (compound.getInt("id") != id) {
                    throw new IllegalStateException("Encoded id != expected id");
                }
                String biome = compound.getString("biome_id");
                return new BiomeEntry(id, biome);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
