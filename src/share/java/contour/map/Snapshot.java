package contour.map;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.AreaPredictor;
import contour.Prediction;
import contour.PredictionOptions;
import contour.placement.Placement;
import contour.structure.Candidate;
import contour.terrain.TerrainTile;

final class Snapshot {
    static final int MAX_SIDE = 16, MAX_SELECTION = 256, MAX_TILES = 512, MAX_UPLOAD = 16 << 20;
    private static final int MAX_TILE_PINS = 2048, MAX_PINS = 65536, MAX_NAMES = 8192, EDGE = MapCommand.FARTHEST;
    private static final int MIN_TILE = -EDGE / TilePos.BLOCKS, MAX_TILE = (EDGE - TilePos.BLOCKS + 1) / TilePos.BLOCKS;
    static final int MIN_BLOCK = MIN_TILE * TilePos.BLOCKS, MAX_BLOCK = MAX_TILE * TilePos.BLOCKS + TilePos.BLOCKS - 1;
    private static final int HEADER_BYTES = 20, EXTRAS_HEADER_BYTES = 4, EXTRA_BYTES = 8, TILE_HEADER_BYTES = 12, PIN_BYTES = 12;
    private static final int DENSE_VERSION = 3, SPARSE_VERSION = 4, NAMED_VERSION = 5;
    /** Version 5 puts a pin's Gatekeeper above its index in the saved list; {@link #MAX_TILE_PINS} fits below. */
    private static final int GATEKEEPER_SHIFT = 11;
    private static final Comparator<TilePos> ROW_ORDER = Comparator.comparingInt(TilePos::z).thenComparingInt(TilePos::x);
    private static final byte[] MAGIC = {'P', 'B', 'E', 'X'};
    private static final Pattern RESOURCE = Pattern.compile("[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,128}");

    private Snapshot() {}

    record Scope(int x, int z, int width, int height) {
        Scope {
            if (width < 1 || width > MAX_SIDE || height < 1 || height > MAX_SIDE || x < MIN_TILE || z < MIN_TILE
                    || x > MAX_TILE - width + 1 || z > MAX_TILE - height + 1) throw new IllegalArgumentException();
        }

        static Scope around(int blockX, int blockZ, int side) {
            TilePos anchor = MapFind.origin(blockX, blockZ);
            return new Scope(corner(anchor.x(), side), corner(anchor.z(), side), side, side);
        }

        private static int corner(int anchor, int side) {
            return Math.clamp(anchor - side / 2, MIN_TILE, MAX_TILE - side + 1);
        }

        int count() { return width * height; }
        TilePos tile(int index) { return new TilePos(x + index % width, z + index / width); }

        boolean contains(TilePos tile) {
            return tile.x() >= x && tile.x() < x + width && tile.z() >= z && tile.z() < z + height;
        }
    }

    /** Every tile that an inclusive rectangle of blocks touches. */
    record Selection(TilePos low, TilePos high) {
        static Selection ofBlocks(int x1, int z1, int x2, int z2) {
            return new Selection(MapFind.origin(Math.min(x1, x2), Math.min(z1, z2)),
                    MapFind.origin(Math.max(x1, x2), Math.max(z1, z2)));
        }

        long count() { return (high.x() - low.x() + 1L) * (high.z() - low.z() + 1L); }
    }

    /** The dense rectangle first shared, then separately selected tiles in row order. */
    record Coverage(Scope base, List<TilePos> extras) {
        Coverage {
            extras = List.copyOf(extras);
            if (extras.size() > MAX_TILES - base.count()) throw new IllegalArgumentException();
            TilePos last = null;
            for (TilePos tile : extras) {
                if (tile.x() < MIN_TILE || tile.x() > MAX_TILE || tile.z() < MIN_TILE || tile.z() > MAX_TILE || base.contains(tile)
                        || last != null && ROW_ORDER.compare(last, tile) >= 0) throw new IllegalArgumentException();
                last = tile;
            }
        }

        Coverage(Scope base) { this(base, List.of()); }

        Coverage with(Selection selection) throws TooLarge {
            var tiles = new TreeSet<>(ROW_ORDER);
            tiles.addAll(extras);
            for (int z = selection.low().z(); z <= selection.high().z(); z++) {
                for (int x = selection.low().x(); x <= selection.high().x(); x++) {
                    var tile = new TilePos(x, z);
                    if (!base.contains(tile) && tiles.add(tile) && tiles.size() > MAX_TILES - base.count()) throw new TooLarge();
                }
            }
            return new Coverage(base, List.copyOf(tiles));
        }

        int count() { return base.count() + extras.size(); }

        TilePos tile(int index) {
            int dense = base.count();
            return index < dense ? base.tile(index) : extras.get(index - dense);
        }

        /** Whether every chunk of the rectangle, inclusive, is shared. */
        boolean covers(int chunkX1, int chunkZ1, int chunkX2, int chunkZ2) {
            TilePos low = TilePos.ofChunk(chunkX1, chunkZ1), high = TilePos.ofChunk(chunkX2, chunkZ2);
            for (int z = low.z(); z <= high.z(); z++) {
                for (int x = low.x(); x <= high.x(); x++) {
                    var tile = new TilePos(x, z);
                    if (!base.contains(tile) && Collections.binarySearch(extras, tile, ROW_ORDER) < 0) return false;
                }
            }
            return true;
        }
    }

    static byte[] capture(ServerLevel level, Coverage coverage, BooleanSupplier stopping, IntConsumer progress) throws IOException {
        check(stopping);
        var predictor = new AreaPredictor(level);
        var saved = new GameSavedLand(level, stopping);
        var regions = saved.regions();
        var out = new Writer(coverage);
        List<Candidate> candidates = new ArrayList<>();
        int[] end = new int[coverage.count()];
        Snapshot.<Input, Result>runPipeline(end.length, workers(end.length), stopping, i -> {
            TilePos tile = coverage.tile(i);
            saved.beforeStamp();
            var region = RegionStamps.Stamp.read(regions.resolve(tile.regionFile())).exists() ? saved.scanRegion(tile) : null;
            if (region == null) return new Input(tile, TileLand.EMPTY, null);
            var land = Gatekeepers.find(region.land(), regions, saved.entities()).land();
            return new Input(tile, land, region.surface());
        }, () -> {
            var worker = predictor.worker(PredictionOptions.FULL);
            return (input, stop) -> predict(worker, input, stop);
        }, (i, result) -> {
            out.predicted(result);
            candidates.addAll(result.candidates());
            end[i] = candidates.size();
            progress.accept(i + 1);
        });
        check(stopping);
        var rule = predictor.rule();
        var rows = Placement.judge(candidates, candidates.size(), rule, rule == null ? 0 : Placement.reach(candidates),
                (x1, z1, x2, z2) -> {
                    check(stopping);
                    return coverage.covers(x1, z1, x2, z2);
                });
        int start = 0;
        for (int i = 0; i < end.length; i++) {
            check(stopping);
            for (int j = start; j < end[i]; j++) {
                var row = rows.get(j);
                out.pin(i, row.structure(), row.state(), row.saved(), row.gatekeeper(), row.layout().pieceBox());
            }
            start = end[i];
        }
        return out.finish(stopping);
    }

    private record Input(TilePos tile, TileLand land, SurfaceFile.Tile surface) {}
    private record Result(TerrainTile terrain, SurfaceFile.Tile surface, List<Candidate> candidates) {}

    private static Result predict(AreaPredictor.Worker worker, Input input, BooleanSupplier stop) {
        TilePos tile = input.tile();
        var local = TileLand.reconcile(tile, null, input.land(), (x, z) -> {
            check(stop);
            return worker.candidates(x, z);
        }).candidates();
        var terrain = worker.terrain(tile.x(), tile.z(), stop);
        if (terrain == null) throw new CancellationException();
        return new Result(terrain, input.surface(), local);
    }

    static int workers(int tiles) {
        int requested = Integer.getInteger("contour.share.workers", 0);
        return Math.min(tiles, requested > 0 ? Math.min(requested, 8)
                : Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 3));
    }

    interface Read<I> { I read(int index) throws IOException; }
    interface Compute<I, O> { O compute(I input, BooleanSupplier stop) throws IOException; }
    interface Consume<O> { void accept(int index, O output) throws IOException; }

    private record Completed<O>(int index, O output) {}

    /** Only compute runs off-thread. The window includes results waiting for earlier tiles to finish. */
    static <I, O> void runPipeline(int tiles, int workers, BooleanSupplier stopping, Read<I> read,
                                   Supplier<Compute<I, O>> factory, Consume<O> consume) throws IOException {
        check(stopping);
        if (workers == 1) {
            var worker = factory.get();
            for (int i = 0; i < tiles; i++) {
                check(stopping);
                I input = read.read(i);
                check(stopping);
                O output = worker.compute(input, stopping);
                check(stopping);
                consume.accept(i, output);
            }
            return;
        }

        var cancelled = new AtomicBoolean();
        BooleanSupplier stop = () -> cancelled.get() || Thread.currentThread().isInterrupted() || stopping.getAsBoolean();
        var local = ThreadLocal.withInitial(factory);
        var threads = Thread.ofPlatform().daemon().name("contour-share-worker-", 1).factory();
        try (var pool = Executors.newFixedThreadPool(workers, threads)) {
            var completed = new ExecutorCompletionService<Completed<O>>(pool);
            var ready = new HashMap<Integer, O>();
            int submitted = 0, next = 0;
            try {
                while (next < tiles) {
                    check(stopping);
                    while (submitted < tiles && submitted - next < 2 * workers) {
                        int index = submitted++;
                        I input = read.read(index);
                        check(stopping);
                        completed.submit(() -> {
                            check(stop);
                            return new Completed<>(index, local.get().compute(input, stop));
                        });
                    }
                    var future = completed.poll(50, TimeUnit.MILLISECONDS);
                    if (future == null) continue;
                    var result = future.get();
                    ready.put(result.index(), result.output());
                    while (ready.containsKey(next)) {
                        check(stopping);
                        consume.accept(next, ready.remove(next));
                        next++;
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } catch (ExecutionException failed) {
                switch (failed.getCause()) {
                    case IOException io -> throw io;
                    case RuntimeException runtime -> throw runtime;
                    case Error error -> throw error;
                    default -> throw new AssertionError(failed.getCause());
                }
            } finally {
                cancelled.set(true);
                pool.shutdownNow();
            }
        }
        check(stopping);
    }

    static void check(BooleanSupplier stopping) {
        if (Thread.currentThread().isInterrupted() || stopping.getAsBoolean()) throw new CancellationException();
    }

    private static boolean inBounds(TilePos tile, int x, int z) {
        int centerX = tile.x() * TilePos.BLOCKS + TilePos.BLOCKS / 2;
        int centerZ = tile.z() * TilePos.BLOCKS + TilePos.BLOCKS / 2;
        return x >= -EDGE && x <= EDGE && z >= -EDGE && z <= EDGE
                && Math.abs(x - centerX) <= 2048 && Math.abs(z - centerZ) <= 2048;
    }

    private static int aligned(int size) { return (size + 3) & ~3; }

    static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private record Pin(String name, int x, int z, boolean sure, boolean saved, int gatekeeper) {}

    private static final class Tile {
        final TilePos pos;
        final byte[] terrain, surface;
        final List<Pin> pins = new ArrayList<>();
        int saved;

        Tile(TilePos pos, byte[] terrain, byte[] surface) {
            this.pos = pos;
            this.terrain = terrain;
            this.surface = surface;
        }
    }

    static final class Writer {
        private final Coverage coverage;
        private final Tile[] tiles;
        private final TreeMap<String, Integer> structures = new TreeMap<>();
        private final Set<String> resources = new HashSet<>();
        private int written, pins, namesBytes, size = HEADER_BYTES;
        private int predictedPins;
        private boolean named;

        Writer(Coverage coverage) {
            this.coverage = coverage;
            tiles = new Tile[coverage.count()];
            int extras = coverage.extras().size();
            if (extras > 0) size += EXTRAS_HEADER_BYTES + extras * EXTRA_BYTES;
        }

        private void predicted(Result result) throws IOException {
            TilePos tile = coverage.tile(written);
            tile(result.terrain(), result.surface());
            int localPins = 0;
            for (Candidate candidate : result.candidates()) {
                if (candidate.blocks() == 0) continue;
                var center = candidate.layout().pieceBox().getCenter();
                if (inBounds(tile, center.getX(), center.getZ())) localPins++;
            }
            predictedPins += localPins;
            if (localPins > MAX_TILE_PINS || predictedPins > MAX_PINS) throw new TooLarge();
            checkSpace(predictedPins * PIN_BYTES);
        }

        void tile(TerrainTile terrain, SurfaceFile.Tile surface) throws IOException {
            if (written == tiles.length) throw new IOException();
            TilePos pos = coverage.tile(written);
            if (terrain.x() != pos.x() || terrain.z() != pos.z()) throw new IOException();
            for (var biome : terrain.biomes()) resource(biome.name());
            byte[] pbtr = TerrainFile.bytes(terrain);
            byte[] pbsf = surface == null ? null : SurfaceFile.bytes(surface);
            reserve(aligned(TILE_HEADER_BYTES + pbtr.length + (pbsf == null ? 0 : pbsf.length)));
            tiles[written++] = new Tile(pos, pbtr, pbsf);
        }

        void pin(int tileIndex, String name, Prediction.State state, boolean saved, int gatekeeper, BoundingBox box)
                throws IOException {
            if (state == Prediction.State.EMPTY) return;
            boolean sure = state == Prediction.State.SURE;
            if (saved && !sure || gatekeeper != 0 && !(saved && Gatekeepers.valid(name, gatekeeper))) throw new IOException();
            var center = box.getCenter();
            int x = center.getX(), z = center.getZ();
            Tile tile = tiles[tileIndex];
            if (!inBounds(tile.pos, x, z)) return;
            if (tile.pins.size() == MAX_TILE_PINS || pins == MAX_PINS) throw new TooLarge();
            resource(name);
            if (structures.putIfAbsent(name, -1) == null) {
                int next = namesBytes + 1 + name.length();
                reserve(aligned(next) - aligned(namesBytes));
                namesBytes = next;
            }
            if (gatekeeper != 0 && !named) {
                if (coverage.extras().isEmpty()) reserve(EXTRAS_HEADER_BYTES);
                named = true;
            }
            reserve(PIN_BYTES + (saved && tile.saved % 2 == 0 ? 4 : 0));
            tile.pins.add(new Pin(name, x, z, sure, saved, gatekeeper));
            if (saved) tile.saved++;
            pins++;
        }

        private void resource(String name) throws IOException {
            if (resources.contains(name)) return;
            if (!RESOURCE.matcher(name).matches()) throw new IOException();
            if (resources.size() == MAX_NAMES) throw new TooLarge();
            resources.add(name);
        }

        private void checkSpace(int more) throws TooLarge {
            if (more > MAX_UPLOAD - size) throw new TooLarge();
        }

        private void reserve(int more) throws TooLarge {
            checkSpace(more);
            size += more;
        }

        byte[] finish(BooleanSupplier stopping) throws IOException {
            check(stopping);
            if (written != tiles.length) throw new IOException();
            var body = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
            var base = coverage.base();
            var extras = coverage.extras();
            int version = named ? NAMED_VERSION : extras.isEmpty() ? DENSE_VERSION : SPARSE_VERSION;
            body.put(MAGIC).putShort((short)version).putShort((short)structures.size());
            body.putInt(base.x()).putInt(base.z()).putShort((short)base.width()).putShort((short)base.height());
            if (version != DENSE_VERSION) {
                body.putShort((short)extras.size()).putShort((short)0);
                for (TilePos tile : extras) body.putInt(tile.x()).putInt(tile.z());
            }
            int index = 0;
            for (var entry : structures.entrySet()) {
                entry.setValue(index++);
                String name = entry.getKey();
                body.put((byte)name.length());
                for (int i = 0; i < name.length(); i++) body.put((byte)name.charAt(i));
            }
            body.position(aligned(body.position()));
            for (Tile tile : tiles) {
                check(stopping);
                body.putInt(tile.terrain.length).putInt(tile.surface == null ? 0 : tile.surface.length);
                body.putShort((short)tile.pins.size()).putShort((short)tile.saved).put(tile.terrain);
                if (tile.surface != null) body.put(tile.surface);
                body.position(aligned(body.position()));
                for (Pin pin : tile.pins) {
                    int code = structures.get(pin.name()) * 2 + (pin.sure() ? 1 : 0);
                    body.putInt(pin.x()).putInt(pin.z()).putInt(code);
                }
                if (tile.saved != 0) {
                    for (int i = 0; i < tile.pins.size(); i++) {
                        Pin pin = tile.pins.get(i);
                        if (pin.saved()) body.putShort((short)(pin.gatekeeper() << GATEKEEPER_SHIFT | i));
                    }
                    body.position(aligned(body.position()));
                }
            }
            check(stopping);
            return body.array();
        }
    }
}
