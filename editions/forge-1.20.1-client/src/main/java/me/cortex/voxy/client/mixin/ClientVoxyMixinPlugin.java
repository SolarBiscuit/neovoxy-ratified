package me.cortex.voxy.client.mixin;

import net.minecraftforge.fml.loading.LoadingModList;
import net.minecraftforge.fml.loading.moddiscovery.ModFileInfo;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Must not touch any other {@code me.cortex.voxy} class: loading VoxyCommon here runs its static init (Logger,
 * Serialization) while mixin configs are still being prepared, so other mods' mixins into those classes (Voxy SeedGen's
 * VoxyLoggerMixin) fail with "loaded too early". Mod checks read Forge's LoadingModList directly.
 */
public class ClientVoxyMixinPlugin implements IMixinConfigPlugin {
    private static boolean valkyrienSkiesInstalled;
    private static boolean nvidiumInstalled;
    private static boolean irisInstalled;
    private static boolean visusApiInstalled;
    private static boolean createInstalled;
    private static boolean simpleBackupsInstalled;

    @Override
    public void onLoad(String mixinPackage) {
        valkyrienSkiesInstalled = isModLoaded("valkyrienskies");
        nvidiumInstalled = isModLoaded("nvidium");
        irisInstalled = isModLoaded("iris")
                || isModLoaded("oculus");
        //The Create compat links Create 6 / Flywheel 1.0 internals; with Create 0.5.x (old Flywheel) its classes fail to
        // load during renderer init (startup crash), so only enable it for compatible versions
        visusApiInstalled = hasVisusApi();
        createInstalled = isCreateCompatible();
        simpleBackupsInstalled = isModLoaded("simplebackups");
    }

    /**
     * Create 6+ with Flywheel 1.0+ (the versions the Create compat is written against). Computed on each call: mixin
     * plugins may be loaded by a different class loader than game code, so state set in onLoad is not shared.
     */
    public static boolean isCreateCompatible() {
        return isModLoaded("create") && majorVersion("create") >= 6 && majorVersion("flywheel") >= 1;
    }

    /**
     * Visus 0.5.0 or newer is loaded, which has the LOD API (visus-api 0.1.0). NeoVoxy then talks to Visus through that API
     * and applies no Oculus mixin (except the vanilla LevelRenderer one). Older Visus keeps the plain-Oculus mixins: it has
     * the same net.irisshaders.* classes. Computed on each call, see {@link #isCreateCompatible()}.
     */
    public static boolean hasVisusApi() {
        if (!isModLoaded("visus")) return false;
        return visusVersionHasApi(modVersion("visus"));
    }

    /** "1.20.1-", "mc1.20.1-", "mc-1.20.1-" and the like in front of the mod's own version. */
    private static final java.util.regex.Pattern MC_VERSION_PREFIX =
            java.util.regex.Pattern.compile("^(?:mc-?)?1\\.\\d+(?:\\.\\d+)?[-+_](?=\\d)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Visus 0.5.0 or newer by its version string; true when there is none to read. No game classes (verifyVisusVersion). */
    static boolean visusVersionHasApi(String version) {
        if (version == null) return true;
        try {
            //1.49.0 (M20): "1.20.1-0.4.0" was read as version 1.20
            version = MC_VERSION_PREFIX.matcher(version).replaceFirst("");
            String[] parts = version.split("[^0-9]+");
            int index = parts.length > 0 && parts[0].isEmpty() ? 1 : 0;
            if (parts.length <= index) return true;//Not a version number (a development build): assume the current API
            int major = Integer.parseInt(parts[index]);
            int minor = parts.length > index + 1 ? Integer.parseInt(parts[index + 1]) : 0;
            return major > 0 || minor >= 5;
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean isModLoaded(String modId) {
        LoadingModList list = LoadingModList.get();
        return list != null && list.getModFileById(modId) != null;
    }

    private static String modVersion(String modId) {
        LoadingModList list = LoadingModList.get();
        ModFileInfo info = list == null ? null : list.getModFileById(modId);
        return info == null ? null : info.versionString();
    }

    private static int majorVersion(String modId) {
        try {
            String version = modVersion(modId);
            if (version == null) return -1;
            int end = 0;
            while (end < version.length() && Character.isDigit(version.charAt(end))) end++;
            return end == 0 ? -1 : Integer.parseInt(version.substring(0, end));
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!mixinClassName.contains(".iris.")) {
            return true;
        }
        if (!irisInstalled) {
            return false;
        }
        //With Visus none of the Oculus mixins applies: the Visus API replaces them. MixinLevelRenderer targets vanilla
        return !visusApiInstalled || mixinClassName.endsWith(".MixinLevelRenderer");
    }

    @Override public List<String> getMixins() {
        List<String> mixins = new ArrayList<>();
        if (valkyrienSkiesInstalled && !nvidiumInstalled) {
            mixins.add("sodium.MixinSodiumWorldRendererVS");
        } else {
            mixins.add("sodium.MixinDefaultChunkRenderer");
        }
        if (createInstalled) {
            mixins.add("create.MixinVisualizationManagerImpl");
            mixins.add("create.AccessorAbstractEntityVisual");
            mixins.add("create.MixinSafeBlockEntityRenderer");
            mixins.add("create.MixinContraptionEntityRenderer");
            mixins.add("create.MixinContraptionVisual");
        }
        if (simpleBackupsInstalled) {
            mixins.add("simplebackups.MixinBackupThread");
        }

        return mixins;
    }

    @Override
    public String getRefMapperConfig() { return null; }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
