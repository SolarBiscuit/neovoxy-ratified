package me.cortex.voxy.client;

import java.nio.file.Path;

/** 1.47.6: real addresses keep the folder the old ":" to "_" rule gave them; anything else is sanitised and stays inside the base. */
public final class ServerFolderNameVerification {
    public static void main(String[] args) {
        String[] unchanged = {"play.example.com", "1.2.3.4:25565", "[::1]:25565", "mc_server-1", "mc.exämple.de", "LOCALHOST"};
        for (String ip : unchanged) check(ServerFolderName.of(ip), ip.replace(":", "_"), ip);
        String[][] sanitised = {{"../x", ".._x"}, {"a/b", "a_b"}, {"a\\b", "a_b"}, {"CON", "_CON"}, {"nul.txt", "_nul.txt"},
                {"a*b?c", "a_b_c"}, {"", "UNKNOWN"}, {".", "UNKNOWN"}, {"..", "UNKNOWN"}, {null, "UNKNOWN"}};
        for (String[] c : sanitised) check(ServerFolderName.of(c[0]), c[1], c[0]);
        Path base = Path.of("base").toAbsolutePath().normalize();
        for (String ip : new String[]{"..", "../..", "/etc", "a/../../b", "C:\\x"}) {
            Path p = ServerFolderName.resolve(base, ip);
            if (!p.startsWith(base) || p.equals(base)) throw new AssertionError(ip + " resolved outside the base: " + p);
        }
        System.out.println("OK: server folder names for " + (unchanged.length + sanitised.length + 5) + " addresses");
    }

    private static void check(String got, String want, String ip) {
        if (!want.equals(got)) throw new AssertionError("\"" + ip + "\": got \"" + got + "\", want \"" + want + "\"");
    }
}
