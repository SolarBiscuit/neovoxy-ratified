package me.cortex.voxy.common.world;

import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;

import static me.cortex.voxy.common.world.WorldEngine.*;

/** 1.20.1 Forge 的区段聚合器，沿父级 LOD 层传播体素和邻居脏标记。 */
public class WorldUpdater {
    /** 在调用线程完成区段写入；返回前调用方可以释放输入快照。 */
    public static void insertUpdate(WorldEngine into, VoxelizedSection section) {

        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (section.x+512)>>10;
            section.setPosition(section.x-(sector<<10), section.y+16+(256-32-sector*30), section.z);//Note sector size mult is 30 because the top chunk is replicated (and so is bottom chunk)
        }

        if (!into.isLive) throw new IllegalStateException("World is not live");
        seedFreshSections(into, section);
        boolean shouldCheckEmptiness = false;
        //Every acquired section is tracked here and nulled before it is released, so the finally block releases
        // exactly the sections still held if anything throws (else the world could never go idle)
        WorldSection previousSection = null;
        WorldSection worldSection = null;
        try {
            for (int lvl = 0; lvl <= MAX_LOD_LAYER; lvl++) {
                worldSection = into.acquire(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));

                int emptinessStateChange = 0;
                long status;
                //One writer per section at a time: two ingests of the same section (chunk load + reingest, duplicate
                // queue entries) each applied the full non-air delta computed from interleaved old values, so the count
                // drifted and the persisted child-existence mask could claim "empty" while blocks exist (a LOD hole)
                synchronized (worldSection) {
                    //Propagate the child existence state of the previous iteration to this section
                    if (lvl != 0 && shouldCheckEmptiness) {
                        emptinessStateChange = worldSection.updateEmptyChildState(previousSection);
                        //We kept the previous section acquired, so we need to release it
                        var prev = previousSection;
                        previousSection = null;
                        prev.release();
                    }

                    status = insertSectionLvlIntoWorld(into, section, worldSection);
                    int airCount = (int) ((status>>1)&0x1FFF);

                    if (lvl == 0) {
                        int nonAirCountDelta = section.lvl0NonAirCount-(4096-airCount);
                        if (nonAirCountDelta != 0) {
                            worldSection.addNonEmptyBlockCount(nonAirCountDelta);
                            emptinessStateChange = worldSection.updateLvl0State() ? 2 : 0;
                        }
                    }
                }
                boolean didStateChange = (status&1)==1;

                if (didStateChange||(emptinessStateChange!=0)) {
                    //TODO: somehow foward the neighbors that are facing the updated area, this allows forwarding to the dirty consumer
                    // which can decide wether to dispatch mesh rebuilds to the surounding sections
                    //Bitmask of neighboring sections
                    //Note, this may be zero (this is more likely to occure at higher lod levels) if it doesnt face any neighbors
                    int neighbors = 0;
                    if (didStateChange) {
                        neighbors |= ((section.y^(section.y-1))>>(lvl+1))==0?0:1<<0;//Down
                        neighbors |= ((section.y^(section.y+1))>>(lvl+1))==0?0:1<<1;//Up
                        neighbors |= ((section.x^(section.x-1))>>(lvl+1))==0?0:1<<2;//-x
                        neighbors |= ((section.x^(section.x+1))>>(lvl+1))==0?0:1<<3;//+x
                        neighbors |= ((section.z^(section.z-1))>>(lvl+1))==0?0:1<<4;//-z
                        neighbors |= ((section.z^(section.z+1))>>(lvl+1))==0?0:1<<5;//+z
                    }

                    into.markDirty(worldSection, (didStateChange?UPDATE_TYPE_BLOCK_BIT:0)|(emptinessStateChange!=0?UPDATE_TYPE_CHILD_EXISTENCE_BIT:0), neighbors);
                }

                //Need to release the section after using it
                if (didStateChange||(emptinessStateChange==2)) {
                    if (emptinessStateChange==2) {
                        //Major state emptiness change, bubble up
                        shouldCheckEmptiness = true;
                        //Dont release the section, it will be released on the next loop
                        previousSection = worldSection;
                        worldSection = null;
                    } else {
                        //Propagate up without state change
                        shouldCheckEmptiness = false;
                        previousSection = null;
                        var ws = worldSection;
                        worldSection = null;
                        ws.release();
                    }
                } else {
                    //If nothing changed just need to release, dont need to update parent mips
                    var ws = worldSection;
                    worldSection = null;
                    ws.release();
                    break;
                }
            }
        } finally {
            if (worldSection != null) {
                worldSection.release();
            }
            if (previousSection != null) {
                previousSection.release();
            }
        }
    }


    //Highest level searched for a coarser section to seed from (Voxy SeedGen writes coarse roots above MAX_LOD_LAYER)
    private static final int MAX_SEED_SOURCE_LEVEL = 15;

    /**
     * Distant generators (Voxy SeedGen, Voxy Server Side) write coarse levels without the finer levels under them. The
     * first chunk ingested into such an area created its finer sections as air apart from that one chunk, and once the
     * renderer refined into them the rest of the area was gone: holes showing caves and sky where the coarse LOD was
     * fine, appearing at the render edge as chunks loaded. Every section on this chunk's path that storage did not have
     * is first filled from the nearest coarser section that exists (top down, so each level seeds the next), then the
     * chunk is written over it as usual.
     */
    private static void seedFreshSections(WorldEngine into, VoxelizedSection section) {
        //A LOD 0 section that storage already had means its whole path did too (parents are built from it)
        {
            var lvl0 = into.acquire(0, section.x >> 1, section.y >> 1, section.z >> 1);
            boolean fresh = lvl0.createdEmpty;
            lvl0.release();
            if (!fresh) return;
        }
        synchronized (into.seedLock(section.x >> (MAX_LOD_LAYER + 1), section.y >> (MAX_LOD_LAYER + 1), section.z >> (MAX_LOD_LAYER + 1))) {
            seedFreshPath(into, section);
        }
    }

    private static void seedFreshPath(WorldEngine into, VoxelizedSection section) {
        WorldSection[] path = new WorldSection[MAX_LOD_LAYER + 1];
        boolean[] seeded = new boolean[MAX_LOD_LAYER + 1];
        boolean anySeeded = false;
        try {
            for (int lvl = MAX_LOD_LAYER; lvl >= 0; lvl--) {
                var ws = into.acquire(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
                path[lvl] = ws;
                boolean fresh;
                synchronized (ws) {
                    fresh = ws.takeCreatedEmpty() && isAllAir(ws);
                }
                if (!fresh) continue;
                WorldSection source = lvl < MAX_LOD_LAYER ? path[lvl + 1] : null;
                WorldSection owned = source == null ? findStoredAncestor(into, ws) : null;
                if (owned != null) source = owned;
                try {
                    if (source == null) continue;
                    synchronized (ws) {
                        //Another ingest may have written this section since the check above (the lock was dropped)
                        if (!isAllAir(ws)) continue;
                        int nonAir = upsampleInto(source, ws);
                        if (nonAir == 0) continue;
                        if (lvl == 0) {
                            ws.addNonEmptyBlockCount(nonAir);
                            ws.updateLvl0State();
                        }
                    }
                    seeded[lvl] = true;
                    anySeeded = true;
                } finally {
                    if (owned != null) owned.release();
                }
            }
            if (!anySeeded) return;
            //Bottom up: tell each parent its seeded child holds blocks, then queue saving and meshing
            for (int lvl = 0; lvl <= MAX_LOD_LAYER; lvl++) {
                int childChange = 0;
                if (lvl > 0 && seeded[lvl - 1]) {
                    synchronized (path[lvl]) {
                        childChange = path[lvl].updateEmptyChildState(path[lvl - 1]);
                    }
                }
                if (seeded[lvl] || childChange != 0) {
                    into.markDirty(path[lvl], (seeded[lvl] ? UPDATE_TYPE_BLOCK_BIT : 0)
                            | (childChange != 0 || (lvl == 0 && seeded[0]) ? UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0),
                            seeded[lvl] ? 0b111111 : 0);
                }
            }
        } finally {
            for (var ws : path) {
                if (ws != null) ws.release();
            }
        }
    }

    private static boolean isAllAir(WorldSection section) {
        for (long voxel : section.data) {
            if (!Mapper.isAir(voxel) || Mapper.isSurfaceCarrier(voxel)) return false;
        }
        return true;
    }

    /**
     * Nearest coarser section above {@code section} that storage has and that holds blocks, acquired, or null.
     * acquireIfExists only returns null on a real storage miss for the loading thread: a section another probe
     * created as air (still cached) comes back too, so empty ancestors are skipped and the walk goes on up.
     */
    private static WorldSection findStoredAncestor(WorldEngine into, WorldSection section) {
        for (int lvl = section.lvl + 1; lvl <= MAX_SEED_SOURCE_LEVEL; lvl++) {
            int shift = lvl - section.lvl;
            var ancestor = into.acquireIfExists(lvl, section.x >> shift, section.y >> shift, section.z >> shift);
            if (ancestor == null) continue;
            boolean usable;
            synchronized (ancestor) {
                usable = !ancestor.createdEmpty && !isAllAir(ancestor);
            }
            if (usable) return ancestor;
            ancestor.release();
        }
        return null;
    }

    /** Copies the coarser {@code from} (an ancestor) into {@code to}, each coarse voxel filling the finer ones it covers. */
    private static int upsampleInto(WorldSection from, WorldSection to) {
        int shift = from.lvl - to.lvl;
        long[] src = from.data;
        long[] dst = to.data;
        int nonAir = 0;
        for (int y = 0; y < 32; y++) {
            int gy = (to.y << 5) + y;
            int ly = (gy >> shift) - (from.y << 5);
            //A surface carrier stands for the bottom half of its coarse voxel
            boolean lowerHalf = ((gy >> (shift - 1)) & 1) == 0;
            for (int z = 0; z < 32; z++) {
                int lz = (((to.z << 5) + z) >> shift) - (from.z << 5);
                for (int x = 0; x < 32; x++) {
                    int lx = (((to.x << 5) + x) >> shift) - (from.x << 5);
                    long voxel = src[WorldSection.getIndex(lx, ly, lz)];
                    if (Mapper.isSurfaceCarrier(voxel)) {
                        voxel = lowerHalf ? Mapper.restoreSurfaceCarrier(voxel) : Mapper.clearSurfaceCarrier(voxel);
                    }
                    dst[WorldSection.getIndex(x, y, z)] = voxel;
                    if (!Mapper.isAir(voxel)) nonAir++;
                }
            }
        }
        return nonAir;
    }

    private static long insertSectionLvlIntoWorld(WorldEngine into, VoxelizedSection section, WorldSection worldSection) {
        final long[] vdat = section.section;
        final int lvl = worldSection.lvl;

        final int msk = (1<<(lvl+1))-1;
        final int bx = (section.x&msk)<<(4-lvl);
        final int by = (section.y&msk)<<(4-lvl);
        final int bz = (section.z&msk)<<(4-lvl);

        int airCount = 0;
        boolean didStateChange = false;
        WorldSection belowWorldSection = null;
        boolean belowDidStateChange = false;


        //TODO: remove the nonAirCountDelta stuff if level != 0

        try {
            {//Do a bunch of funny math
                var secD = worldSection.data;
                int baseSec = bx | (bz << 5) | (by << 10);
                if (lvl == 0) {
                    final int secMsk = 0b1100|(0xf << 5) | (0xf << 10);
                    final int iSecMsk1 = (~secMsk) + 1;

                    int secIdx = 0;

                    //TODO rotate the loop parralelization
                    // i.e. instead of doing 4 consecutive blocks, which would all be in the same cache line
                    // do 4 seperate rows so they are in different cache lines, should allow
                    // more instruction pipelining (in theory)
                    for (int i = 0; i <= 0xFFF; i+=4) {
                        int cSecIdx = secIdx + baseSec;
                        secIdx = (secIdx + iSecMsk1) & secMsk;

                        long oldId0 = secD[cSecIdx+0]; secD[cSecIdx+0] = vdat[i+0];
                        long oldId1 = secD[cSecIdx+1]; secD[cSecIdx+1] = vdat[i+1];
                        long oldId2 = secD[cSecIdx+2]; secD[cSecIdx+2] = vdat[i+2];
                        long oldId3 = secD[cSecIdx+3]; secD[cSecIdx+3] = vdat[i+3];

                        airCount += Mapper.isAir(oldId0)?1:0; didStateChange |= vdat[i+0] != oldId0;
                        airCount += Mapper.isAir(oldId1)?1:0; didStateChange |= vdat[i+1] != oldId1;
                        airCount += Mapper.isAir(oldId2)?1:0; didStateChange |= vdat[i+2] != oldId2;
                        airCount += Mapper.isAir(oldId3)?1:0; didStateChange |= vdat[i+3] != oldId3;
                    }
                } else {
                    int baseVIdx = VoxelizedSection.getBaseIndexForLevel(lvl);

                    int secMsk = 0xF >> lvl;
                    secMsk |= (secMsk << 5) | (secMsk << 10);
                    int iSecMsk1 = (~secMsk) + 1;

                    int secIdx = 0;
                    //TODO: manually unroll and do e.g. 4 iterations per loop
                    for (int i = baseVIdx; i <= (0xFFF >> (lvl * 3)) + baseVIdx; i++) {
                        int cSecIdx = secIdx + baseSec;
                        secIdx = (secIdx + iSecMsk1) & secMsk;
                        long newId = vdat[i];
                        if (Mapper.isSurfaceCarrier(newId)) {
                            if (((cSecIdx >> 10) & 31) != 0 && !Mapper.isAir(secD[cSecIdx - (1 << 10)])) {
                                int belowIndex = cSecIdx - (1 << 10);
                                long below = Mapper.applySurfaceCarrier(secD[belowIndex], newId);
                                didStateChange |= below != secD[belowIndex];
                                secD[belowIndex] = below;
                                newId = Mapper.clearSurfaceCarrier(newId);
                            } else if (((cSecIdx >> 10) & 31) == 0) {
                                if (belowWorldSection == null) {
                                    belowWorldSection = into.acquire(lvl, worldSection.x, worldSection.y - 1, worldSection.z);
                                }
                                int belowIndex = (31 << 10) | (cSecIdx & 0x3FF);
                                //1.45.1: the section below has its own writers (an ingest of the chunk section under this
                                // one): read-modify-write its voxel under its monitor, or one of the two writes was lost and
                                // saved. Lock order is always this section, then the one below at the same level, and no
                                // writer holds a lower section's monitor while taking a higher one, so this cannot deadlock
                                synchronized (belowWorldSection) {
                                    long oldBelow = belowWorldSection.data[belowIndex];
                                    if (!Mapper.isAir(oldBelow)) {
                                        long below = Mapper.applySurfaceCarrier(oldBelow, newId);
                                        belowDidStateChange |= below != oldBelow;
                                        belowWorldSection.data[belowIndex] = below;
                                        newId = Mapper.clearSurfaceCarrier(newId);
                                    } else {
                                        newId = Mapper.restoreSurfaceCarrier(newId);
                                    }
                                }
                            } else {
                                newId = Mapper.restoreSurfaceCarrier(newId);
                            }
                        }
                        long oldId = secD[cSecIdx];
                        didStateChange |= newId != oldId;
                        secD[cSecIdx] = newId;
                    }
                }
            }

            if (belowWorldSection != null && belowDidStateChange) {
                into.markDirty(belowWorldSection, UPDATE_TYPE_BLOCK_BIT, 1 << 1);
            }
        } finally {
            if (belowWorldSection != null) {
                belowWorldSection.release();
            }
        }

        long status = 0;
        status |= didStateChange?1:0;
        status |= Integer.toUnsignedLong(airCount)<<1;//VERY VERY VERY IMPORTANT NOTE: IS 13 BITS BIG NOT 12 BITS (since it can be 4096 which is 6 bits large)
        return status;
    }
}
