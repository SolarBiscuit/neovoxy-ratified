package me.cortex.voxy.client.compat;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraftforge.fml.ModList;

/**
 * Shapes a per-state LOD model cannot hold, because they slope or depend on the neighbouring blocks. The mesher packs
 * them into the 8 size bits of unmerged quads and the vertex shader applies them (quad_util.glsl applyLodShape):
 * <ul>
 * <li>Rails: ascending rails slope up a block instead of lying flat. With RatSlabs, rails on a bottom slab sit half a
 * block lower and the rails joining them slope over half a block, by the same rules as RatSlabs' RailRamp.</li>
 * <li>Twigs floor items (pebbles, twigs, seashells, "Twigs compatibility"): half a block lower on a bottom slab with
 * RatSlabs, and the top face takes one of four rotations per position like their random blockstate variants.</li>
 * </ul>
 * Payload: bits 0-1 height code at the low end of the ramp axis, 2-3 at the high end, 4 ramp along Z (else X),
 * 5-6 top face UV rotation. Height codes: 0 = 0, 1 = -0.5, 2 = +0.5, 3 = +1 block.
 */
public final class LodGroundShapes {
    /** Model shape bits (ModelFactory.getLodShape): rail shape ordinal + 1, or 0 for no rail. */
    public static final int RAIL_SHAPE_MASK = 0xF;
    public static final int BOTTOM_SLAB = 1 << 4;
    public static final int FLOOR_ITEM = 1 << 5;

    private static final String TWIGS_FLOOR_ITEM = "com.ninni.twigs.block.FloorItemBlock";
    private static final RailShape[] RAIL_SHAPES = RailShape.values();
    private static Boolean ratSlabs;

    /** The shape bits of the voxel at section-local x, y, z (0 when unknown or outside the reachable neighbours). */
    public interface ShapeLookup {
        int shapeAt(int x, int y, int z);
    }

    private LodGroundShapes() {
    }

    public static boolean ratSlabsLoaded() {
        Boolean loaded = ratSlabs;
        if (loaded == null) {
            loaded = ModList.get() != null && ModList.get().isLoaded("ratslabs");
            ratSlabs = loaded;
        }
        return loaded;
    }

    /** Shape bits for a block state, part of the model's deduplication key. */
    public static int classify(BlockState state) {
        int shape = 0;
        if (state.getBlock() instanceof BaseRailBlock rail) {
            try {
                shape |= state.getValue(rail.getShapeProperty()).ordinal() + 1;
            } catch (Throwable ignored) {
            }
        }
        if (ratSlabsLoaded() && isBottomSlab(state)) {
            shape |= BOTTOM_SLAB;
        }
        if (VoxyConfig.CONFIG.twigsCompatibility && isTwigsFloorItem(state)) {
            shape |= FLOOR_ITEM;
        }
        return shape;
    }

    /** Whether the model's quads carry a shape payload (and are never merged). */
    public static boolean hasShapedQuads(int shape) {
        return (shape & (RAIL_SHAPE_MASK | FLOOR_ITEM)) != 0;
    }

    public static boolean isRail(int shape) {
        return (shape & RAIL_SHAPE_MASK) != 0;
    }

    private static boolean isBottomSlab(BlockState state) {
        if (state.getBlock() instanceof SlabBlock) {
            return state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
        }
        return state.hasProperty(BlockStateProperties.SLAB_TYPE) && state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.BOTTOM;
    }

    private static boolean isTwigsFloorItem(BlockState state) {
        for (Class<?> type = state.getBlock().getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(TWIGS_FLOOR_ITEM)) return true;
        }
        return false;
    }

    /**
     * Payload for one face of the voxel at section-local x, y, z whose shape bits are {@code shape}.
     * {@code worldHash} picks the top face rotation of floor items.
     */
    public static int payload(ShapeLookup level, int x, int y, int z, int shape, boolean topFace, int worldHash) {
        if (isRail(shape)) {
            return railPayload(level, x, y, z, RAIL_SHAPES[(shape & RAIL_SHAPE_MASK) - 1]);
        }
        int payload = 0;
        if (ratSlabsLoaded() && (level.shapeAt(x, y - 1, z) & BOTTOM_SLAB) != 0) {
            payload |= encode(-0.5f) | (encode(-0.5f) << 2);
        }
        if (topFace) {
            payload |= (worldHash & 3) << 5;
        }
        return payload;
    }

    private static int railPayload(ShapeLookup level, int x, int y, int z, RailShape shape) {
        boolean slabs = ratSlabsLoaded();
        boolean lowered = slabs && (level.shapeAt(x, y - 1, z) & BOTTOM_SLAB) != 0;
        Direction up = uphill(shape);
        float from;
        float to;
        boolean alongX;
        if (up != null) {
            //Height above the rail's own block at the low and high end of the slope
            float low = lowered ? -0.5f : 0.0f;
            float high = 1.0f;
            if (slabs) {
                int nx = x + up.getStepX();
                int nz = z + up.getStepZ();
                if (!lowered) {
                    //Climbs only onto a slab rail one block up
                    if (isLoweredRail(level, nx, y + 1, nz)) high = 0.5f;
                } else {
                    boolean ordinaryAbove = isRail(level.shapeAt(nx, y + 1, nz)) && !isLoweredRail(level, nx, y + 1, nz);
                    high = ordinaryAbove ? 1.0f : 0.5f;
                }
            }
            alongX = up.getAxis() == Direction.Axis.X;
            boolean positive = up.getAxisDirection() == Direction.AxisDirection.POSITIVE;
            from = positive ? low : high;
            to = positive ? high : low;
        } else if (shape == RailShape.NORTH_SOUTH || shape == RailShape.EAST_WEST) {
            alongX = shape == RailShape.EAST_WEST;
            int dx = alongX ? 1 : 0;
            int dz = alongX ? 0 : 1;
            if (lowered) {
                //A slab rail ends level with an ordinary rail beside it, otherwise half a block down
                from = edge(level, x - dx, y, z - dz);
                to = edge(level, x + dx, y, z + dz);
            } else if (slabs) {
                //Rails that cannot slope rise half a block towards a slab rail one block up
                from = isLoweredRail(level, x - dx, y + 1, z - dz) ? 0.5f : 0.0f;
                to = isLoweredRail(level, x + dx, y + 1, z + dz) ? 0.5f : 0.0f;
            } else {
                from = to = 0.0f;
            }
        } else {
            alongX = true;
            from = to = lowered ? -0.5f : 0.0f;
        }
        return encode(from) | (encode(to) << 2) | (alongX ? 0 : 1 << 4);
    }

    private static boolean isLoweredRail(ShapeLookup level, int x, int y, int z) {
        return isRail(level.shapeAt(x, y, z)) && (level.shapeAt(x, y - 1, z) & BOTTOM_SLAB) != 0;
    }

    private static float edge(ShapeLookup level, int x, int y, int z) {
        return isRail(level.shapeAt(x, y, z)) && !isLoweredRail(level, x, y, z) ? 0.0f : -0.5f;
    }

    private static int encode(float height) {
        if (height < -0.25f) return 1;
        if (height < 0.25f) return 0;
        return height < 0.75f ? 2 : 3;
    }

    private static Direction uphill(RailShape shape) {
        return switch (shape) {
            case ASCENDING_EAST -> Direction.EAST;
            case ASCENDING_WEST -> Direction.WEST;
            case ASCENDING_NORTH -> Direction.NORTH;
            case ASCENDING_SOUTH -> Direction.SOUTH;
            default -> null;
        };
    }
}
