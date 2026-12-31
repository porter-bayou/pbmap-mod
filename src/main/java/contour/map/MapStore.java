package contour.map;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import contour.Prediction;
import contour.terrain.TerrainTile;

/**
 * The map's folder in the server's own files: {@code status.json}, {@code names.json}, structure files under
 * {@code tiles}, predicted terrain under {@code terrain}, and saved topography under {@code surface}. Every
 * file is replaced in one step. A structure file alone records its candidates and which chunks the save decided.
 */
final class MapStore {
    /** Shared disk ceiling for one tile or names document (256 KiB) and status document (64 KiB). */
    static final int MOST_TILE_BYTES = 256 << 10;
    static final int MOST_STATUS_BYTES = 64 << 10;
    private static final String PARTIAL = ".partial";

    @FunctionalInterface
    interface StatusWriter {
        void write(Path file, String text) throws IOException;
    }

    private final Path root, status, names;
    private final Path[] dirs = new Path[MapLayer.values().length];
    private final StatusWriter statusWriter;
    private final Object statusLock = new Object();
    private final MapMods mods = new MapMods();
    private record TerrainStamp(Path base, long size, FileTime modified, Object key) {}
    private final Map<TilePos, TerrainStamp> verified = new HashMap<>();
    // Guarded by statusLock. A worker snapshot made before a refusal must not overwrite it.
    private boolean commandChanged;
    private Status.CommandResult lastCommand;
    // The producer enumerates the inventory; console admission only reads this count.
    volatile int structureCount;
    private volatile Status emptyWorld;

    MapStore(Path root) { this(root, MapStore::publish); }

    MapStore(Path root, StatusWriter statusWriter) {
        this.root = root;
        this.statusWriter = statusWriter;
        status = root.resolve("status.json");
        names = root.resolve("names.json");
        for (MapLayer layer : MapLayer.values()) dirs[layer.ordinal()] = root.resolve(layer.folder);
    }

    Path root() { return root; }

    /** Only the serialized map jobs update this inventory; presence never consults it. */
    MapMods mods() { return mods; }

    /** True when the map root exists as a symlink or non-directory that must never be traversed. */
    boolean isUnsafeRoot() {
        return Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS);
    }

    boolean isAbsent() { return Files.notExists(root, LinkOption.NOFOLLOW_LINKS); }

    boolean hasFolder() { return Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS); }

    boolean hasStatus() { return Files.isRegularFile(status, LinkOption.NOFOLLOW_LINKS); }

    private Path dir(MapLayer layer) { return dirs[layer.ordinal()]; }

    /** Real root path when both {@code root} and {@code dir} are plain directories under {@code root}, else null. */
    private Path safeDir(Path dir) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || (!dir.equals(root) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))) return null;
        try {
            Path base = root.toRealPath();
            return dir.equals(root) || dir.toRealPath().startsWith(base) ? base : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** A plain file's bytes anchored beneath {@code root}, or null if missing, symlinked, or over {@code most}. */
    private byte[] readBounded(Path parent, Path file, int most) throws IOException {
        Path base = safeDir(parent);
        if (base == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        return readAnchored(base, file, most);
    }

    private static byte[] readAnchored(Path base, Path file, int most) throws IOException {
        try {
            if (!file.toRealPath().startsWith(base)) return null;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(most + 1);
                return bytes.length > most ? null : bytes;
            }
        } catch (NoSuchFileException discarded) {
            return null;
        }
    }

    private TerrainStamp terrainStamp(Path file) throws IOException {
        Path base = safeDir(file.getParent());
        if (base == null) return null;
        try {
            var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() && attrs.size() <= MOST_TILE_BYTES
                    ? new TerrainStamp(base, attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()) : null;
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    boolean hasTerrain(TilePos tile) throws IOException {
        Path file = dir(MapLayer.TERRAIN).resolve(tile.file());
        TerrainStamp stamp = terrainStamp(file);
        if (stamp != null && stamp.key() != null && stamp.equals(verified.get(tile))) return true;
        verified.remove(tile);
        return stamp != null && terrain(tile, file, stamp, null) != null;
    }

    static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notText) {
            return null;
        }
    }

    /** The text of one of the map's files, or null when it is missing, not a plain file, too large or not text. */
    private String read(Path parent, Path file, int most) throws IOException {
        byte[] bytes = readBounded(parent, file, most);
        return bytes == null ? null : decodeUtf8(bytes);
    }

    private static void publish(Path file, String text) throws IOException {
        publish(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void publish(Path file, byte[] bytes) throws IOException {
        publish(file, stage(file, bytes));
    }

    private static void publish(Path file, Path partial) throws IOException {
        Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Path stage(Path file, byte[] bytes) throws IOException {
        Path parent = file.getParent();
        Files.createDirectories(parent);
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a map directory: " + parent);
        Path partial = file.resolveSibling(file.getFileName() + PARTIAL);
        Files.deleteIfExists(partial);
        Files.write(partial, bytes, StandardOpenOption.CREATE_NEW);
        return partial;
    }

    record StatusFile(Status value, boolean legacy) {}

    /** The status on disk, or null when it is missing or invalid. */
    Status status() throws IOException { return loadStatus().value(); }

    StatusFile loadStatus() throws IOException {
        String text = read(root, status, MOST_STATUS_BYTES);
        if (text == null) return new StatusFile(null, false);
        Status parsed = Status.parse(text);
        if (parsed != null) return new StatusFile(parsed, false);
        // Existing deployments may have saved live positions. Keep their trusted stamp and job,
        // but rewrite the document at settle even if no other field has changed.
        try {
            JsonObject legacy = JsonParser.parseString(text).getAsJsonObject();
            if (legacy.remove("players") != null) {
                parsed = Status.parse(legacy.toString());
                if (parsed != null) return new StatusFile(parsed, true);
            }
        } catch (JsonParseException | IllegalStateException malformed) {
            // Leave invalid status to the existing reconciliation path.
        }
        return new StatusFile(null, false);
    }

    void rememberWorld(String stamp, Status.Spawn spawn) {
        emptyWorld = new Status(stamp, 0, null, Map.of(), spawn, null);
    }

    /** Leftover tiles without a trusted status must not be certified under the current world's stamp. */
    Status emptyStatus() { return hasNoTiles() && !hasStatus() ? emptyWorld : null; }

    private boolean hasNoTiles() {
        for (MapLayer layer : MapLayer.values()) {
            try {
                if (!tiles(layer).isEmpty()) return false;
            } catch (IOException unreadable) {
                return false;
            }
        }
        return !isUnsafeRoot();
    }

    /** Writes {@code names.json} atomically only when absent or changed. */
    void writeNames(byte[] bytes) throws IOException {
        if (isUnsafeRoot()) throw new IOException("not a map directory: " + root);
        if (bytes.length > MOST_TILE_BYTES) throw new IOException("names.json is too large to keep");
        byte[] existing = readBounded(root, names, MOST_TILE_BYTES);
        if (existing != null && Arrays.equals(existing, bytes)) return;
        publish(names, bytes);
    }

    byte[] readNamesBytes() throws IOException { return readBounded(root, names, MOST_TILE_BYTES); }

    void publish(Status status) throws IOException {
        synchronized (statusLock) {
            Status current = commandChanged && !Objects.equals(status.lastCommand(), lastCommand)
                    ? status.withLastCommand(lastCommand) : status;
            writeStatus(current.json());
        }
    }

    void clearCommand() {
        synchronized (statusLock) {
            commandChanged = true;
            lastCommand = null;
        }
    }

    void reject(Status.CommandResult result) throws IOException {
        synchronized (statusLock) {
            commandChanged = true;
            lastCommand = result;
            Status previous = status();
            if (previous == null) previous = emptyStatus();
            if (previous != null) writeStatus(previous.withLastCommand(result).json());
            // With no trusted status yet, include the result in the first reconciled snapshot.
        }
    }

    private void writeStatus(String text) throws IOException {
        statusWriter.write(status, text);
    }

    /** The tiles on disk (read-only so concurrent readers never delete an in-progress {@code .partial} file). */
    Set<TilePos> tiles(MapLayer layer) throws IOException {
        return tiles(layer, false);
    }

    private Set<TilePos> tiles(MapLayer layer, boolean clean) throws IOException {
        Set<TilePos> found = new HashSet<>();
        Path dir = dir(layer);
        if (safeDir(dir) == null) return found;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (clean && name.endsWith(PARTIAL)) {
                    deleteIfNotDir(file);
                    continue;
                }
                TilePos tile = TilePos.ofFile(name);
                if (tile != null) found.add(tile);
            }
        }
        return found;
    }

    /** Only the producer can clean abandoned writes and overlays without a structure tile. */
    Set<TilePos> prepareTiles(boolean sameWorld) throws IOException {
        synchronized (statusLock) {
            if (hasFolder()) {
                deleteIfNotDir(root.resolve("status.json" + PARTIAL));
                deleteIfNotDir(root.resolve("names.json" + PARTIAL));
            }
        }
        if (!sameWorld) verified.clear();
        Set<TilePos> structures = tiles(MapLayer.STRUCTURES, true);
        if (!sameWorld) {
            discard(MapLayer.STRUCTURES, structures);
            structures.clear();
        }
        for (MapLayer layer : MapLayer.OVERLAYS) {
            for (TilePos tile : tiles(layer, true)) {
                if (!structures.contains(tile)) remove(layer, tile);
            }
        }
        return structures;
    }

    private static void deleteIfNotDir(Path file) throws IOException {
        if (!Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file);
    }

    /** Search needs the verdict the file holds, not the candidate that can be judged differently later. */
    String structureRows(TilePos tile) throws IOException {
        Path dir = dir(MapLayer.STRUCTURES);
        return read(dir, dir.resolve(tile.file()), MOST_TILE_BYTES);
    }

    TerrainTile terrain(TilePos tile) throws IOException {
        return terrain(tile, null);
    }

    TerrainTile terrain(TilePos tile, String biome) throws IOException {
        Path file = dir(MapLayer.TERRAIN).resolve(tile.file());
        TerrainStamp stamp = terrainStamp(file);
        if (stamp == null) {
            verified.remove(tile);
            return null;
        }
        return terrain(tile, file, stamp, biome);
    }

    private TerrainTile terrain(TilePos tile, Path file, TerrainStamp stamp, String biome) throws IOException {
        byte[] bytes = readAnchored(stamp.base(), file, MOST_TILE_BYTES);
        TerrainTile result = bytes == null ? null : TerrainFile.read(bytes, tile, biome);
        if (result != null) verified.put(tile, stamp);
        else if (biome == null || !stamp.equals(verified.get(tile))) verified.remove(tile);
        return result;
    }

    /** A square without usable structures must not be counted or published with leftover overlays. */
    void removeSquare(TilePos tile) throws IOException {
        for (MapLayer layer : MapLayer.values()) remove(layer, tile);
    }

    /** Writes a tile's file unless it already says exactly this. Returns whether it wrote. */
    boolean write(TilePos tile, BitSet decided, List<Prediction> predictions) throws IOException {
        return write(tile, TileFile.text(decided, predictions), structureRows(tile));
    }

    boolean write(TilePos tile, String text, String previous) throws IOException {
        if (text.equals(previous)) return false;
        writeTile(dir(MapLayer.STRUCTURES).resolve(tile.file()), text.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    void writeTerrain(TerrainTile tile) throws IOException {
        TilePos pos = new TilePos(tile.x(), tile.z());
        Path file = dir(MapLayer.TERRAIN).resolve(pos.file());
        Path partial = stageTile(file, TerrainFile.bytes(tile));
        // Stamp the bytes we wrote, not a possible replacement after the rename.
        TerrainStamp stamp = terrainStamp(partial);
        publish(file, partial);
        if (stamp != null) verified.put(pos, stamp);
        else verified.remove(pos);
    }

    void writeSurface(TilePos pos, SurfaceFile.Tile tile) throws IOException {
        if (tile == null) remove(MapLayer.SURFACE, pos);
        else writeTile(dir(MapLayer.SURFACE).resolve(pos.file()), SurfaceFile.bytes(tile));
    }

    private void writeTile(Path file, byte[] bytes) throws IOException {
        publish(file, stageTile(file, bytes));
    }

    private Path stageTile(Path file, byte[] bytes) throws IOException {
        if (isUnsafeRoot()) throw new IOException("not a map directory: " + root);
        if (bytes.length > MOST_TILE_BYTES) throw new IOException("tile " + file.getFileName() + " is too large to keep");
        return stage(file, bytes);
    }

    void remove(MapLayer layer, TilePos tile) throws IOException {
        if (layer == MapLayer.TERRAIN) verified.remove(tile);
        Path dir = dir(layer);
        if (safeDir(dir) != null) Files.deleteIfExists(dir.resolve(tile.file()));
    }

    void discard(MapLayer layer, Set<TilePos> existing) throws IOException {
        int remaining = existing.size();
        if (layer == MapLayer.STRUCTURES) structureCount = remaining;
        for (TilePos tile : existing) {
            remove(layer, tile);
            if (layer == MapLayer.STRUCTURES) structureCount = --remaining;
        }
    }
}
