package me.cortex.voxy.client.iris;

import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.include.AbsolutePackPath;

import java.util.function.Function;

/**
 * The plain-Oculus way into {@link IrisShaderPatch}: reads a program set's files through Oculus's absolute pack paths.
 * Only {@code MixinProgramSet} uses it, so it is never loaded when Visus supplies the files (see {@code compat/visus}).
 */
public final class OculusPatchSource {
    private OculusPatchSource() {
    }

    private static Function<String, String> reader(AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider) {
        return relative -> {
            AbsolutePackPath path = directory;
            for (String segment : relative.split("/")) {
                path = path.resolve(segment);
            }
            return sourceProvider.apply(path);
        };
    }

    public static void detectPackPatch(AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider) {
        IrisShaderPatch.detectPackPatch(reader(directory, sourceProvider));
    }

    public static IrisShaderPatch makePatch(ShaderPack pack, AbsolutePackPath directory, Function<AbsolutePackPath, String> sourceProvider) {
        return IrisShaderPatch.makePatch(reader(directory, sourceProvider));
    }
}
