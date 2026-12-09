package me.cortex.voxy.client.diag;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * What the mesher emits, per LOD level, since the last reset ({@code /voxy debug census reset}; a renderer reload
 * re-meshes everything, so census-after-reload approximates the resident geometry). Categories:
 * <ul>
 * <li>dark: faces with block light 0 and sky light 0 (cave walls, aquifers, faces under overhangs), the candidates
 * for cave culling;</li>
 * <li>translucent: water, glass, ice;</li>
 * <li>double-sided: quads drawn from both sides (leaf cards, cross plants and similar);</li>
 * <li>directional: everything else (full block faces).</li>
 * </ul>
 */
public final class QuadCensus {
    public static final int LEVELS = 5;
    private static final int TOTAL = 0, DARK = 1, TRANSLUCENT = 2, DOUBLE_SIDED = 3, SECTIONS = 4, FIELDS = 5;
    private static final AtomicLongArray COUNTS = new AtomicLongArray(LEVELS * FIELDS);

    private QuadCensus() {
    }

    public static void add(int level, long total, long dark, long translucent, long doubleSided) {
        int base = Math.min(Math.max(level, 0), LEVELS - 1) * FIELDS;
        COUNTS.addAndGet(base + TOTAL, total);
        COUNTS.addAndGet(base + DARK, dark);
        COUNTS.addAndGet(base + TRANSLUCENT, translucent);
        COUNTS.addAndGet(base + DOUBLE_SIDED, doubleSided);
        COUNTS.incrementAndGet(base + SECTIONS);
    }

    public static void reset() {
        for (int i = 0; i < COUNTS.length(); i++) COUNTS.set(i, 0);
    }

    public static String describe() {
        StringBuilder sb = new StringBuilder();
        long allTotal = 0, allDark = 0, allTranslucent = 0, allDouble = 0;
        for (int l = 0; l < LEVELS; l++) {
            int base = l * FIELDS;
            long total = COUNTS.get(base + TOTAL);
            if (total == 0) continue;
            long dark = COUNTS.get(base + DARK), translucent = COUNTS.get(base + TRANSLUCENT), dbl = COUNTS.get(base + DOUBLE_SIDED);
            allTotal += total;
            allDark += dark;
            allTranslucent += translucent;
            allDouble += dbl;
            sb.append(String.format(Locale.ROOT, "L%d: %d sections, %d quads (%.0f per section): dark %.1f%%, translucent %.1f%%, double-sided %.1f%%%n",
                    l, COUNTS.get(base + SECTIONS), total, total / (double) Math.max(1, COUNTS.get(base + SECTIONS)),
                    pct(dark, total), pct(translucent, total), pct(dbl, total)));
        }
        sb.append(String.format(Locale.ROOT, "all: %d quads: dark %.1f%%, translucent %.1f%%, double-sided %.1f%%",
                allTotal, pct(allDark, allTotal), pct(allTranslucent, allTotal), pct(allDouble, allTotal)));
        return sb.toString();
    }

    private static double pct(long part, long total) {
        return total == 0 ? 0 : part * 100.0 / total;
    }
}
