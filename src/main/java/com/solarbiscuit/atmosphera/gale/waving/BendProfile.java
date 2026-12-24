package com.solarbiscuit.atmosphera.gale.waving;

/**
 * Gale 0.12.0: how far each vertex of a plant column bends, worked out while the chunk is meshed and stored as a
 * 4-bit weight, so the shader only multiplies. Before (0.6.0), the shader evaluated the curve over at most two blocks,
 * and the third block of a tall crop moved as one stiff piece with the second.
 * <p>
 * The curve is the clamped cantilever {@code P(u) = (u^4 - 4u^3 + 6u^2) / 3} over the column's height, up to three
 * blocks, and taller plants reach further: the top moves 1, 1.25 or 1.5 times a single plant's sway for one, two and
 * three blocks. Growing columns of any length (kelp, twisting vines) count two blocks and keep a top of 1.
 * <p>
 * <b>No cracks:</b> two blocks sharing a vertex must store the same weight for it, although each sees only a part of the
 * column: the mesher's slice reaches two blocks past the section. A block at the bottom of a section therefore counts at
 * most two blocks below it, and the block just under that border gives its top edge the height the block above it can
 * count. That shows only on columns of four and more. Pure and allocation-free, for mesh threads and tests.
 */
public final class BendProfile {
    /** Largest stored weight code; {@link #MAX_WEIGHT} is the weight it stands for. */
    public static final int CODES = 15;
    public static final float MAX_WEIGHT = 1.5f;

    /** Block codes; 0 is "no bend profile". */
    private static final int SINGLE = 1;
    private static final int ROOT_OF_2 = 2;
    private static final int ROOT_OF_3 = 3;
    private static final int SECOND_TOP = 4;
    private static final int SECOND_OF_3 = 5;
    private static final int THIRD_TOP = 6;
    private static final int THIRD_MORE = 7;
    private static final int HIGHER = 8;
    /** The same as THIRD_MORE and HIGHER, just below a section border. */
    private static final int THIRD_BORDER = 9;
    private static final int HIGHER_BORDER = 10;
    /** Growing columns: a second block with more above, and every block from the third up. */
    private static final int GROWING_SECOND = 11;
    private static final int GROWING_HIGHER = 12;

    private BendProfile() {
    }

    /** How many blocks below a block at this height in its section (0 to 15) the mesher's slice always holds, at most 3. */
    public static int reachDown(int localY) {
        return Math.min(3, localY + 2);
    }

    /**
     * What a block needs to know about its column (4 bits).
     *
     * @param below  blocks of the column under it, counted up to {@link #reachDown}
     * @param above  blocks of the column over it, counted up to 2
     * @param localY its height in its chunk section, 0 to 15
     */
    public static int blockCode(int below, int above, int localY, boolean growing) {
        if (below == 0) {
            return above == 0 ? SINGLE : growing || above == 1 ? ROOT_OF_2 : ROOT_OF_3;
        }
        boolean more = above > 0;
        if (below == 1) {
            return !more ? SECOND_TOP : growing ? GROWING_SECOND : SECOND_OF_3;
        }
        if (growing) {
            return GROWING_HIGHER;
        }
        boolean border = localY == 15 && more;
        if (below >= 3) {
            return border ? HIGHER_BORDER : HIGHER;
        }
        return !more ? THIRD_TOP : border ? THIRD_BORDER : THIRD_MORE;
    }

    /** The bend weight at height {@code y} (0 to 1, more where a model stands taller than its block) in a block. */
    public static float weight(int blockCode, float y) {
        float in = Math.max(0f, Math.min(1f, y));
        // Only the top block of a plant may be taller than a block; a joint must agree with the block above it.
        float over = Math.max(0f, Math.min(2f, y));
        return switch (blockCode) {
            case SINGLE -> shape(over, 1, 1f);
            case ROOT_OF_2 -> shape(in, 2, 1.25f);
            case ROOT_OF_3 -> shape(in, 3, 1.5f);
            case SECOND_TOP -> shape(1f + over, 2, 1.25f);
            case SECOND_OF_3 -> shape(1f + in, 3, 1.5f);
            case THIRD_TOP -> shape(2f + over, 3, 1.5f);
            case THIRD_MORE -> shape(2f + in, 3, 1.5f);
            case HIGHER -> shape(3f, 3, 1.5f);
            case THIRD_BORDER -> shape(2f, 3, 1.5f);
            case HIGHER_BORDER -> shape(3f - in, 3, 1.5f);
            default -> 1f;
        };
    }

    /** {@link #weight} for a growing column (kelp, twisting vines, tall seagrass): two blocks, a top of 1. */
    public static float growingWeight(int blockCode, float y) {
        float in = Math.max(0f, Math.min(1f, y));
        return switch (blockCode) {
            case SINGLE -> shape(in, 1, 1f);
            case ROOT_OF_2 -> shape(in, 2, 1f);
            case SECOND_TOP, GROWING_SECOND -> shape(1f + in, 2, 1f);
            default -> 1f;
        };
    }

    /** How far a stiff stalk moves for each block of height: one step of the stored weight, so its line stays straight. */
    private static final float STIFF_PER_BLOCK = MAX_WEIGHT / (CODES - 1);

    /**
     * 0.13.1: {@link #weight} for a stiff stalk (sugar cane). It leans as one straight rod from the root, up to three
     * blocks: 0.11, 0.21 and 0.32 at its joints, where a crop's top reaches 1.5.
     */
    public static float stiffWeight(int blockCode, float y) {
        float in = Math.max(0f, Math.min(1f, y));
        return STIFF_PER_BLOCK * switch (blockCode) {
            case SINGLE, ROOT_OF_2, ROOT_OF_3 -> in;
            case SECOND_TOP, SECOND_OF_3 -> 1f + in;
            case THIRD_TOP, THIRD_MORE -> 2f + in;
            case THIRD_BORDER -> 2f;
            case HIGHER_BORDER -> 3f - in;
            default -> 3f;
        };
    }

    /** Big dripleaf (0.11.0): over three blocks of stem, a top of 1. */
    public static float heavyWeight(float height) {
        return shape(Math.max(0f, Math.min(3f, height)), 3, 1f);
    }

    /** The cantilever over {@code total} blocks with {@code top} at its tip; above the tip it goes on in a line. */
    private static float shape(float height, int total, float top) {
        float u = Math.min(1f, height / total);
        float bend = u * u * (u * u - 4f * u + 6f) / 3f * top;
        return Math.min(MAX_WEIGHT, bend + 0.5f * Math.max(0f, height - total));
    }

    /** A weight as stored in the vertex: 1 to {@link #CODES}; 0 stays "no bend profile". */
    public static int store(float weight) {
        return 1 + Math.round(Math.max(0f, Math.min(1f, weight / MAX_WEIGHT)) * (CODES - 1));
    }

    /** Leaf codes in the same bits: 0 a leaf on its tree, 1 a placed leaf, 2 to 15 a petal's weight 0 to 1. */
    public static final int LEAF_PLACED = 1;
    public static final int PETAL_FIRST = 2;

    /**
     * The code of a petal vertex: weight 0 at the flower's center corner {@code (centerX, centerZ)} (0 or 1 each), growing
     * with the distance from it, so petals sharing an edge agree on it. The stem's foot stays.
     */
    public static int petalCode(float x, float y, float z, int centerX, int centerZ) {
        if (y < 0.1f) {
            return PETAL_FIRST;
        }
        float dx = x - centerX;
        float dz = z - centerZ;
        float distance = (float) Math.sqrt((dx * dx + dz * dz) * 0.5f);
        return PETAL_FIRST + Math.round(Math.min(1f, distance) * (CODES - PETAL_FIRST));
    }
}
