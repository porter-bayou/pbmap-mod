package contour.terrain;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.OptionalInt;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import contour.PredictionOptions;

/**
 * Remembers terrain answers while one thread predicts. Structure placement asks "how high is the ground at this
 * column" one column at a time, and for each ask the game builds a one-cell {@code NoiseChunk}, computes the
 * interpolated density functions up the four grid-point columns around it, and walks down to the first block
 * that stops the search. The parts of that work that depend only on the position and this world's noise are kept
 * and handed back instead of recomputed, each under its own mode:
 * <ul>
 *   <li>{@code exact}: the height itself, for the same column and stop test;</li>
 *   <li>{@code columns}: the whole block column of {@code getBaseColumn};</li>
 *   <li>{@code corners}: the interpolated values up one grid-point column, which the four cells around it share;</li>
 *   <li>{@code lazy} (with corners): a grid-point column is first computed only from a margin below its preliminary
 *       surface upward, and the rest only if the walk gets that far down;</li>
 *   <li>{@code surface}: the aquifer's preliminary surface level of a 4x4 column;</li>
 *   <li>{@code cells}: no per-cell cache in a one-cell chunk, where the walk visits one column of the cell;</li>
 *   <li>{@code reuse}: the one-cell chunk itself, for the next ask in the same cell;</li>
 *   <li>{@code climate}: the climate inputs of a biome lookup other than depth, by x and z. Unlike the rest this
 *       assumes something the game does not state, that the pack keeps them flat in y.</li>
 * </ul>
 * Only the predicting thread sees it ({@link #open}), and only for this world's noise and build limits, so normal
 * generation is untouched. With {@code audit}, what would have been reused or staged is also computed the game's
 * way and compared; {@link #stats} counts the mismatches. Tables are direct-mapped: a colliding entry replaces
 * the old one. A mode that is off has no table.
 */
public final class HeightShare {
    private static final int NONE = Integer.MIN_VALUE + 1, ABSENT = Integer.MIN_VALUE;
    private static final int HEIGHT_BITS = 16, COLUMN_BITS = 12, CORNER_BITS = 12, SURFACE_BITS = 16, PLANE_BITS = 17;
    private static final int CHUNK_BITS = 7;
    private static final ThreadLocal<HeightShare> ACTIVE = new ThreadLocal<>();

    public final boolean exact, columns, corners, surface, cells, reuse, climate, audit;
    /** Blocks below the preliminary surface a staged grid-point column starts at, or -1 to compute it whole. */
    public final int lazy;
    /** Set for each height ask: it fills a whole block column, so every row of its grid-point columns is needed. */
    public boolean whole;
    /** Audit is recomputing an ask with a fresh chunk: nothing is reused or remembered meanwhile. */
    public boolean checking;
    public final NoiseColumns noise;
    public final ReuseStats stats = new ReuseStats();

    private final RandomState random;
    private final NoiseBasedChunkGenerator generator;
    private final NoiseSettings settings;
    private final int minBuild, height;
    private final long[] heightKeys;
    private final Object[] heightStops;
    private final int[] heights;
    private final long[] columnKeys;
    private final NoiseColumn[] columnValues;
    private final long[] cornerKeys;
    private final double[][] cornerValues;
    private final int[] cornerFrom;
    private final long[] surfaceKeys;
    private final int[] surfaces;
    final ClimateShare inputs;
    private final Object[] planeOwners;
    private final long[] planeKeys;
    private final double[] planeValues;
    private final double[][] scratch;
    private final long[] chunkKeys;
    private final NoiseChunk[] chunks;
    private final IdentityHashMap<RandomSpreadStructurePlacement, RegionEntry> regions = new IdentityHashMap<>();

    public HeightShare(ServerLevel level, PredictionOptions options) {
        this(level, level.getChunkSource().randomState(), level.getChunkSource().getGenerator(), options);
    }

    HeightShare(LevelHeightAccessor level, RandomState random, ChunkGenerator source, PredictionOptions options) {
        exact = options.exact();
        columns = options.columns();
        corners = options.corners();
        surface = options.surface();
        cells = options.cells();
        reuse = options.reuse();
        climate = options.climate();
        audit = options.audit();
        lazy = options.lazy();
        this.random = random;
        minBuild = level.getMinBuildHeight();
        height = level.getHeight();
        generator = source instanceof NoiseBasedChunkGenerator noise ? noise : null;
        settings = generator == null ? null : generator.generatorSettings().value().noiseSettings().clampToHeightAccessor(level);
        heightKeys = exact ? new long[1 << HEIGHT_BITS] : null;
        heightStops = exact ? new Object[1 << HEIGHT_BITS] : null;
        heights = exact ? new int[1 << HEIGHT_BITS] : null;
        columnKeys = columns ? new long[1 << COLUMN_BITS] : null;
        columnValues = columns ? new NoiseColumn[1 << COLUMN_BITS] : null;
        cornerKeys = corners ? new long[1 << CORNER_BITS] : null;
        cornerValues = corners ? new double[1 << CORNER_BITS][] : null;
        cornerFrom = corners ? new int[1 << CORNER_BITS] : null;
        scratch = corners ? new double[128][] : null;
        surfaceKeys = surface ? new long[1 << SURFACE_BITS] : null;
        surfaces = surface ? new int[1 << SURFACE_BITS] : null;
        if (surface) Arrays.fill(surfaces, ABSENT);
        noise = corners ? new NoiseColumns(audit ? stats : null) : null;
        inputs = climate ? new ClimateShare(random, audit ? stats : null) : null;
        planeOwners = climate ? new Object[1 << PLANE_BITS] : null;
        planeKeys = climate ? new long[1 << PLANE_BITS] : null;
        planeValues = climate ? new double[1 << PLANE_BITS] : null;
        chunkKeys = reuse ? new long[1 << CHUNK_BITS] : null;
        chunks = reuse ? new NoiseChunk[1 << CHUNK_BITS] : null;
    }

    public static HeightShare active() { return ACTIVE.get(); }

    /** Makes this the share of the calling thread until {@link #close}. */
    public void open() {
        ACTIVE.set(this);
        if (inputs != null) inputs.open(this);
    }

    public void close() {
        if (inputs != null) inputs.close();
        ACTIVE.remove();
    }

    private static final class RegionEntry {
        private long seed, region;
        private ChunkPos candidate;
    }

    /** Vanilla draws one candidate per spacing region. Subclasses may depend on the exact chunk. */
    public static ChunkPos potential(RandomSpreadStructurePlacement placement, long seed, int x, int z,
                                     Operation<ChunkPos> original) {
        HeightShare share = active();
        if (share == null || share.checking || placement.getClass() != RandomSpreadStructurePlacement.class)
            return original.call(placement, seed, x, z);

        int spacing = placement.spacing();
        long region = ChunkPos.asLong(Math.floorDiv(x, spacing), Math.floorDiv(z, spacing));
        RegionEntry entry = share.regions.computeIfAbsent(placement, ignored -> new RegionEntry());
        if (entry.candidate != null && entry.seed == seed && entry.region == region) {
            if (!share.audit) return entry.candidate;
            ChunkPos truth = original.call(placement, seed, x, z);
            if (!entry.candidate.equals(truth)) share.stats.mismatches++;
            return truth;
        }
        ChunkPos candidate = original.call(placement, seed, x, z);
        entry.seed = seed;
        entry.region = region;
        entry.candidate = candidate;
        return candidate;
    }

    private static int slot(long key, int bits) { return (int)(key * 0x9E3779B97F4A7C15L >>> 64 - bits); }

    private static long column(int x, int z) { return (long)x << 32 | z & 0xFFFFFFFFL; }

    /** Whether a one-off {@code NoiseChunk} computes this world's terrain over the build limits the tables cover. */
    public boolean accepts(RandomState random, NoiseSettings settings) {
        return random == this.random && settings.equals(this.settings);
    }

    public boolean owns(NoiseBasedChunkGenerator source) { return source == generator; }

    private boolean covers(LevelHeightAccessor level, RandomState random) {
        return random == this.random && level.getMinBuildHeight() == minBuild && level.getHeight() == height;
    }

    /** The remembered height for the column and stop test, or null. */
    public OptionalInt height(LevelHeightAccessor level, RandomState random, int x, int z, Object stop) {
        if (!covers(level, random)) {
            stats.foreign++;
            return null;
        }
        stats.heightAsks++;
        long key = column(x, z);
        int slot = slot(key + 31L * System.identityHashCode(stop), HEIGHT_BITS);
        if (heightStops[slot] != stop || heightKeys[slot] != key) return null;
        stats.heightHits++;
        return heights[slot] == NONE ? OptionalInt.empty() : OptionalInt.of(heights[slot]);
    }

    /** Remembers a computed height. One already remembered is compared with it (reached only under audit). */
    public void height(LevelHeightAccessor level, RandomState random, int x, int z, Object stop, OptionalInt computed) {
        if (!covers(level, random)) return;
        long key = column(x, z);
        int slot = slot(key + 31L * System.identityHashCode(stop), HEIGHT_BITS), value = computed.orElse(NONE);
        if (heightStops[slot] == stop && heightKeys[slot] == key) {
            if (heights[slot] != value) stats.mismatches++;
            return;
        }
        heightKeys[slot] = key;
        heightStops[slot] = stop;
        heights[slot] = value;
    }

    public interface ColumnEdits {
        boolean contour$edited();
    }

    /** Only complete noise cells are walked by iterateNoiseColumn. Empty is distinct from a cache miss. */
    public OptionalInt columnHeight(LevelHeightAccessor level, RandomState random, int x, int z, Predicate<BlockState> stop) {
        if (settings == null || settings.minY() % settings.getCellHeight() != 0) return null;
        NoiseColumn column = blocks(level, random, x, z);
        if (column == null) return null;
        OptionalInt result = scan(column, settings, stop);
        height(level, random, x, z, stop, result);
        return result;
    }

    static OptionalInt scan(NoiseColumn column, NoiseSettings settings, Predicate<BlockState> stop) {
        int min = settings.minY();
        int top = min + settings.height() / settings.getCellHeight() * settings.getCellHeight();
        for (int y = top - 1; y >= min; y--) {
            if (stop.test(column.getBlock(y))) return OptionalInt.of(y + 1);
        }
        return OptionalInt.empty();
    }

    /** The remembered block column, or null. */
    public NoiseColumn blocks(LevelHeightAccessor level, RandomState random, int x, int z) {
        if (!covers(level, random)) {
            stats.foreign++;
            return null;
        }
        stats.columnAsks++;
        long key = column(x, z);
        int slot = slot(key, COLUMN_BITS);
        if (columnValues[slot] == null || columnKeys[slot] != key) return null;
        if (((ColumnEdits)(Object)columnValues[slot]).contour$edited()) {
            columnValues[slot] = null;
            return null;
        }
        stats.columnHits++;
        return columnValues[slot];
    }

    public void blocks(LevelHeightAccessor level, RandomState random, int x, int z, NoiseColumn computed) {
        if (!covers(level, random)) return;
        long key = column(x, z);
        int slot = slot(key, COLUMN_BITS);
        NoiseColumn known = columnValues[slot];
        if (known != null && columnKeys[slot] == key) {
            check(known, computed);
            return;
        }
        columnKeys[slot] = key;
        columnValues[slot] = computed;
    }

    /** Audit: two block columns over the build limits. */
    public void check(NoiseColumn ours, NoiseColumn theirs) {
        for (int y = minBuild; y < minBuild + height; y++) {
            if (ours.getBlock(y) != theirs.getBlock(y)) {
                stats.mismatches++;
                return;
            }
        }
    }

    /**
     * The slot remembering the grid-point column, or -1. {@link #values} holds every interpolated function's
     * rows back to back, valid from row {@link #from} up.
     */
    public int corner(int x, int z, int size) {
        stats.cornerAsks++;
        long key = column(x, z);
        int slot = slot(key, CORNER_BITS);
        double[] values = cornerValues[slot];
        if (values == null || cornerKeys[slot] != key || values.length != size) return -1;
        stats.cornerHits++;
        return slot;
    }

    public double[] values(int slot) { return cornerValues[slot]; }

    public int from(int slot) { return cornerFrom[slot]; }

    public void corner(int x, int z, double[] values, int from) {
        long key = column(x, z);
        int slot = slot(key, CORNER_BITS);
        cornerKeys[slot] = key;
        cornerValues[slot] = values;
        cornerFrom[slot] = from;
    }

    /** The rows below a staged column's start have been written into its remembered array. */
    public void completed(int x, int z, double[] values) {
        int slot = slot(column(x, z), CORNER_BITS);
        if (cornerValues[slot] == values) cornerFrom[slot] = 0;
    }

    /** Audit: rows of one interpolated function computed the game's way against the ones reused or staged. */
    public void check(double[] ours, int offset, double[] theirs, int from, int to) {
        for (int i = from; i < to; i++) {
            if (Double.doubleToRawLongBits(ours[offset + i]) != Double.doubleToRawLongBits(theirs[i])) {
                stats.mismatches++;
                return;
            }
        }
    }

    /** An array of exactly this length, reused by the next call for the same length. */
    public double[] scratch(int length) {
        if (length >= scratch.length) return new double[length];
        double[] array = scratch[length];
        return array != null ? array : (scratch[length] = new double[length]);
    }

    /** The remembered preliminary surface level of the column ({@code ColumnPos} long), or {@link #absent}. */
    public int surface(long column) {
        stats.surfaceAsks++;
        int slot = slot(column, SURFACE_BITS);
        if (surfaces[slot] == ABSENT || surfaceKeys[slot] != column) return ABSENT;
        stats.surfaceHits++;
        return surfaces[slot];
    }

    public static boolean absent(int surface) { return surface == ABSENT; }

    public void surface(long column, int computed) {
        int slot = slot(column, SURFACE_BITS);
        if (surfaces[slot] != ABSENT && surfaceKeys[slot] == column) {
            if (surfaces[slot] != computed) stats.mismatches++;
            return;
        }
        surfaceKeys[slot] = column;
        surfaces[slot] = computed;
    }

    /** The one-cell chunk last built for the cell whose first block is x, z, or null. */
    public NoiseChunk chunk(int x, int z) {
        stats.chunkAsks++;
        long key = column(x, z);
        int slot = slot(key, CHUNK_BITS);
        if (chunks[slot] == null || chunkKeys[slot] != key) return null;
        stats.chunkHits++;
        return chunks[slot];
    }

    public void chunk(int x, int z, NoiseChunk built) {
        long key = column(x, z);
        int slot = slot(key, CHUNK_BITS);
        chunkKeys[slot] = key;
        chunks[slot] = built;
    }

    /** The slot remembering a climate input's value at x and z, or -1. */
    public int plane(Object marker, int x, int z) {
        stats.planeAsks++;
        long key = column(x, z);
        int slot = slot(key + 31L * System.identityHashCode(marker), PLANE_BITS);
        if (planeOwners[slot] != marker || planeKeys[slot] != key) return -1;
        stats.planeHits++;
        return slot;
    }

    public double plane(int slot) { return planeValues[slot]; }

    public void plane(Object marker, int x, int z, double computed) {
        long key = column(x, z);
        int slot = slot(key + 31L * System.identityHashCode(marker), PLANE_BITS);
        if (planeOwners[slot] == marker && planeKeys[slot] == key) {
            if (Double.doubleToRawLongBits(planeValues[slot]) != Double.doubleToRawLongBits(computed)) stats.mismatches++;
            return;
        }
        planeOwners[slot] = marker;
        planeKeys[slot] = key;
        planeValues[slot] = computed;
    }
}
