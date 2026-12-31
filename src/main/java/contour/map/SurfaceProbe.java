package contour.map;

import java.io.IOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ServerLevel;

/** Read-only lab timing of the production saved-region scan and its structures-only baseline. */
public final class SurfaceProbe {
    private final GameSavedLand reader;
    private final Path regions;

    public SurfaceProbe(ServerLevel level, BooleanSupplier stop) throws IOException {
        reader = new GameSavedLand(level, stop);
        regions = reader.regions();
    }

    /** Full uses region-file slot order; both times are zero when the region file is absent. */
    public record Result(SurfaceFile.Tile tile, BitSet full, long baselineWallNs, long surfaceWallNs) {}

    public Result scan(int x, int z) throws IOException {
        TilePos tile = new TilePos(x, z);
        reader.beforeStamp();
        if (!RegionStamps.Stamp.read(regions.resolve(tile.regionFile())).exists()) {
            return new Result(null, new BitSet(), 0, 0);
        }
        // Time the production path first, excluding the common queued-write barrier and stat.
        // The baseline that follows can benefit from a warm region/file cache.
        long start = System.nanoTime();
        SavedLand.Region saved = reader.scanRegion(tile);
        long surface = System.nanoTime() - start;
        start = System.nanoTime();
        reader.scan(tile);
        return new Result(saved.surface(), saved.full(), System.nanoTime() - start, surface);
    }
}
