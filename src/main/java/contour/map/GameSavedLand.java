package contour.map;

import java.io.EOFException;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipException;
import net.minecraft.ResourceLocationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtException;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.storage.LevelResource;
import contour.Area;
import contour.mixin.EntityStorageAccess;
import contour.mixin.PersistentEntitySectionManagerAccess;
import contour.mixin.ServerLevelAccess;
import contour.structure.Candidate;
import contour.structure.CandidateFactory;

/**
 * Reads one existing region at a time through the game's scanner, including queued writes but not live chunks.
 * We never create region files or change chunk data; the game's own region cache may pad an existing file
 * to a sector boundary when it closes it.
 */
final class GameSavedLand implements SavedLand {
    private static final FieldSelector[] FIELDS = {
        new FieldSelector(IntTag.TYPE, "DataVersion"), new FieldSelector(StringTag.TYPE, "Status"),
        new FieldSelector("structures", CompoundTag.TYPE, "starts"),
        new FieldSelector("Level", StringTag.TYPE, "Status"),
        new FieldSelector("Level", "Structures", CompoundTag.TYPE, "Starts")
    };
    private static final FieldSelector[] SURFACE_FIELDS = surfaceFields();
    /** StructureCheck will not partially upgrade earlier data. */
    private static final int LAST_FULL_UPGRADE = 1493;

    private final ServerLevel level;
    private final IOWorker scanner;
    private final StructurePieceSerializationContext context;
    private final Registry<Structure> structures;
    private final CandidateFactory factory;
    private final long seed;
    private final StorageWait wait;
    private final Entities entities;
    private final SavedSurface surface;
    private final int currentVersion;

    private static FieldSelector[] surfaceFields() {
        FieldSelector[] fields = Arrays.copyOf(FIELDS, FIELDS.length + 3);
        fields[FIELDS.length] = new FieldSelector("Heightmaps", LongArrayTag.TYPE, "WORLD_SURFACE");
        fields[FIELDS.length + 1] = new FieldSelector("Heightmaps", LongArrayTag.TYPE, "OCEAN_FLOOR");
        fields[FIELDS.length + 2] = new FieldSelector(ListTag.TYPE, "sections");
        return fields;
    }

    GameSavedLand(ServerLevel level, BooleanSupplier stopping) throws IOException {
        this.level = level;
        wait = new StorageWait(stopping);
        if (!(level.getChunkSource().chunkScanner() instanceof IOWorker worker)) {
            throw new IOException("the overworld scanner does not expose its queued writes");
        }
        scanner = worker;
        var manager = (PersistentEntitySectionManagerAccess)((ServerLevelAccess)level).contour$entities();
        entities = manager.contour$storage() instanceof EntityStorage storage
                ? new SavedEntities(((EntityStorageAccess)storage).contour$regions(), wait) : Entities.NONE;
        context = StructurePieceSerializationContext.fromLevel(level);
        structures = context.registryAccess().registryOrThrow(Registries.STRUCTURE);
        factory = new CandidateFactory(level.getServer().getStructureManager());
        seed = level.getSeed();
        surface = new SavedSurface(level.getMinBuildHeight(), level.getMaxBuildHeight(), SavedSurface::mapColour);
        currentVersion = SharedConstants.getCurrentVersion().getDataVersion().getVersion();
    }

    Path regions() {
        return DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT))
                .resolve("region");
    }

    @Override
    public void beforeStamp() throws IOException {
        wait.checkStopping();
        wait.await(scanner.synchronize(false), "waiting for the overworld's queued chunk writes");
    }

    @Override
    public Entities entities() { return entities; }

    private record SavedEntities(SimpleRegionStorage storage, StorageWait waiting) implements Entities {
        @Override
        public void synchronize() throws IOException {
            waiting.await(storage.synchronize(false), "waiting for the overworld's queued entity writes");
        }

        @Override
        public List<CompoundTag> read(List<ChunkPos> chunks) throws IOException {
            waiting.checkStopping();
            List<CompletableFuture<Optional<CompoundTag>>> reads = chunks.stream().map(storage::read).toList();
            waiting.await(CompletableFuture.allOf(reads.toArray(CompletableFuture<?>[]::new)).handle((unused, failure) -> null),
                    "reading the overworld's saved entities");
            List<CompoundTag> found = new ArrayList<>();
            for (var read : reads) {
                if (read.isCompletedExceptionally()) throw new Unreadable();
                read.join().ifPresent(found::add);
            }
            return found;
        }
    }

    @Override
    public TileLand scan(TilePos tile) throws IOException {
        return scan(tile, null);
    }

    @Override
    public Region scanRegion(TilePos tile) throws IOException {
        SurfaceRead result = new SurfaceRead();
        TileLand land = scan(tile, result);
        return new Region(land, result.pixels == null ? null : result.pixels.finish(), result.full);
    }

    private static final class SurfaceRead {
        private final BitSet full = new BitSet();
        private SurfacePixels pixels;
    }

    private TileLand scan(TilePos tile, SurfaceRead result) throws IOException {
        wait.checkStopping();
        Area area = tile.area();
        FieldSelector[] fields = result == null ? FIELDS : SURFACE_FIELDS;
        // Preserve the structures-only baseline. A combined scan retains at most one row of section tags.
        int window = result == null ? TilePos.SLOTS : TilePos.CHUNKS;
        CollectFields[] tags = new CollectFields[window];
        CompletableFuture<?>[] scans = new CompletableFuture<?>[window];
        BitSet decided = new BitSet();
        List<Candidate> candidates = new ArrayList<>();
        String action = "scanning region " + tile;
        for (int base = 0; base < TilePos.SLOTS; base += window) {
            wait.checkStopping();
            for (int i = 0; i < window; i++) {
                tags[i] = new CollectFields(fields);
                scans[i] = scanner.scanChunk(chunk(area, base + i), tags[i]);
            }
            wait.await(CompletableFuture.allOf(scans).handle((unused, failure) -> null), action);
            for (int i = 0; i < window; i++) {
                int slot = base + i;
                try {
                    scans[i].join();
                } catch (CompletionException failed) {
                    if (unreadableRecord(failed.getCause())) continue;
                    throw new IOException("could not scan saved chunk " + chunk(area, slot), failed.getCause());
                }
                if (!(tags[i].getResult() instanceof CompoundTag tag)) continue;
                if (result != null) {
                    if (SavedSurface.counts(tag, currentVersion)) {
                        result.full.set(slot);
                        if (result.pixels == null) result.pixels = new SurfacePixels();
                        surface.put(tag, slot, result.pixels);
                    }
                    // Surface-only fields must not participate in the structure check's partial datafix.
                    tag.remove("Heightmaps");
                    tag.remove("sections");
                }
                if (decided(tag, area, slot, candidates)) decided.set(slot);
            }
        }
        return new TileLand(decided, candidates);
    }

    private static ChunkPos chunk(Area area, int slot) {
        return new ChunkPos(area.x1() + slot % TilePos.CHUNKS, area.z1() + slot / TilePos.CHUNKS);
    }

    private boolean decided(CompoundTag tag, Area area, int slot, List<Candidate> candidates) throws IOException {
        // Use the same partial datafix path as StructureCheck; older records need a full upgrade, not a guess.
        int version = ChunkStorage.getVersion(tag);
        if (version <= LAST_FULL_UPGRADE) {
            String status = tag.getString("Status");
            if (status.isEmpty()) status = tag.getCompound("Level").getString("Status");
            if (status.equals("minecraft:empty") || status.equals("empty")) return false;
            throw new IOException("saved chunk " + chunk(area, slot) + " needs a full data upgrade (DataVersion " + version + ")");
        }
        ChunkStorage.injectDatafixingContext(tag, level.dimension(), level.getChunkSource().getGenerator().getTypeNameForDataFixer());
        CompoundTag fixed = DataFixTypes.CHUNK.updateToCurrentVersion(level.getServer().getFixerUpper(), tag, version);
        if (!ChunkStatus.byName(fixed.getString("Status")).isOrAfter(ChunkStatus.STRUCTURE_STARTS)) return false;
        CompoundTag starts = fixed.getCompound("structures").getCompound("starts");
        if (starts.isEmpty()) return true;
        ChunkPos pos = chunk(area, slot);
        Set<String> keys = starts.getAllKeys();
        Set<Structure> loaded = keys.size() > 1 ? new HashSet<>() : null;
        int from = candidates.size();
        for (String key : keys) {
            ResourceLocation name = ResourceLocation.tryParse(key);
            Structure structure = name == null ? null : structures.get(name);
            if (structure == null) continue;
            CompoundTag saved = starts.getCompound(key);
            StructureStart start;
            try {
                start = StructureStart.loadStaticStart(context, saved, seed);
            } catch (ResourceLocationException malformed) {
                candidates.subList(from, candidates.size()).clear();
                return false;
            }
            if (start == null || start == StructureStart.INVALID_START || !start.isValid()) continue;
            if (start.getStructure() != structure || !start.getChunkPos().equals(pos) || loaded != null && !loaded.add(structure)) {
                throw new IOException("inconsistent saved start " + name + " in chunk " + pos);
            }
            try {
                candidates.add(factory.saved(pos.x, pos.z, structures.getKey(structure), structure, start, saved));
            } catch (IOException malformed) {
                throw new IOException("inconsistent saved start " + name + " in chunk " + pos, malformed);
            }
        }
        return true;
    }

    private static boolean unreadableRecord(Throwable cause) {
        if (cause instanceof EOFException || cause instanceof ZipException || cause instanceof UTFDataFormatException
                || cause instanceof NbtException) return true;
        // The NBT parser also uses plain IOException for an invalid tag type. Do not swallow IO from region storage.
        StackTraceElement[] trace = cause.getStackTrace();
        return (cause instanceof IOException || cause instanceof NegativeArraySizeException) && trace.length != 0
                && trace[0].getClassName().startsWith("net.minecraft.nbt.");
    }
}
