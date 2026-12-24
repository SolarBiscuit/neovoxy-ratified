package me.cortex.voxy.client.mixin;

/** verifyVisusVersion (1.49.0, M20): which Visus version strings have the API (0.5.0 or newer), with and without a Minecraft version. */
public class VisusVersionVerification {
    public static void main(String[] args) {
        String[] with = {"0.5.0", "0.12.0", "0.15.2", "1.0.0", "0.5", "v0.9.9", "0.12.0-mc1.20.1", "0.12.0+1.20.1", "1.20.1-0.12.0",
                "mc1.20.1-0.12.0", "mc-1.20.1-0.12.0", "MC1.20.1_0.5.0", "1.20-0.5.0", "1.0.0-1.20.1", "${version}", "dev", ""};
        String[] without = {"0.4.0", "0.4.9", "0.1", "0.4.0-mc1.20.1", "0.4.0+1.20.1", "1.20.1-0.4.0", "mc1.20.1-0.4.0", "mc-1.20.1-0.4.2",
                "1.20.1+0.4.0"};
        for (String version : with) check(version, true);
        for (String version : without) check(version, false);
        check(null, true);
        System.out.println("OK: " + (with.length + without.length + 1) + " Visus version strings");
    }

    private static void check(String version, boolean expected) {
        if (ClientVoxyMixinPlugin.visusVersionHasApi(version) != expected) {
            System.out.println("FAILED: Visus '" + version + "' should " + (expected ? "" : "not ") + "have the API");
            System.exit(1);
        }
    }
}
