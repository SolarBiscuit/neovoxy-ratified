package me.cortex.voxy.client.api.ext;

import java.util.Random;

/**
 * verifyExtFog (1.49.0): the generated extension fog code (which function each extension gets, the order, nothing for an
 * extension without fog), when glslFogSplit is used, and that its formula gives the colour the double run of glslFog
 * gives for fog that is linear in the colour. That the code compiles is checked by check_shaders.py,
 * on the golden copy compared here.
 */
public class ExtFogVerification {
    private static final String PLAIN = "colour = mix(colour, voxyExt_fogData[0].rgb, clamp(dist * voxyExt_fogData[0].w, 0.0, 1.0)); builtIn *= 0.5;";
    private static final String SPLIT = "float a = clamp(position.y * voxyExt_fogData[4].w, 0.0, 1.0); transmittance = vec3(1.0 - a); scattered = voxyExt_fogData[4].rgb * a; builtIn = 0.0;";
    /** The code below for the four test extensions; check_shaders.py compiles this file in the composite shaders. */
    private static final String GOLDEN = "/ext_fog_golden.glsl";

    public static void main(String[] args) throws Exception {
        String[] ids = {"old", "none", "new", "old2"};
        String code = LodShaderExtensions.fogCode(ids, new String[]{PLAIN, " ", SPLIT, PLAIN}, new boolean[]{false, false, true, false});
        try (var in = ExtFogVerification.class.getResourceAsStream(GOLDEN)) {
            String golden = in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r\n", "\n");
            check(code.equals(golden), "generated code equals src/verification/resources" + GOLDEN + " (update it with the code)", code);
        }
        check(count(code, "uniform vec4 voxyExt_fogData[8];") == 1, "one parameter block", code);
        check(code.contains("void voxyExt_fog0(inout vec3 colour,"), "glslFog function", code);
        check(!code.contains("voxyExt_fog1"), "nothing for an extension without fog", code);
        check(code.contains("void voxyExt_fog2(vec3 position, float dist, inout vec3 transmittance,"), "glslFogSplit function", code);
        String all = code.substring(code.indexOf("vec3 voxyExt_fogAll("));
        check(count(all, "voxyExt_fog0(") == 2 && count(all, "voxyExt_fog3(") == 2, "glslFog runs on the colour and on black", code);
        check(count(all, "voxyExt_fog2(") == 1, "glslFogSplit runs once", code);
        check(all.indexOf("voxyExt_fog0(") < all.indexOf("voxyExt_fog2(") && all.indexOf("voxyExt_fog2(") < all.indexOf("voxyExt_fog3("),
                "registration order", code);
        check(code.indexOf(PLAIN) < code.indexOf("vec3 voxyExt_fogAll("), "bodies before their use", code);
        check(count(code, "{") == count(code, "}"), "balanced braces", code);

        check(LodShaderExtensions.splitFog(extension(SPLIT), 7).equals(SPLIT), "used from API 7", "");
        check(LodShaderExtensions.splitFog(extension(SPLIT), 6).isEmpty(), "not used below API 7", "");
        check(LodShaderExtensions.splitFog(extension(null), 7).isEmpty(), "null is none", "");

        Random random = new Random(1490);
        double worst = 0;
        for (int i = 0; i < 200_000; i++) {
            float alpha = i % 5 == 0 ? 0 : i % 5 == 1 ? 1 : random.nextFloat();
            float rgb = random.nextFloat() * (i % 3 == 0 ? 2 : alpha);//premultiplied, or light without coverage
            float doubled = rgb;
            float parts = rgb;
            for (int fog = 0; fog < 3; fog++) {//three extensions in turn
                float colour = random.nextFloat();
                float amount = random.nextFloat();
                float fogged = mix(doubled, colour, amount);
                doubled = alpha < 0.999f ? Math.max(fogged - mix(0, colour, amount) * (1 - alpha), 0) : fogged;
                parts = Math.max(parts * (1 - amount) + colour * amount * alpha, 0);
            }
            if (alpha == 1 || alpha < 0.999f) worst = Math.max(worst, Math.abs(doubled - parts));
        }
        check(worst < 1e-5, "both forms agree, worst difference " + worst, "");
        System.out.println("OK: extension fog code, both forms (worst difference " + worst + ")");
    }

    private static LodShaderExtension extension(String split) {
        return new LodShaderExtension() {
            @Override
            public String id() {
                return "test";
            }

            @Override
            public String glslFogSplit() {
                return split;
            }
        };
    }

    private static float mix(float a, float b, float t) {
        return a * (1 - t) + b * t;
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) n++;
        return n;
    }

    private static void check(boolean ok, String what, String code) {
        if (!ok) {
            System.out.println("FAILED: " + what + "\n" + code);
            System.exit(1);
        }
    }
}
