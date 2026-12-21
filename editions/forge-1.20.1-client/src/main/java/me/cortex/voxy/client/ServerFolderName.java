package me.cortex.voxy.client;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 1.47.6 (H20): the LOD save folder of a multiplayer server, from its server list address. Every name the old rule
 * (":" to "_") gave a real address is unchanged, so existing LOD caches stay found: letters and digits (any script),
 * ".", "-", "_", "[" and "]" are kept. Anything else (a path separator, "*", "?", "<", ">", "|", a control character) becomes "_",
 * "", "." and ".." become UNKNOWN, a Windows device name gets a "_" prefix, and the result must stay inside the base.
 * The address comes from the user's own server list (not the server), so this is hardening, not a trust boundary.
 */
public final class ServerFolderName {
    private ServerFolderName() {
    }

    public static String of(String address) {
        if (address == null) return "UNKNOWN";
        StringBuilder out = new StringBuilder(address.length());
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            boolean keep = Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_' || c == '[' || c == ']';
            out.append(keep ? c : '_');
        }
        String name = out.toString();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return "UNKNOWN";
        String stem = name.toUpperCase(Locale.ROOT);
        int dot = stem.indexOf('.');
        if (dot >= 0) stem = stem.substring(0, dot);
        if (stem.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) name = "_" + name;
        return name;
    }

    /** base/name, or base/UNKNOWN should the name still leave base. */
    public static Path resolve(Path base, String address) {
        Path root = base.toAbsolutePath().normalize();
        Path child = root.resolve(of(address)).normalize();
        return child.startsWith(root) && !child.equals(root) ? child : root.resolve("UNKNOWN");
    }
}
