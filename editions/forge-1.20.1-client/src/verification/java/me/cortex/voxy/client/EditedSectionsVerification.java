package me.cortex.voxy.client;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;

/** verifyEditedSections (1.50.0, NVX-020): edits reach the LODs once out of view, once, and not in a rush. */
public class EditedSectionsVerification {
    public static void main(String[] args) {
        long near = SectionPos.asLong(1, 4, 0), far = SectionPos.asLong(-20, 4, -3), gone = SectionPos.asLong(5, 4, 5);
        var sections = new EditedSections();
        sections.edited(near, 0, false);
        sections.edited(gone, 0, false);
        check(sections.take(20, 9, s -> s != gone, s -> false).isEmpty() && !sections.isEmpty(), "in view: kept for later");
        check(sections.take(40, 9, s -> true, s -> true).toLongArray()[0] == ChunkPos.asLong(1, 0), "taken out of view, unloaded one forgotten");
        check(sections.isEmpty(), "taken once");

        sections.edited(far, 100, true);
        sections.edited(far, 150, true);
        check(sections.take(100 + EditedSections.FAR_DELAY - 1, 9, s -> true, s -> true).isEmpty(), "a far edit waits");
        check(sections.take(100 + EditedSections.FAR_DELAY, 9, s -> true, s -> true).size() == 1, "later edits do not put it off");

        for (int i = 0; i < 10; i++) sections.edited(SectionPos.asLong(i, 0, 0), 0, false);
        check(sections.take(0, 4, s -> true, s -> true).size() == 4 && sections.take(0, 9, s -> true, s -> true).size() == 6, "limit, rest later");
        for (int y = 0; y < 5; y++) {
            sections.edited(SectionPos.asLong(3, y, 3), 0, false);
            sections.edited(SectionPos.asLong(9, y, 3), 0, false);
        }
        check(sections.take(0, 1, s -> true, s -> true).size() == 1 && sections.take(0, 1, s -> true, s -> true).size() == 1 && sections.isEmpty(),
                "a chunk once, whatever number of its sections were edited");

        check(!EditedSections.outOfView(SectionPos.asLong(-6, 4, 0), 0, 4, 0, 8), "6 of 8: drawn");
        check(EditedSections.outOfView(SectionPos.asLong(-7, 4, 0), 0, 4, 0, 8), "one early");
        check(EditedSections.outOfView(SectionPos.asLong(5, 4, 5), 0, 4, 0, 8), "a circle, not a square");
        check(EditedSections.outOfView(SectionPos.asLong(0, -4, 0), 0, 4, 0, 8), "far below");
        check(!EditedSections.outOfView(SectionPos.asLong(0, 4, 0), 0, 4, 0, 1), "the camera's own section");
        System.out.println("OK: edited sections");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.out.println("FAILED: " + what);
            System.exit(1);
        }
    }
}
