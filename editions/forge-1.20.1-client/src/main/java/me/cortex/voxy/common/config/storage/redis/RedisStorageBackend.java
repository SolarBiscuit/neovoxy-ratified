package me.cortex.voxy.common.config.storage.redis;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import redis.clients.jedis.JedisPool;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.LongConsumer;

public class RedisStorageBackend extends StorageBackend {
    private final JedisPool pool;
    private final String user;
    private final String password;
    private final byte[] WORLD;
    private final byte[] MAPPINGS;

    public RedisStorageBackend(String host, int port, String prefix) {
        this(host, port, prefix, null, null);
    }

    public RedisStorageBackend(String host, int port, String prefix, String user, String password) {
        this(host, port, prefix, user, password, false);
    }

    /** @param tls 1.48.0, opt-in: encrypted, and the server's certificate must be valid for {@code host} */
    public RedisStorageBackend(String host, int port, String prefix, String user, String password, boolean tls) {
        //1.47.6: credentials go to the pool (it authenticates each new connection) instead of an AUTH before every
        // operation, and connect/read time out after 5 s instead of hanging a storage thread on a dead server
        var client = redis.clients.jedis.DefaultJedisClientConfig.builder().timeoutMillis(5000).user(user).password(password);
        if (tls) {
            var parameters = new javax.net.ssl.SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");//Jedis does not compare the host name by itself
            client.ssl(true).sslParameters(parameters);
        }
        this.pool = new JedisPool(new org.apache.commons.pool2.impl.GenericObjectPoolConfig<>(),
                new redis.clients.jedis.HostAndPort(host, port), client.build());
        this.user = user;
        this.password = password;
        this.WORLD = (prefix+"world_sections").getBytes(StandardCharsets.UTF_8);
        this.MAPPINGS = (prefix+"id_mappings").getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void iteratePositions(int level , LongConsumer consumer) {
        throw new IllegalStateException("Not yet implemented");
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        try (var jedis = this.pool.getResource()) {
            var result = jedis.hget(WORLD, longToBytes(key));
            if (result == null) {
                return null;
            }
            //Check before copying: an oversized (corrupt) value would otherwise write past the scratch buffer
            if (result.length == 0 || result.length > scratch.size) {
                throw new me.cortex.voxy.common.config.section.CorruptSectionDataException(
                        "Stored section value is " + result.length + " bytes (scratch " + scratch.size + ")");
            }
            //Need to copy to native memory
            UnsafeUtil.memcpy(result, scratch.address);
            return scratch.subSize(result.length);
        }
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        try (var jedis = this.pool.getResource()) {
            var buffer = new byte[(int) data.size];
            UnsafeUtil.memcpy(data.address, buffer);
            jedis.hset(WORLD, longToBytes(key), buffer);
        }
    }

    @Override
    public void deleteSectionData(long key) {
        try (var jedis = this.pool.getResource()) {
            jedis.hdel(WORLD, longToBytes(key));
        }
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        try (var jedis = this.pool.getResource()) {
            var buffer = new byte[data.remaining()];
            data.get(buffer);
            data.rewind();
            jedis.hset(MAPPINGS, intToBytes(id), buffer);
        }
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        try (var jedis = this.pool.getResource()) {
            var mappings = jedis.hgetAll(MAPPINGS);
            var out = new Int2ObjectOpenHashMap<byte[]>();
            if (mappings == null) {
                return out;
            }
            for (var entry : mappings.entrySet()) {
                if (entry.getKey().length != 4) {//1.47.6: a corrupt key is skipped (bytesToInt read past a short one)
                    me.cortex.voxy.common.Logger.error("Skipping a Redis id mapping with a " + entry.getKey().length + " byte key");
                    continue;
                }
                out.put(bytesToInt(entry.getKey()), entry.getValue());
            }
            return out;
        }
    }

    @Override
    public void flush() {

    }

    @Override
    public void close() {
        this.pool.close();
    }

    private static byte[] intToBytes(int i) {
        return new byte[] {(byte)(i>>24), (byte)(i>>16), (byte)(i>>8), (byte) i};
    }
    private static int bytesToInt(byte[] i) {
        return (Byte.toUnsignedInt(i[0])<<24)|(Byte.toUnsignedInt(i[1])<<16)|(Byte.toUnsignedInt(i[2])<<8)|(Byte.toUnsignedInt(i[3]));
    }

    private static byte[] longToBytes(long l) {
        byte[] result = new byte[Long.BYTES];
        for (int i = Long.BYTES - 1; i >= 0; i--) {
            result[i] = (byte)(l & 0xFF);
            l >>= Byte.SIZE;
        }
        return result;
    }

    private static long bytesToLong(final byte[] b) {
        long result = 0;
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            result |= (b[i] & 0xFF);
        }
        return result;
    }

    public static class Config extends StorageConfig {
        public String host;
        public int port;
        public String prefix;
        //Optional; 1.48.0
        public String user;
        public String password;
        public boolean tls = false;

        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new RedisStorageBackend(this.host, this.port, ctx.substituteString(this.prefix),
                    this.user, this.password, this.tls);
        }

        public static String getConfigTypeName() {
            return "Redis";
        }
    }
}
