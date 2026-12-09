package me.cortex.voxy.client.iris;

/** F3 / settings summary of how the current Oculus pack is wired to Voxy. */
public final class ShaderCompatStatus {
    public enum Mode {
        NONE,
        PATCHED,
        DH_IMPERSONATION,
        UNPATCHED_FALLBACK
    }

    private static volatile Mode mode = Mode.NONE;
    private static volatile String detail = "";

    private ShaderCompatStatus() {
    }

    public static void reset() {
        mode = Mode.NONE;
        detail = "";
    }

    public static void setPatched() {
        mode = Mode.PATCHED;
        detail = "voxy.json";
    }

    public static void setDhImpersonation() {
        mode = Mode.DH_IMPERSONATION;
        detail = "DISTANT_HORIZONS";
    }

    public static void setUnpatchedFallback() {
        mode = Mode.UNPATCHED_FALLBACK;
        detail = "post-composite blit";
    }

    public static Mode mode() {
        return mode;
    }

    public static String debugLine() {
        return switch (mode) {
            case PATCHED -> "Voxy shaders: patched (" + detail + ")";
            case DH_IMPERSONATION -> "Voxy shaders: DH impersonation (no voxy.json)";
            case UNPATCHED_FALLBACK -> "Voxy shaders: unpatched fallback (pack needs voxy.json)";
            case NONE -> "Voxy shaders: off";
        };
    }
}
