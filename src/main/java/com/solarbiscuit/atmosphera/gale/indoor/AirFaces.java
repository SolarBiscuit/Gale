package com.solarbiscuit.atmosphera.gale.indoor;

import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.lib.world.CanopyBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.Arrays;

/**
 * Gale 0.13.0: how a block state stands in the way of air, for {@link AirFlood}. One bit per face of the block that air
 * cannot pass, found from the collision shape: a face is closed when the parts of the shape in the half of the block next
 * to it cover at least three quarters of it. So a closed door shuts one side of its block and an open one lets air through,
 * and trapdoors, shutters, slabs, stairs, panes and carpets follow from their shapes, modded ones too.
 * <p>
 * Fences, gates, iron bars and chains let air through, and leaves only slow it (the lib's {@link CanopyBlocks}, so this agrees
 * with the height the wind reaches down to). Fluids stop it. Cached by block-state id; render thread only.
 */
public final class AirFaces {
    /** Face bits, in pairs of opposites: bit {@code d ^ 1} is the face opposite to {@code d}. */
    public static final int WEST = 1, EAST = 2, DOWN = 4, UP = 8, NORTH = 16, SOUTH = 32;
    /** All six faces: no air inside. */
    public static final int SOLID = 63;
    /** Leaves: air gets through, but slowly. */
    public static final int SLOW = 64;
    /** Ground as the world makes it (stone, dirt, sand, ore): the ceiling of a natural cave. */
    public static final int NATURAL = 128;

    private static final int KNOWN = 256;
    private static short[] table = new short[0];
    private static boolean warned;

    private AirFaces() {
    }

    /** Block-state ids and tags may have changed (login, tags). */
    public static void reset() {
        table = new short[0];
    }

    public static int of(BlockState state) {
        int id = Block.getId(state);
        if (id < 0 || id == 0 && !state.isAir()) {
            return classify(state);
        }
        if (id >= table.length) {
            table = Arrays.copyOf(table, Math.max(Block.BLOCK_STATE_REGISTRY.size(), id + 1));
        }
        int cached = table[id];
        if (cached == 0) {
            cached = classify(state) | KNOWN;
            table[id] = (short) cached;
        }
        return cached & 255;
    }

    private static int classify(BlockState state) {
        if (state.isAir()) {
            return 0;
        }
        try {
            int kind = CanopyBlocks.of(state);
            if (kind == CanopyBlocks.FENCE) {
                return 0;
            }
            if (kind == CanopyBlocks.CAP) {
                return SLOW;
            }
            int natural = state.is(BlockTags.OVERWORLD_CARVER_REPLACEABLES) || state.is(BlockTags.BASE_STONE_NETHER)
                    || state.is(BlockTags.DIRT) || state.is(Blocks.DRIPSTONE_BLOCK) || state.is(Blocks.SMOOTH_BASALT)
                    || state.is(Blocks.END_STONE) ? NATURAL : 0;
            if (!state.getFluidState().isEmpty() && state.getFluidState().isSource()) {
                return SOLID | natural;
            }
            return closedFaces(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs()) | natural;
        } catch (RuntimeException e) {
            // A modded block that needs a real level to answer: closed if it hides what is behind it.
            if (!warned) {
                warned = true;
                Gale.LOGGER.debug("No collision shape for {} outside a level: {}", state, e.toString());
            }
            return state.canOcclude() ? SOLID : 0;
        }
    }

    /** The closed faces of a shape made of these boxes (block coordinates 0..1). */
    public static int closedFaces(Iterable<AABB> boxes) {
        int faces = 0;
        for (Direction.Axis axis : Direction.Axis.values()) {
            long low = 0L;
            long high = 0L;
            for (AABB box : boxes) {
                long cover = cover(box, axis);
                if (box.min(axis) < 0.5) {
                    low |= cover;
                }
                if (box.max(axis) > 0.5) {
                    high |= cover;
                }
            }
            int bit = axis == Direction.Axis.X ? WEST : axis == Direction.Axis.Y ? DOWN : NORTH;
            if (Long.bitCount(low) >= 48) {
                faces |= bit;
            }
            if (Long.bitCount(high) >= 48) {
                faces |= bit << 1;
            }
        }
        return faces;
    }

    /** The box seen along an axis, on an 8 x 8 grid. */
    private static long cover(AABB box, Direction.Axis axis) {
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
        long bits = 0L;
        for (int j = 0; j < 8; j++) {
            double q = (j + 0.5) / 8.0;
            if (q < box.min(v) || q > box.max(v)) {
                continue;
            }
            for (int i = 0; i < 8; i++) {
                double p = (i + 0.5) / 8.0;
                if (p >= box.min(u) && p <= box.max(u)) {
                    bits |= 1L << (j * 8 + i);
                }
            }
        }
        return bits;
    }
}
