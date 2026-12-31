package contour.terrain;

import static contour.Witnesses.check;
import static contour.terrain.BiomeColours.Tint.DARK_FOREST;
import static contour.terrain.BiomeColours.Tint.NONE;
import static contour.terrain.BiomeColours.Tint.SWAMP;

import java.util.BitSet;
import java.util.Optional;

/** The coordinate and palette choices that do not need a game to witness. */
public final class TerrainSamplerWitness {
    private TerrainSamplerWitness() {}

    public static void run() {
        colours();
        lattice();
        adaptive();
    }

    private static void colours() {
        check(BiomeColours.land(0.8f, 0.4f, Optional.empty(), NONE) == 0x8CBD57, "the three stand-in anchors mix per channel");
        var override = Optional.of(0xABCDEF);
        check(BiomeColours.land(0.8f, 0.4f, override, NONE) == 0xABCDEF, "grass override wins over climate");
        check(BiomeColours.land(0.8f, 0.4f, override, SWAMP) == 0x6A7039, "swamp replaces the base colour");
        check(BiomeColours.land(0.8f, 0.4f, override, DARK_FOREST) == 0x69807C, "dark forest tints the base colour");
        var black = Optional.of(0);
        check(BiomeColours.land(0.149f, 0.0f, black, NONE) == 0x9C9FA1
                && BiomeColours.land(0.15f, 0.0f, black, NONE) == 0, "snow blends 65% only below 0.15");
    }

    private static void lattice() {
        int origin = TerrainGrid.origin(-1);
        check(TerrainGrid.block(origin, 0) == -512 && TerrainGrid.block(origin, 1) == -504
                && TerrainGrid.block(origin, 64) == 0, "tile −1 on each axis is −512 through 0 on the height lattice");
        check(TerrainGrid.quart(origin, 0) == -128 && TerrainGrid.quart(origin, 127) == -1
                && TerrainGrid.quart(origin, 128) == 0, "only the last coarse biome corner reaches the next tile");
        short[] floor = new short[65 * 65];
        floor[0] = 62;
        floor[1] = 71;
        floor[65] = 83;
        check(TerrainGrid.quartY(floor, 64, 1, 1) == 15 && TerrainGrid.quartY(floor, 64, 2, 1) == 17
                && TerrainGrid.quartY(floor, 64, 1, 2) == 20, "biome Y takes the preceding lattice height and the sea floor");
    }

    private enum Biome { PLAINS, RIVER }

    private static void adaptive() {
        int stride = TerrainGrid.QUARTS, x = 12, z = 20;
        short[] grid = new short[stride * stride];
        BitSet visited = new BitSet();
        var biomes = new TerrainGrid.Biomes<Biome>() {
            @Override public Biome at(int i, int j) {
                int cell = j * stride + i;
                check(!visited.get(cell), "the adaptive sampler does not look up a quart twice");
                visited.set(cell);
                return ((i - x) * (j - z) & 1) != 0 || (i == x + 4 && j == z) ? Biome.RIVER : Biome.PLAINS;
            }
            @Override public short index(Biome biome) { return (short)biome.ordinal(); }
        };
        TerrainGrid.fill(Biome.RIVER, Biome.RIVER, Biome.RIVER, Biome.RIVER, x, z, grid, biomes);
        check(visited.isEmpty(), "four agreeing coarse corners require no further lookups");
        for (int j = z; j < z + 4; j++) {
            for (int i = x; i < x + 4; i++) check(grid[j * stride + i] == 1, "the agreed biome fills the whole cell");
        }

        TerrainGrid.fill(biomes.at(x, z), biomes.at(x + 4, z), biomes.at(x, z + 4), biomes.at(x + 4, z + 4),
                x, z, grid, biomes);
        check(visited.cardinality() == 19, "one differing corner uses four coarse samples and fifteen additional lookups");
        for (int j = z; j < z + 4; j++) {
            for (int i = x; i < x + 4; i++) {
                int cell = j * stride + i;
                check(visited.get(cell) && grid[cell] == ((i - x) * (j - z) & 1),
                        "each of the sixteen mixed-cell quarts uses its own exact lookup");
            }
        }
    }
}
