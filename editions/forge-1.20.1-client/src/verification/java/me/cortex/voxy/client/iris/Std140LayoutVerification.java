package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.UType;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * verifyStd140Layout (1.47.5, H7): every offset UniformBlockLayout gives is the std140 offset of that member in
 * declaration order (computed here independently), and the block size covers the members in whole vec4s. 1.47.4 put a
 * vec2 after a mat3 4 bytes past where GLSL read it.
 */
public class Std140LayoutVerification {
    public static void main(String[] args) {
        Random random = new Random(1475);
        UType[] all = UType.values();
        check(List.of(UType.MAT3, UType.VEC2));
        for (int i = 0; i < 5000; i++) {
            List<UType> types = new ArrayList<>();
            for (int n = 1 + random.nextInt(14); n > 0; n--) types.add(all[random.nextInt(all.length)]);
            check(types);
        }
        System.out.println("OK: std140 offsets for 5001 uniform blocks");
    }

    private static void check(List<UType> types) {
        List<Integer> members = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) members.add(i);
        var layout = UniformBlockLayout.layout(members, types::get);
        boolean[] seen = new boolean[types.size()];
        int std140 = 0;//bytes
        for (var slot : layout.slots()) {
            UType type = types.get(slot.member());
            if (seen[slot.member()]) fail(types + ": a member is laid out twice");
            seen[slot.member()] = true;
            int align = switch (type) { case INT, FLOAT -> 4; case VEC2, VEC2I -> 8; default -> 16; };
            std140 = (std140 + align - 1) / align * align;
            if (slot.wordOffset() * 4 != std140) fail(types + ": " + type + " at byte " + slot.wordOffset() * 4 + ", std140 " + std140);
            std140 += switch (type) {
                case INT, FLOAT -> 4; case VEC2, VEC2I -> 8; case VEC3, VEC3I -> 12; case VEC4, VEC4I -> 16;
                case MAT3 -> 48; case MAT4 -> 64;
            };
        }
        int padded = layout.paddedWords() * 4;
        if (layout.slots().size() != types.size() || padded % 16 != 0 || padded < std140) {
            fail(types + ": " + layout.slots().size() + " slots, block " + padded + " bytes for " + std140);
        }
    }

    private static void fail(String what) { System.out.println("FAILED: " + what); System.exit(1); }
}
