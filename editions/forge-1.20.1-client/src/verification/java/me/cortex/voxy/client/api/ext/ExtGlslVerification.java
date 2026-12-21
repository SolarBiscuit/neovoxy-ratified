package me.cortex.voxy.client.api.ext;

import java.util.ArrayList;

/**
 * verifyExtGlsl (1.47.4): uniform blocks inside comments are not kept alive (their #define named a block that does
 * not exist, and the extension failed to compile), live blocks still are, and the text is unchanged otherwise.
 */
public class ExtGlslVerification {
    public static void main(String[] args) {
        String glsl = """
                // uniform Old { float x; };
                /* uniform Older {
                   vec4 y;
                }; */
                layout(std140) uniform Live { vec4 atmos_Lod; } liveBlock;
                float f() { return 1.0; } // trailing comment
                """;
        var macros = new ArrayList<String>();
        String out = LodShaderExtensions.markUniformBlocks(glsl, macros);
        check(macros.size() == 1, "one block marked, got " + macros);
        check(out.contains("#define " + macros.get(0) + " (floatBitsToUint(liveBlock.atmos_Lod.x))"), "live block kept:\n" + out);
        check(!out.contains("Old.") && !out.contains("Older."), "commented blocks not read:\n" + out);
        check(out.replaceAll("\\n#define VOXY_EXT_KEEP_BLOCK_\\d+ \\([^\\n]*\\)\\n", "").equals(glsl), "source otherwise unchanged:\n" + out);

        String masked = LodShaderExtensions.maskComments(glsl);
        check(masked.length() == glsl.length(), "mask keeps offsets");
        check(masked.chars().filter(c -> c == '\n').count() == glsl.chars().filter(c -> c == '\n').count(), "mask keeps lines");
        System.out.println("OK: comment-masked uniform block marking");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.out.println("FAILED: " + what);
            System.exit(1);
        }
    }
}
