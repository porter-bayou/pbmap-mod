package contour.map;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;

/** A server's last successful refresh of each tile, keyed by the region stamps taken before reading it. */
final class RegionStamps {
    private final Map<TilePos, Stamp> seen = new HashMap<>();
    /** Entities are written far more often than chunks, so their stamps never cause a chunk scan. */
    private final Map<TilePos, Map<TilePos, Stamp>> entitiesSeen = new HashMap<>();

    record Stamp(boolean exists, long size, FileTime modified) {
        private static final Stamp ABSENT = new Stamp(false, 0, null);

        static Stamp read(Path path) throws IOException {
            try {
                BasicFileAttributes file = Files.readAttributes(path, BasicFileAttributes.class);
                if (!file.isRegularFile()) throw new IOException("not a region file: " + path);
                return new Stamp(true, file.size(), file.lastModifiedTime());
            } catch (NoSuchFileException missing) {
                return ABSENT;
            }
        }
    }

    record Read(TileLand saved, SurfaceFile.Tile surface, Stamp stamp) {}

    /** Null means a usable tile has already seen this stamp; the scanner must never be asked to open absent land. */
    Read newer(Path regions, TilePos tile, boolean known, SavedLand reader) throws IOException {
        reader.beforeStamp();
        Stamp stamp = Stamp.read(regions.resolve(tile.regionFile()));
        if (known && stamp.equals(seen.get(tile))) return null;
        if (!stamp.exists) return new Read(TileLand.EMPTY, null, stamp);
        SavedLand.Region saved = reader.scanRegion(tile);
        return new Read(saved.land(), saved.surface(), stamp);
    }

    /** The names of a tile whose own region {@link #newer} found unchanged. */
    Gatekeepers.Names names(Path regions, TilePos tile, TileLand before, SavedLand reader) throws IOException {
        return Gatekeepers.refresh(before, regions, reader.entities(), entitiesSeen.getOrDefault(tile, Map.of()));
    }

    /** The matching tile is on disk now; a failed scan or failed write must not earn a cache hit. */
    void applied(TilePos tile, Read read) { seen.put(tile, read.stamp); }

    void applied(TilePos tile, Gatekeepers.Found found) {
        if (found.complete()) entitiesSeen.put(tile, found.stamps());
        else entitiesSeen.remove(tile);
    }

    void clear() {
        seen.clear();
        entitiesSeen.clear();
    }
}
