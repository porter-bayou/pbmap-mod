package contour.terrain;

import static net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG;
import static contour.terrain.TerrainGrid.CELL;
import static contour.terrain.TerrainGrid.CORNERS;

import it.unimi.dsi.fastutil.objects.Reference2ShortOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import contour.structure.BiomeTies;

/**
 * One thread's view of predicted terrain, without making or consulting chunks. The crossing of two adjacent
 * density corners should put the floor within a few blocks of what the game builds. This is an approximation:
 * it does not see ground between corners, and it can miss ground floating more than two cells above its guess.
 */
public final class TerrainSampler {
    public static final int TILE_CHUNKS = 32;
    public static final int SIZE = TerrainGrid.QUARTS;
    public static final int HEIGHT_SIZE = TerrainGrid.HEIGHT_SIZE;

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final RandomState random;
    private final BiomeSource source;
    private final Climate.Sampler climate;
    private final ClimateShare inputs;
    private final BiomeColours colours;
    private final int minY, sea;
    private final DensityHeight direct;
    private final BiomeTies ties = new BiomeTies();
    private final Biome[] coarse = new Biome[CORNERS * CORNERS];
    private int biomeLookups;

    public TerrainSampler(ServerLevel level) {
        this(level, false, new ClimateShare(level.getChunkSource().randomState(), null));
    }

    public TerrainSampler(ServerLevel level, HeightShare share) {
        this(level, false, share == null ? null : share.inputs);
    }

    /** The game's unmodified base heights, on the same lattice, for comparison. */
    public static TerrainSampler game(ServerLevel level) { return new TerrainSampler(level, true, null); }

    private TerrainSampler(ServerLevel level, boolean useGame, ClimateShare inputs) {
        this.inputs = inputs;
        this.level = level;
        generator = level.getChunkSource().getGenerator();
        random = level.getChunkSource().randomState();
        source = generator.getBiomeSource();
        climate = random.sampler();
        colours = new BiomeColours(level.registryAccess().registryOrThrow(Registries.BIOME));
        minY = level.getMinBuildHeight();
        sea = generator.getSeaLevel();
        direct = useGame ? null : direct();
    }

    private DensityHeight direct() {
        if (!(generator instanceof NoiseBasedChunkGenerator noise)) return null;
        var settings = noise.generatorSettings().value().noiseSettings().clampToHeightAccessor(level);
        if (TerrainGrid.HEIGHT_STEP % settings.getCellWidth() != 0) return null;
        return new DensityHeight(random.router().finalDensity(), settings, minY);
    }

    public int densityEvaluations() { return direct == null ? 0 : direct.evaluations; }

    public int biomeLookups() { return biomeLookups; }

    /** Samples tile origins, including the far-edge heights for slopes. An interrupted tile is discarded. */
    public TerrainTile sample(int tileX, int tileZ, BooleanSupplier stop) {
        int startX = TerrainGrid.origin(tileX), startZ = TerrainGrid.origin(tileZ);
        biomeLookups = 0;
        if (direct != null) direct.evaluations = 0;
        short[] floor = new short[HEIGHT_SIZE * HEIGHT_SIZE];
        for (int j = 0; j < HEIGHT_SIZE; j++) {
            if (stop.getAsBoolean()) return null;
            int z = TerrainGrid.block(startZ, j);
            for (int i = 0; i < HEIGHT_SIZE; i++) {
                int x = TerrainGrid.block(startX, i), at = j * HEIGHT_SIZE + i;
                if (direct == null) floor[at] = (short)generator.getBaseHeight(x, z, OCEAN_FLOOR_WG, level, random);
                else {
                    int guess = i > 0 && j > 0 ? Math.max(floor[at - 1], floor[at - HEIGHT_SIZE])
                            : i > 0 ? floor[at - 1] : j > 0 ? floor[at - HEIGHT_SIZE] : direct.top();
                    floor[at] = (short)direct.at(x, z, guess);
                }
            }
        }
        short[] biome = new short[SIZE * SIZE];
        Palette palette = new Palette(startX, startZ, floor);
        ties.open();
        if (inputs != null) inputs.open(null);
        try {
            if (!biomes(palette, biome, stop)) return null;
        } finally {
            if (inputs != null) inputs.close();
            ties.close();
        }
        if (stop.getAsBoolean()) return null;
        return new TerrainTile(tileX, tileZ, sea, minY, floor, biome, List.copyOf(palette.entries));
    }

    private boolean biomes(Palette palette, short[] biome, BooleanSupplier stop) {
        for (int j = 0; j < CORNERS; j++) {
            if (stop.getAsBoolean()) return false;
            for (int i = 0; i < CORNERS; i++) coarse[j * CORNERS + i] = palette.at(i * CELL, j * CELL);
        }
        for (int j = 0; j < CORNERS - 1; j++) {
            if (stop.getAsBoolean()) return false;
            for (int i = 0; i < CORNERS - 1; i++) {
                int corner = j * CORNERS + i;
                TerrainGrid.fill(coarse[corner], coarse[corner + 1], coarse[corner + CORNERS],
                        coarse[corner + CORNERS + 1], i * CELL, j * CELL, biome, palette);
            }
        }
        return true;
    }

    private final class Palette implements TerrainGrid.Biomes<Biome> {
        private final int x, z;
        private final short[] floor;
        private final Reference2ShortOpenHashMap<Biome> indexes = new Reference2ShortOpenHashMap<>();
        private final List<BiomeColours.Entry> entries = new ArrayList<>();

        private Palette(int x, int z, short[] floor) {
            this.x = x;
            this.z = z;
            this.floor = floor;
            indexes.defaultReturnValue((short)-1);
        }

        @Override
        public Biome at(int i, int j) {
            biomeLookups++;
            return source.getNoiseBiome(TerrainGrid.quart(x, i), TerrainGrid.quartY(floor, sea, i, j),
                    TerrainGrid.quart(z, j), climate).value();
        }

        @Override
        public short index(Biome found) {
            short index = indexes.getShort(found);
            if (index >= 0) return index;
            index = (short)entries.size();
            entries.add(colours.entry(found));
            indexes.put(found, index);
            return index;
        }
    }
}
