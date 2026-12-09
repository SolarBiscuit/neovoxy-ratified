package me.cortex.voxy.common.config.storage.rocksdb;

import me.cortex.voxy.common.Logger;
import org.rocksdb.RocksDB;
import org.rocksdb.util.Environment;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Loads the RocksDB JNI library from a stable folder ({@code .voxy/natives/rocksdbjni-<crc>}) instead of RocksJava's
 * default, which extracts a fresh ~9 MB copy to the temp folder on every launch; Windows cannot delete a loaded DLL
 * on exit, so those copies pile up forever. Stale copies left by older versions are swept from the temp folder.
 * Falls back to RocksJava's own loader if anything goes wrong.
 */
final class RocksDBNatives {
    private static boolean loaded;

    private RocksDBNatives() {
    }

    static synchronized void load() {
        if (loaded) {
            return;
        }
        try {
            loadFromStableFolder();
        } catch (Throwable t) {
            Logger.warn("Could not load RocksDB natives from the .voxy folder, using RocksDB's temp-folder loader: " + t);
            RocksDB.loadLibrary();
        }
        loaded = true;
        sweepTempCopies();
    }

    private static void loadFromStableFolder() throws IOException {
        //The jar bundles "librocksdbjni-win64.dll" (getJniLibraryFileName("rocksdb")), but RocksDB.loadLibrary(paths)
        // loads path + "/" + getJniLibraryFileName("rocksdbjni") = "librocksdbjnijni-win64.dll" (checked on 10.2.1):
        // read the first name, store under the second
        String resource = Environment.getJniLibraryFileName("rocksdb");
        String name = Environment.getJniLibraryFileName("rocksdbjni");
        byte[] library;
        try (InputStream in = RocksDB.class.getResourceAsStream("/" + resource)) {
            if (in == null) {
                throw new IOException("bundled " + resource + " not found");
            }
            library = in.readAllBytes();
        }
        CRC32 crc = new CRC32();
        crc.update(library);
        Path dir = Path.of(System.getProperty("user.dir"), ".voxy", "natives",
                "rocksdbjni-" + Long.toHexString(crc.getValue()) + "-" + library.length);
        Path target = dir.resolve(name);
        if (!Files.isRegularFile(target) || Files.size(target) != library.length) {
            Files.createDirectories(dir);
            //Unique temp name then move, so two instances starting at once never see a half-written library
            Path temporary = Files.createTempFile(dir, name, ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(temporary)) {
                    out.write(library);
                }
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException moveFailed) {
                    //Another instance may already have placed (and loaded, so locked) the same file: use theirs
                    if (!Files.isRegularFile(target) || Files.size(target) != library.length) {
                        throw moveFailed;
                    }
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        RocksDB.loadLibrary(List.of(dir.toAbsolutePath().toString()));
        Logger.info("Loaded RocksDB natives from " + target);
    }

    //Copies from RocksJava's default loader (librocksdbjni<random>.dll); ones still loaded by a running game fail to
    // delete and are skipped
    private static void sweepTempCopies() {
        try {
            Path temp = Path.of(System.getProperty("java.io.tmpdir"));
            int removed = 0;
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(temp, "librocksdbjni*")) {
                for (Path file : stream) {
                    String fileName = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (!fileName.endsWith(".dll") && !fileName.endsWith(".so") && !fileName.endsWith(".jnilib")) {
                        continue;
                    }
                    try {
                        Files.delete(file);
                        removed++;
                    } catch (IOException ignored) {
                    }
                }
            }
            if (removed != 0) {
                Logger.info("Removed " + removed + " leftover RocksDB native copies from the temp folder");
            }
        } catch (Throwable ignored) {
        }
    }
}
