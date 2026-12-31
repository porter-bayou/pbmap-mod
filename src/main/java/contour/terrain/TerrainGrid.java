package contour.terrain;

import java.util.Arrays;

/** The relationship between block positions, the height lattice and the biome grid of a terrain tile. */
final class TerrainGrid {
    private static final int BLOCKS = TerrainSampler.TILE_CHUNKS * 16;
    static final int HEIGHT_STEP = 8, HEIGHT_SIZE = BLOCKS / HEIGHT_STEP + 1, QUARTS = BLOCKS / 4;
    static final int CELL = 4, CORNERS = QUARTS / CELL + 1;

    interface Biomes<B> {
        B at(int i, int j);
        short index(B biome);
    }

    private TerrainGrid() {}

    static int origin(int tile) {
        int start = Math.multiplyExact(tile, BLOCKS);
        Math.addExact(start, BLOCKS);
        return start;
    }

    static int block(int origin, int heightIndex) { return origin + heightIndex * HEIGHT_STEP; }

    static int quart(int origin, int index) { return (origin >> 2) + index; }

    static int quartY(short[] floor, int sea, int i, int j) {
        int ground = floor[(j >> 1) * HEIGHT_SIZE + (i >> 1)];
        return (Math.max(ground, sea) - 1) >> 2;
    }

    /** Agreement fills the cell; otherwise each quart gets its own answer, reusing the sampled origin. */
    static <B> void fill(B nw, B ne, B sw, B se, int x, int z, short[] grid, Biomes<B> biomes) {
        boolean uniform = nw == ne && nw == sw && nw == se;
        short first = biomes.index(nw);
        for (int j = 0; j < CELL; j++) {
            int row = (z + j) * QUARTS + x;
            if (uniform) Arrays.fill(grid, row, row + CELL, first);
            else for (int i = 0; i < CELL; i++) {
                grid[row + i] = j == 0 && i == 0 ? first : biomes.index(biomes.at(x + i, z + j));
            }
        }
    }
}
