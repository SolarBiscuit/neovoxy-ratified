package me.cortex.voxy.common.world;

import it.unimi.dsi.fastutil.longs.Long2ShortOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.ThreadLocalMemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;
import org.lwjgl.system.MemoryUtil;

public class SaveLoadSystem3 {
    public static final int STORAGE_VERSION = 0;

    private record SerializationCache(Long2ShortOpenHashMap lutMapCache, MemoryBuffer memoryBuffer) {
        public SerializationCache() {
            this(new Long2ShortOpenHashMap(1024), ThreadLocalMemoryBuffer.create(WorldSection.SECTION_VOLUME*2+WorldSection.SECTION_VOLUME*8+1024));
            this.lutMapCache.defaultReturnValue((short) -1);
        }
    }
    public static int lin2z(int i) {//y,z,x
        int x = i&0x1F;
        int y = (i>>10)&0x1F;
        int z = (i>>5)&0x1F;
        return me.cortex.voxy.common.util.BitMath.expand(x,0b1001001001001)|me.cortex.voxy.common.util.BitMath.expand(y,0b10010010010010)|me.cortex.voxy.common.util.BitMath.expand(z,0b100100100100100);

        //zyxzyxzyxzyxzyx
    }

    public static int z2lin(int i) {
        int x = me.cortex.voxy.common.util.BitMath.compress(i, 0b1001001001001);
        int y = me.cortex.voxy.common.util.BitMath.compress(i, 0b10010010010010);
        int z = me.cortex.voxy.common.util.BitMath.compress(i, 0b100100100100100);
        return x|(y<<10)|(z<<5);
    }

    private static final ThreadLocal<SerializationCache> CACHE = ThreadLocal.withInitial(SerializationCache::new);

    //TODO: Cache like long2short and the short and other data to stop allocs
    public static MemoryBuffer serialize(WorldSection section) {
        var cache = CACHE.get();
        var data = section.data;

        Long2ShortOpenHashMap LUT = cache.lutMapCache; LUT.clear();

        MemoryBuffer buffer = cache.memoryBuffer().createUntrackedUnfreeableReference();
        long ptr = buffer.address;

        MemoryUtil.memPutLong(ptr, section.key); ptr += 8;
        long metadataPtr = ptr; ptr += 8;

        long blockPtr = ptr; ptr += WorldSection.SECTION_VOLUME*2;
        long prev = data[0]; MemoryUtil.memPutLong(ptr, prev); ptr+=8; LUT.put(prev, (short) 0);
        short mapping = 0;
        for (long block : data) {
            if (prev != block) {
                prev = block;
                mapping = LUT.putIfAbsent(block, (short) LUT.size());
                if (mapping == -1) {
                    mapping = (short) (LUT.size()-1);
                    MemoryUtil.memPutLong(ptr, block); ptr+=8;
                }
            }
            MemoryUtil.memPutShort(blockPtr, mapping); blockPtr+=2;
        }
        if (LUT.size() >= 1<<16) {
            throw new IllegalStateException();
        }

        //TODO: note! can actually have the first (last?) byte of metadata be the storage version!
        long metadata = 0;
        metadata |= Integer.toUnsignedLong(LUT.size());//Bottom 2 bytes
        metadata |= Byte.toUnsignedLong(section.getNonEmptyChildren())<<16;//Next byte
        //5 bytes free

        MemoryUtil.memPutLong(metadataPtr, metadata);
        //TODO: do hash

        return buffer.subSize(ptr-buffer.address);//Does not get freed
    }

    //Layout: key (8) + metadata (8) + SECTION_VOLUME lut indices (2 each) + lut entries (8 each, count in the bottom 2 bytes of metadata)
    private static final long HEADER_SIZE = 8 + 8;
    private static final long INDEX_SIZE = WorldSection.SECTION_VOLUME * 2L;

    //Returns false (load failure) if the data is truncated/corrupt, everything is bounds checked before being read
    // as reading past the end of the native buffer can crash the jvm
    public static boolean deserialize(WorldSection section, MemoryBuffer data) {
        if (data.size < HEADER_SIZE + INDEX_SIZE + 8) {
            Logger.error("Section data for " + WorldEngine.pprintPos(section.key) + " is truncated, got " + data.size + " bytes");
            return false;
        }
        long ptr = data.address;
        long key = MemoryUtil.memGetLong(ptr); ptr += 8;

        if (section.key != key) {
            //throw new IllegalStateException("Decompressed section not the same as requested. got: " + key + " expected: " + section.key);
            Logger.error("Decompressed section not the same as requested. got: " + key + " expected: " + section.key);
            return false;
        }

        final long metadata = MemoryUtil.memGetLong(ptr); ptr += 8;
        final int lutLen = (int) (metadata & 0xFFFF);
        if (lutLen == 0 || data.size < HEADER_SIZE + INDEX_SIZE + lutLen * 8L) {
            Logger.error("Section data for " + WorldEngine.pprintPos(section.key) + " is corrupt, lut length " + lutLen + " does not fit in " + data.size + " bytes");
            return false;
        }
        final long lutBasePtr = ptr + WorldSection.SECTION_VOLUME * 2;

        final var blockData = section.data;
        for (int i = 0; i < WorldSection.SECTION_VOLUME; i++) {
            int idx = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr)); ptr += 2;
            if (idx >= lutLen) {
                Logger.error("Section data for " + WorldEngine.pprintPos(section.key) + " is corrupt, lut index " + idx + " >= lut length " + lutLen);
                return false;
            }
            blockData[i] = MemoryUtil.memGetLong(lutBasePtr + idx * 8L);
        }
        section.nonEmptyChildren = (byte) ((metadata>>>16)&0xFF);

        if (section.lvl == 0) {
            int emptyBlockCount = 0;
            for (long block : blockData) {
                emptyBlockCount += Mapper.isAir(block) ? 1 : 0;
            }
            section.nonEmptyBlockCount = WorldSection.SECTION_VOLUME-emptyBlockCount;
        }

        ptr = lutBasePtr + (metadata & 0xFFFF) * 8L;
        return true;
    }
}
