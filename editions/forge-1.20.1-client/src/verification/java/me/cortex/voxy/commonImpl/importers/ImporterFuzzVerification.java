package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.world.other.Mapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * verifyImporterFuzz (1.47.8): the importers read files other programs wrote. Valid data decodes to exactly what a plain
 * reference decoder gives; random, flipped and truncated data is rejected or skipped, never read or written out of bounds
 * and never fails with anything but the exceptions the importers handle. Fixed seeds, so a failure repeats.
 */
public class ImporterFuzzVerification {
    private static final int ROUNDS = 20_000;

    public static void main(String[] args) throws Exception {
        regionRoundTrip();
        int accepted = regionFuzz();
        mappings();
        int rows = columnRoundTrip();
        int[] fuzzed = columnFuzz();
        System.out.println("OK: region files (" + ROUNDS + " corrupt, " + accepted + " streams accepted, all in bounds), "
                + rows + " DH rows equal to the reference, " + ROUNDS + " corrupt rows (" + fuzzed[0] + " rejected, "
                + fuzzed[1] + " still decodable)");
    }

    private record Stream(byte version, int offset, int length) {}

    private static List<Stream> parse(byte[] file) {
        var out = new ArrayList<Stream>();
        RegionFileParser.forEachChunk(ByteBuffer.wrap(file), new RegionFileParser.Visitor() {
            @Override
            public void chunk(byte version, int offset, int length) {
                check(offset >= 5 && length >= 0 && (long) offset + length <= file.length,
                        "stream " + offset + "+" + length + " outside a file of " + file.length);
                out.add(new Stream(version, offset, length));
            }

            @Override
            public void rejected(String reason) {}
        });
        return out;
    }

    private static byte[] region(Random random, List<Stream> expected) {
        int sector = 2;
        var data = ByteBuffer.allocate(4096 * 200);
        for (int idx = 0; idx < 1024 && sector < 190; idx += 1 + random.nextInt(30)) {
            int sectors = 1 + random.nextInt(4);
            int length = random.nextInt(sectors * 4096 - 5 + 1);
            data.putInt(idx * 4, sector << 8 | sectors);
            data.putInt(sector * 4096, length + 1);
            data.put(sector * 4096 + 4, (byte) 2);
            if (expected != null) expected.add(new Stream((byte) 2, sector * 4096 + 5, length));
            sector += sectors;
        }
        return data.array();
    }

    private static void regionRoundTrip() {
        var random = new Random(1);
        for (int i = 0; i < 200; i++) {
            var expected = new ArrayList<Stream>();
            byte[] file = region(random, expected);
            check(!expected.isEmpty() && parse(file).equals(expected), "valid region file " + i + " decodes to its streams");
        }
        check(parse(new byte[0]).isEmpty() && parse(new byte[8191]).isEmpty(), "short files have no chunks");
    }

    private static int regionFuzz() {
        var random = new Random(2);
        int accepted = 0;
        for (int i = 0; i < ROUNDS; i++) {
            byte[] file;
            if (i % 4 == 0) {//Nothing but noise
                file = new byte[random.nextInt(40_000)];
                random.nextBytes(file);
            } else {//A valid file, cut short and/or with damaged table entries and stream headers
                file = region(random, null);
                if (i % 4 != 1) file = Arrays.copyOf(file, random.nextInt(file.length));
                for (int f = random.nextInt(40); f > 0 && file.length > 0; f--) {
                    int at = random.nextBoolean() ? random.nextInt(4096) : (random.nextInt(200) * 4096 + random.nextInt(5));
                    if (at < file.length) file[at] = (byte) random.nextInt();
                }
            }
            accepted += parse(file).size();
        }
        return accepted;
    }

    private static void mappings() throws IOException {
        var air = DhDataParser.splitMapping("minecraft:plains_DH-BSW_AIR");
        check(air.biome().equals("minecraft:plains") && air.block() == null && air.state() == null, "air entry");
        var plain = DhDataParser.splitMapping("a:b_DH-BSW_minecraft:stone");
        check(plain.block().equals("minecraft:stone") && plain.state() == null, "entry without a state");
        var state = DhDataParser.splitMapping("a:b_DH-BSW_minecraft:oak_log_STATE_{axis:y}");
        check(state.block().equals("minecraft:oak_log") && state.state().equals("{axis:y}"), "entry with a state");
        for (String bad : new String[]{"", "AIR", "minecraft:plains", "_DH-BSW"}) {
            try {
                DhDataParser.splitMapping(bad);
                check(false, "mapping '" + bad + "' was accepted");
            } catch (IllegalStateException expected) {
            }
        }
        for (int bad : new int[]{-1, Integer.MIN_VALUE, Integer.MAX_VALUE, (1 << 20) + 1}) {
            try {
                DhDataParser.readMappingCount(new DataInputStream(new ByteArrayInputStream(ByteBuffer.allocate(4).putInt(bad).array())));
                check(false, "mapping count " + bad + " was accepted");
            } catch (IllegalStateException expected) {
            }
        }
        var random = new Random(3);
        String[] parts = {"_DH-BSW_", "_STATE_", "AIR", ":", "minecraft", "{a:b}", "\0", ""};
        for (int i = 0; i < ROUNDS; i++) {
            var text = new StringBuilder();
            for (int p = random.nextInt(8); p > 0; p--) text.append(parts[random.nextInt(parts.length)]);
            try {
                check(DhDataParser.splitMapping(text.toString()).biome() != null, "a split entry has a biome");
            } catch (IllegalStateException expected) {
                check(text.indexOf("_DH-BSW_") < 0, "a well formed entry was rejected: " + text);
            }
        }
    }

    private static byte[] row(Random random, int mappings, int maxRuns) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        for (int z = 0; z < 64; z++) {
            int runs = random.nextInt(maxRuns + 1);
            out.writeShort(runs);
            for (int r = 0; r < runs; r++) {
                out.writeLong((long) random.nextInt(256) << 56 | (long) random.nextInt(4096) << 44
                        | (long) random.nextInt(random.nextBoolean() ? 32 : 4096) << 32 | random.nextInt(mappings));
            }
        }
        return bytes.toByteArray();
    }

    private static long[] mappingTable(Random random, int size) {
        long[] table = new long[size];
        for (int i = 0; i < size; i++) table[i] = Mapper.composeMappingId((byte) 0, random.nextInt(1 << 20), random.nextInt(512));
        return table;
    }

    private static int columnRoundTrip() throws IOException {
        var random = new Random(4);
        byte[] col = new byte[1 << 16];
        int rows = 0;
        for (int height : new int[]{16, 256, 384, 4064}) {
            for (int i = 0; i < 60; i++, rows++) {
                long[] mapping = mappingTable(random, 1 + random.nextInt(50));
                byte[] data = row(random, mapping.length, 12);
                int x = random.nextInt(64);
                long[] actual = new long[64 * 16 * height];
                DhDataParser.readRow(new DataInputStream(new ByteArrayInputStream(data)), col, actual, mapping, x, height);
                long[] expected = new long[actual.length];
                var in = ByteBuffer.wrap(data);
                for (int z = 0; z < 64; z++) {
                    for (int runs = in.getShort(); runs > 0; runs--) {
                        long run = in.getLong();
                        int from = (int) (run >>> 44 & 0xFFF), to = Math.min(height, from + (int) (run >>> 32 & 0xFFF));
                        long value = Mapper.withLight(mapping[(int) run], (int) (run >>> 60 & 0xF) << 4 | (int) (run >>> 56 & 0xF));
                        for (int y = from; y < to; y++) {
                            //(section y, section z) then y, z, x inside the section: the layout readColumnData copies from
                            int section = z >> 4 | (y >> 4) << 2;
                            expected[section << 12 | (y & 15) << 8 | (z & 15) << 4 | x & 15] = value;
                        }
                    }
                }
                check(Arrays.equals(actual, expected), "row " + i + " at height " + height + " equals the reference");
            }
        }
        return rows;
    }

    private static int[] columnFuzz() throws IOException {
        var random = new Random(5);
        byte[] col = new byte[1 << 16];
        int rejected = 0, decoded = 0;
        for (int i = 0; i < ROUNDS; i++) {
            int height = 16 * (1 + random.nextInt(24));
            long[] mapping = mappingTable(random, random.nextInt(20));
            byte[] data;
            if (i % 4 == 0) {
                data = new byte[random.nextInt(4096)];
                random.nextBytes(data);
            } else {
                data = row(random, Math.max(1, mapping.length), 6);
                for (int f = random.nextInt(3); f > 0; f--) data[random.nextInt(data.length)] = (byte) random.nextInt();
                if (i % 4 == 1) data = Arrays.copyOf(data, random.nextInt(data.length));
            }
            try {
                DhDataParser.readRow(new DataInputStream(new ByteArrayInputStream(data)), col, new long[64 * 16 * height], mapping,
                        random.nextInt(64), height);
                decoded++;
            } catch (IOException | IllegalStateException expected) {
                rejected++;
            }
        }
        check(rejected > ROUNDS / 4 && decoded > ROUNDS / 20, "the fuzz reaches both outcomes: " + rejected + " / " + decoded);
        return new int[]{rejected, decoded};
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
