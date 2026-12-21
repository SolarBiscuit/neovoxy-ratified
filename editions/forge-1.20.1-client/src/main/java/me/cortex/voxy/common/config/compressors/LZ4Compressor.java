package me.cortex.voxy.common.config.compressors;

import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.section.CorruptSectionDataException;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.ResizingThreadLocalMemoryBuffer;
import net.jpountz.lz4.LZ4Factory;
import org.lwjgl.system.MemoryUtil;

public class LZ4Compressor implements StorageCompressor {
    private static final ResizingThreadLocalMemoryBuffer SCRATCH = new ResizingThreadLocalMemoryBuffer(SectionSerializationStorage.BIGGEST_SERIALIZED_SECTION_SIZE + 1024);

    private final net.jpountz.lz4.LZ4Compressor compressor;
    private final net.jpountz.lz4.LZ4SafeDecompressor decompressor;
    public LZ4Compressor() {
        //1.47.6: the pure Java decompressor (lz4-java 1.8.0's native and unsafe paths have CVE-2025-12183); compression
        // is unchanged
        this.decompressor = LZ4Factory.safeInstance().safeDecompressor();//Bounds-checked: the fast decompressor can read out of bounds (native crash) on corrupt input
        this.compressor = LZ4Factory.nativeInstance().fastCompressor();
    }

    @Override
    public MemoryBuffer compress(MemoryBuffer saveData) {
        var res = SCRATCH.get(this.compressor.maxCompressedLength((int) saveData.size)+4).createUntrackedUnfreeableReference();
        MemoryUtil.memPutInt(res.address, (int) saveData.size);
        int size = this.compressor.compress(saveData.asByteBuffer(), 0, (int) saveData.size, res.asByteBuffer(), 4, (int) res.size-4);
        return res.subSize(size+4);
    }

    @Override
    public MemoryBuffer decompress(MemoryBuffer saveData) {
        var res = SCRATCH.get().createUntrackedUnfreeableReference();
        if (saveData.size < 4) {
            throw new CorruptSectionDataException("LZ4 data truncated, size " + saveData.size);
        }
        int decompressedSize = MemoryUtil.memGetInt(saveData.address);
        if (decompressedSize < 0 || decompressedSize > res.size) {
            throw new CorruptSectionDataException("LZ4 data corrupt, invalid decompressed size " + decompressedSize);
        }
        try {
            //Decoding is purely in memory, so any failure here is corrupt data
            int written = this.decompressor.decompress(saveData.asByteBuffer(), 4, (int) saveData.size - 4, res.asByteBuffer(), 0, decompressedSize);
            if (written != decompressedSize) {
                throw new CorruptSectionDataException("LZ4 data corrupt, decompressed " + written + " bytes, expected " + decompressedSize);
            }
        } catch (CorruptSectionDataException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new CorruptSectionDataException("LZ4 decompression failed", e);
        }
        return res.subSize(decompressedSize);
    }

    @Override
    public void close() {
    }

    public static class Config extends CompressorConfig {

        @Override
        public StorageCompressor build(ConfigBuildCtx ctx) {
            return new LZ4Compressor();
        }

        public static String getConfigTypeName() {
            return "LZ4";
        }
    }
}
