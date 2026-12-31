package contour.terrain;

import java.util.List;

/** Row-major floor lattice and biome grid. Heights name the first block above the ground. */
public record TerrainTile(int x, int z, int sea, int minY, short[] floor, short[] biome, List<BiomeColours.Entry> biomes) {}
