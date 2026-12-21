package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData.UType;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 1.47.5 (H7): std140 layout of the pack uniform block (Iris and Visus paths; T0 verifyStd140Layout). The struct has no
 * padding members, so each offset must be std140's. A mat3 used to get the vec3 padding word: later members 4 bytes off.
 */
public final class UniformBlockLayout {
    private UniformBlockLayout() {
    }

    public record Slot<T>(T member, int wordOffset) {}

    /** Members in declaration order; the size in words rounded up to a vec4 (std140 block size). */
    public record Layout<T>(List<Slot<T>> slots, int paddedWords) {}

    /** Size in words; mat3 columns each take a padded vec4 slot. */
    public static int sizeWords(UType type) {
        return switch (type) {
            case INT, FLOAT -> 1;
            case VEC2, VEC2I -> 2;
            case VEC3, VEC3I -> 3;
            case VEC4, VEC4I -> 4;
            case MAT3 -> 12;
            case MAT4 -> 16;
        };
    }

    /** Whole vec4 slots first, then an even number of vec2s, each vec3 with a scalar (or a pad word), the rest. */
    public static <T> Layout<T> layout(List<T> members, Function<T, UType> typeOf) {
        List<T> whole = new ArrayList<>(), vec2s = new ArrayList<>(), vec3s = new ArrayList<>(), scalars = new ArrayList<>();
        for (T member : members) {
            switch (typeOf.apply(member)) {
                case MAT4, MAT3, VEC4, VEC4I -> whole.add(member);
                case VEC2, VEC2I -> vec2s.add(member);
                case VEC3, VEC3I -> vec3s.add(member);
                case INT, FLOAT -> scalars.add(member);
            }
        }
        List<Slot<T>> slots = new ArrayList<>(members.size());
        int pos = 0;
        for (T member : whole) {
            slots.add(new Slot<>(member, pos));
            pos += sizeWords(typeOf.apply(member));
        }
        boolean evenVec2 = (vec2s.size() & 1) == 0;
        for (T member : evenVec2 ? vec2s : List.<T>of()) {
            slots.add(new Slot<>(member, pos));
            pos += 2;
        }
        for (T member : vec3s) {
            slots.add(new Slot<>(member, pos));
            pos += 3;
            if (!scalars.isEmpty()) slots.add(new Slot<>(scalars.remove(0), pos));
            pos += 1;
        }
        for (T member : evenVec2 ? List.<T>of() : vec2s) {
            slots.add(new Slot<>(member, pos));
            pos += 2;
        }
        for (T member : scalars) {
            slots.add(new Slot<>(member, pos));
            pos += 1;
        }
        return new Layout<>(slots, (pos + 3) & ~3);
    }
}
