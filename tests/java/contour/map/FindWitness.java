package contour.map;

import static contour.Witnesses.await;
import static contour.Witnesses.check;
import static contour.Witnesses.until;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.Witnesses;
import contour.placement.Overlapless;
import contour.structure.Candidate;
import contour.structure.Layout;
import contour.terrain.BiomeColours;
import contour.terrain.TerrainSampler;
import contour.terrain.TerrainTile;

final class FindWitness {
    private static final String TARGET = "mod:target", OTHER = "mod:other";
    private static final String REQUEST = "1234567890abcdef";
    private static final MapFind.Query STRUCTURE = new MapFind.Query(MapFind.Kind.STRUCTURE, TARGET, false);
    private static final MapFind.Query BIOME = new MapFind.Query(MapFind.Kind.BIOME, TARGET, false);
    private static final TilePos ORIGIN = new TilePos(0, 0), EAST = new TilePos(1, 0), SOUTH = new TilePos(0, 1);

    private FindWitness() {}

    static void run(Path root) throws IOException {
        names();
        mapped(root.resolve("mapped"));
        misplaced(root.resolve("misplaced"));
        acrossEdge(root.resolve("edge"));
        acrossCorner(root.resolve("corner"));
        widenedOrder();
        wider(root.resolve("wider"));
        sure(root.resolve("sure"));
        rejudged(root.resolve("rejudged"));
        rejectedCoverage(root.resolve("rejected-coverage"));
        repaired(root.resolve("repair"), false);
        repaired(root.resolve("failed-repair"), true);
        biome(root.resolve("biome"));
        biomeCorruptSquare(root.resolve("biome-corrupt"));
        biomeMissingTerrain(root.resolve("biome-no-terrain"));
        exhausted(root.resolve("exhausted"));
        interrupted(root.resolve("stopped"), false);
        interrupted(root.resolve("failed"), true);
        failedPrologue(root.resolve("prologue"));
        failedWorldSwitchDiscard(root.resolve("failed-world-switch"));
        standaloneStartupLeftovers(root.resolve("standalone-startup"));
        worldSwitchClearsOldFindHit(root.resolve("world-switch-hit"));
        failedNeighbour(root.resolve("neighbour"), new Overlapless(Set.of(), "none"));
        failedNeighbour(root.resolve("independent-neighbour"), null);
        refusals(root.resolve("refusals"));
        refusalBeforeFirstStatus(root.resolve("first-status"));
    }

    private static void names() {
        var names = new MapNames(List.of("zmod:first", "bad name", "mod:some/thing", "zmod:first"), List.of("mod:biome"));
        String text = new String(names.document().bytes(), StandardCharsets.UTF_8);
        check(text.equals("{\"schema\":1,\"structures\":[\"mod:some/thing\",\"zmod:first\"],\"biomes\":[\"mod:biome\"]}"),
                "catalogue names are canonical, sorted and unique");
        var reversed = new MapNames(List.of("mod:some/thing", "zmod:first"), List.of("mod:biome"));
        check(reversed.document().sha256().equals(names.document().sha256()), "world registry iteration order cannot alter the hash");

        List<String> many = new ArrayList<>();
        for (int i = 18192; i >= 10000; i--) many.add("mod:z" + i);
        var listLimited = new MapNames(many, List.of("mod:biome"));
        JsonObject capped = document(listLimited);
        var starts = capped.getAsJsonArray("structures");
        check(capped.get("more").getAsBoolean() && starts.size() == 8192 && starts.get(8191).getAsString().equals("mod:z18191")
                        && listLimited.holds(new MapFind.Query(MapFind.Kind.STRUCTURE, "mod:z18192", false)),
                "the count limit keeps a sorted prefix without refusing a valid unpublished name");

        List<String> longStructures = new ArrayList<>(), longBiomes = new ArrayList<>();
        for (int i = 1000; i < 3000; i++) {
            longStructures.add("mod:s" + i + "x".repeat(123));
            longBiomes.add("mod:b" + i + "x".repeat(123));
        }
        var byteLimited = new MapNames(longStructures, longBiomes);
        JsonObject reduced = document(byteLimited);
        check(reduced.get("more").getAsBoolean() && reduced.getAsJsonArray("structures").isEmpty()
                        && reduced.getAsJsonArray("biomes").size() < longBiomes.size()
                        && byteLimited.document().bytes().length <= 256 << 10
                        && byteLimited.document().bytes().length + 135 > 256 << 10
                        && byteLimited.holds(new MapFind.Query(MapFind.Kind.BIOME, longBiomes.getLast(), false)),
                "the byte limit drops the end of structures first, then fits the largest biome prefix");
    }

    private static JsonObject document(MapNames names) {
        return JsonParser.parseString(new String(names.document().bytes(), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static void mapped(Path root) throws IOException {
        MapStore store = seeded(root);
        BoundingBox pieces = new BoundingBox(-240, 60, 251, -239, 62, 252);
        BoundingBox whole = new BoundingBox(-250, 58, 241, -231, 64, 262);
        Prediction written = new Prediction(-16, 15, TARGET, new Layout(whole, pieces, 1, 1), 2,
                false, false, false, false, false, 0);
        store.write(new TilePos(-1, 0), new BitSet(), List.of(written));
        MapJob.World world = unopened(null, "a hit at spawn must not open prediction or saved storage");
        Status.Job job = search(store, world, STRUCTURE, -239, 252);
        check(done(job, 0, new MapFind.Hit(-239, 252, true)) && job.total() == 0 && job.x1() == -1 && job.z1() == 0,
                "a mapped square is read from disk, rounding the piece midpoint like the dashboard, with no new square");
    }

    private static void misplaced(Path root) throws IOException {
        MapStore store = seeded(root);
        var copied = candidate(32, 15, TARGET, 250, 250, false);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(copied, false, false, false)));
        store.writeTerrain(terrain(ORIGIN, 0, 0));
        List<TilePos> sampled = new ArrayList<>();
        var world = game(root, (x, z) -> x == 15 && z == 15 ? List.of(candidate(x, z, TARGET, 251, 250, false)) : List.of(),
                tile -> { sampled.add(tile); return terrain(tile, -1, -1); });
        Status.Job job = search(store, world, STRUCTURE, 250, 250);
        var written = new MapFind(STRUCTURE, 250, 250);
        check(done(job, 1, new MapFind.Hit(251, 250, true)) && sampled.equals(List.of(ORIGIN))
                        && written.read(store, ORIGIN) && job.find().equals(written.progress()),
                "the invalid square and its overlays are replaced in the first search step, not skipped or trusted");
    }

    private static void acrossEdge(Path root) throws IOException {
        MapStore store = new MapStore(root);
        List<TilePos> tiles = new ArrayList<>();
        var world = game(root, (x, z) -> z != 15 ? List.of() : switch (x) {
            case 31 -> List.of(candidate(x, z, TARGET, 505, 250, false));
            case 32 -> List.of(candidate(x, z, TARGET, 501, 250, false));
            default -> List.of();
        }, tile -> { tiles.add(tile); return terrain(tile, -1, -1); });
        Status.Job job = search(store, world, STRUCTURE, 500, 250);
        check(done(job, 2, new MapFind.Hit(501, 250, true)) && job.total() == 256 && tiles.equals(List.of(ORIGIN, EAST)),
                "a structure 1 block away beats a 5-block hit even though its owning next square starts 12 blocks away");
    }

    private static void acrossCorner(Path root) throws IOException {
        MapStore store = new MapStore(root);
        List<TilePos> tiles = new ArrayList<>();
        var world = game(root, (x, z) -> x == 24 && z == 24 ? List.of(candidate(x, z, TARGET, 398, 392, false))
                : x == 32 && z == 32 ? List.of(candidate(x, z, TARGET, 393, 392, false)) : List.of(),
                tile -> { tiles.add(tile); return terrain(tile, -1, -1); });
        Status.Job job = search(store, world, STRUCTURE, 392, 392);
        check(done(job, 4, new MapFind.Hit(393, 392, true))
                        && tiles.equals(List.of(ORIGIN, EAST, SOUTH, new TilePos(1, 1))),
                "the corner is widened per axis, not by a circular 144-block displacement");
    }

    private static void widenedOrder() {
        MapFind search = new MapFind(STRUCTURE, 500, 250);
        search.written(EAST, List.of(Prediction.of(candidate(54, 15, TARGET, 875, 250, false), false, false, false)));
        var straight = new TilePos(2, 0);
        var diagonal = new TilePos(-1, -1);
        check(MapFind.squareDistance(straight, 500, 250, 0) < MapFind.squareDistance(diagonal, 500, 250, 0)
                        && MapFind.squareDistance(straight, 500, 250, 144) > 375L * 375
                        && search.new LookAhead(List.of(straight, diagonal)).canImprove(0),
                "the next unwidened square can be too far even though a later widened square can improve the hit");
    }

    private static void wider(Path root) throws IOException {
        MapStore store = seeded(root);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(candidate(19, 15, TARGET, 310, 250, false), false, false, false)));
        var displaced = candidate(-1, 15, OTHER, 219, 250, false);
        var empty = new Candidate(-1, 15, OTHER, displaced.layout(), false, false, 0);
        Prediction row = Prediction.of(empty, false, false, false);
        store.write(new TilePos(-1, 0), new BitSet(), List.of(row));
        var observed = new MapFind(STRUCTURE, 300, 250);
        observed.read(store, ORIGIN);
        observed.written(new TilePos(-1, 0), List.of(row));
        check(observed.new LookAhead(List.of(EAST)).canImprove(0), "a newly written empty row still widens the working bound");
        List<TilePos> tiles = new ArrayList<>();
        var world = game(root, (x, z) -> x == 32 && z == 15 ? List.of(candidate(x, z, TARGET, 301, 250, false)) : List.of(),
                tile -> { tiles.add(tile); return terrain(tile, -1, -1); });
        Status.Job job = search(store, world, STRUCTURE, 300, 250);
        check(done(job, 1, new MapFind.Hit(301, 250, true)) && tiles.equals(List.of(EAST)),
                "an empty row read from disk widens by its observed 220-block displacement before prediction starts");
    }

    private static void sure(Path root) throws IOException {
        MapStore store = seeded(root);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(candidate(31, 15, TARGET, 500, 250, true), false, false, false)));
        var world = game(root, (x, z) -> x == 32 && z == 15 ? List.of(candidate(x, z, TARGET, 520, 250, false)) : List.of(),
                tile -> terrain(tile, -1, -1));
        check(done(search(store, world, STRUCTURE, 500, 250), 0, new MapFind.Hit(500, 250, false)),
                "without sure a possible result counts but is not labelled sure");
        var query = new MapFind.Query(MapFind.Kind.STRUCTURE, TARGET, true);
        check(done(search(store, world, query, 500, 250), 1, new MapFind.Hit(520, 250, true)),
                "a sure search passes a nearer possible row without treating it as a match");
    }

    private static void rejudged(Path root) throws IOException {
        MapStore store = seeded(root);
        Candidate close = candidate(31, 15, TARGET, 505, 250, false);
        Candidate far = candidate(30, 15, TARGET, 480, 250, false);
        far = new Candidate(far.chunkX(), far.chunkZ(), far.structure(), far.layout(), false, true, far.blocks());
        var decided = new BitSet();
        decided.set(TilePos.slot(30, 15));
        store.write(ORIGIN, decided, List.of(Prediction.of(far, false, false, false),
                Prediction.of(close, false, false, false)));
        var meeting = new BoundingBox(505, 60, 249, 522, 60, 251);
        var other = new Candidate(32, 15, OTHER, new Layout(meeting, meeting, 1, 2), false, false, 1);
        var world = game(root, new Overlapless(Set.of(), "none"),
                (x, z) -> x == 32 && z == 15 ? List.of(other) : List.of(), tile -> terrain(tile, -1, -1));
        var query = new MapFind.Query(MapFind.Kind.STRUCTURE, TARGET, true);
        check(done(search(store, world, query, 500, 250), 1, new MapFind.Hit(480, 250, true)),
                "a rejudged tile replaces a now-possible hit with the next sure pin already in its rows");
    }

    private static void rejectedCoverage(Path root) throws IOException {
        MapStore store = seeded(root);
        Overlapless rule = new Overlapless(Set.of(), "none");
        var atlas = new Atlas(store, rule, 1, store.tiles(MapLayer.STRUCTURES));
        var pin = candidate(31, 15, TARGET, 505, 250, false);
        atlas.add(ORIGIN, new TileLand(new BitSet(), List.of(pin)), 0, null);
        atlas.add(EAST, TileLand.EMPTY, 0, null);
        store.publish(new Status("stamp", 1, null, Map.of()));
        var original = new MapFind(STRUCTURE, 505, 250);
        check(original.read(store, ORIGIN) && new MapFind.Hit(505, 250, true).equals(original.progress().found()),
                "the valid east square makes the pin at spawn sure");
        Files.writeString(root.resolve("tiles").resolve(EAST.file()), "not a square\n");

        var world = unopened(rule, "zero-distance possible hit does not need the saved scanner or a predictor");
        Status.Job job = search(store, world, STRUCTURE, 505, 250);
        var written = new MapFind(STRUCTURE, 505, 250);
        check(done(job, 0, new MapFind.Hit(505, 250, false)) && job.total() == 0
                        && !Files.exists(root.resolve("tiles").resolve(EAST.file())) && written.read(store, ORIGIN)
                        && job.find().equals(written.progress()),
                "losing the east square removes coverage and downgrades the zero-distance hit before stopping");
    }

    private static void repaired(Path root, boolean fail) throws IOException {
        MapStore store = seeded(root);
        var target = candidate(31, 15, TARGET, 505, 250, false);
        var meeting = new BoundingBox(505, 60, 249, 522, 60, 251);
        var other = new Candidate(32, 15, OTHER, new Layout(meeting, meeting, 1, 2), false, false, 1);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(target, false, false, false)));
        store.write(EAST, new BitSet(), List.of(Prediction.of(other, false, false, false)));
        var sure = new MapFind.Query(MapFind.Kind.STRUCTURE, TARGET, true);
        String state = fail ? Status.FAILED : Status.RUNNING;
        var old = new Status.Job(7, state, 0, 0, 1, 0, 2, 1, fail ? "search failed" : null,
                new MapFind.Progress(sure, new MapFind.Hit(505, 250, true)), REQUEST);
        if (fail) {
            Path partial = Files.createDirectories(root.resolve("tiles").resolve(EAST.file() + ".partial"));
            Files.writeString(partial.resolve("keeps-directory-nonempty"), "");
        }
        store.publish(new Status("stamp", 1, old, Map.of()));
        var world = game(root, new Overlapless(Set.of(), "none"), (x, z) -> List.of(), tile -> terrain(tile, -1, -1));
        MapJob.settle(() -> world, store, new RegionStamps()).run();
        var actual = new MapFind(STRUCTURE, 505, 250);
        actual.read(store, ORIGIN);
        Status.Job ended = store.status().job();
        check(new MapFind.Hit(505, 250, false).equals(actual.progress().found()) && ended.id() == 7
                        && REQUEST.equals(ended.requestID())
                        && ended.state().equals(fail ? Status.FAILED : Status.STOPPED) && ended.find().found() == null,
                "restart repair drops the stale sure hit, even if a later tile rewrite fails");
        check(Objects.equals(ended.error(), old.error()),
                "a later repair failure does not replace the original search failure");
    }

    private static void biome(Path root) throws IOException {
        MapStore store = new MapStore(root);
        var world = game(root, (x, z) -> List.of(), tile -> terrain(tile, 125, 62));
        check(done(search(store, world, BIOME, 500, 250), 1, new MapFind.Hit(502, 250, true)),
                "a biome hit uses the actual terrain cell's centre and no structure margin");
        check(done(search(store, world, BIOME, 500, 250), 0, new MapFind.Hit(502, 250, true)),
                "a later biome search reads the written terrain without predicting again");
    }

    private static void biomeCorruptSquare(Path root) throws IOException {
        MapStore store = seeded(root);
        var misplaced = candidate(32, 15, TARGET, 250, 250, false);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(misplaced, false, false, false)));
        store.writeTerrain(terrain(ORIGIN, 62, 62));
        var world = game(root, (x, z) -> List.of(), tile -> terrain(tile, 63, 62));
        var file = new MapFind(BIOME, 250, 250);
        check(!file.read(store, ORIGIN) && file.progress().found() == null,
                "intact terrain cannot answer for an invalid structures square");
        Status.Job job = search(store, world, BIOME, 250, 250);
        check(done(job, 1, new MapFind.Hit(254, 250, true)) && file.read(store, ORIGIN)
                        && job.find().equals(file.progress()),
                "a biome search replaces the invalid square and uses its new terrain instead of the old cell at spawn");
    }

    private static void biomeMissingTerrain(Path root) throws IOException {
        MapStore store = seeded(root);
        store.write(ORIGIN, new BitSet(), List.of());
        store.write(EAST, new BitSet(), List.of());
        store.writeTerrain(terrain(EAST, 0, 62));
        var world = unopened(null, "missing terrain cannot make a valid structures square eligible for prediction");
        Status.Job job = search(store, world, BIOME, 500, 250);
        check(done(job, 0, new MapFind.Hit(514, 250, true)) && job.total() == 0
                        && Files.exists(root.resolve("tiles").resolve(ORIGIN.file()))
                        && !Files.exists(root.resolve("terrain").resolve(ORIGIN.file())),
                "valid structures remain mapped with no terrain and supply no biome hit");
    }

    private static void exhausted(Path root) throws IOException {
        MapStore store = new MapStore(root);
        var world = game(root, (x, z) -> List.of(), tile -> terrain(tile, -1, -1));
        Status.Job job = search(store, world, STRUCTURE, 0, 0);
        check(done(job, 256, null) && job.total() == 256 && store.tiles(MapLayer.STRUCTURES).size() == 256,
                "an unsuccessful search reaches, but cannot exceed, the 256 planned tiles");
        check(MapFind.plan(0, 0, store.tiles(MapLayer.STRUCTURES)).stream()
                        .noneMatch(new HashSet<>(MapFind.plan(0, 0, Set.of()))::contains),
                "asking again starts beyond the squares already mapped");
    }

    private static void interrupted(Path root, boolean fail) throws IOException {
        Files.createDirectories(root);
        MapJob[] running = new MapJob[1];
        List<TilePos> active = new ArrayList<>();
        MapStore store = new MapStore(root, (file, text) -> {
            Files.writeString(file, text);
            Status.Job job = Status.parse(text).job();
            if (job.active() != null) active.add(job.active());
            if (!fail && job.state().equals(Status.RUNNING) && job.done() == 1 && job.active() == null) running[0].stop();
        });
        var world = game(root, (x, z) -> x == 31 && z == 15 ? List.of(candidate(x, z, TARGET, 505, 250, false)) : List.of(),
                tile -> {
                    if (fail && tile.equals(EAST)) throw new IllegalStateException("sample failed");
                    return terrain(tile, -1, -1);
                });
        running[0] = MapJob.find(() -> world, store, new RegionStamps(), STRUCTURE, 500, 250, REQUEST);
        running[0].run();
        Status.Job job = store.status().job();
        check(job.state().equals(fail ? Status.FAILED : Status.STOPPED) && job.done() == 1 && REQUEST.equals(job.requestID())
                        && job.active() == null && active.equals(fail ? List.of(ORIGIN, EAST) : List.of(ORIGIN))
                        && job.find().found().equals(new MapFind.Hit(505, 250, true))
                        && store.tiles(MapLayer.STRUCTURES).equals(Set.of(ORIGIN)),
                "stopping or failing keeps the nearest written hit, clears active, and does not publish a partial square");
    }

    private static void failedPrologue(Path root) throws IOException {
        MapStore store = seeded(root);
        var previous = new Status.Job(5, Status.DONE, 0, 0, 0, 0, 1, null);
        store.publish(new Status("stamp", 0, previous, Map.of()));
        MapJob.find(() -> {
            throw new IllegalStateException("world setup failed");
        }, store, new RegionStamps(), STRUCTURE, 500, 250, REQUEST).run();
        Status status = store.status();
        Status.Job failed = status.job();
        check("stamp".equals(status.stamp()) && failed.id() == 6 && failed.state().equals(Status.FAILED)
                        && failed.done() == 0 && STRUCTURE.equals(failed.find().query()) && REQUEST.equals(failed.requestID())
                        && failed.error().contains("world setup failed"),
                "a prologue failure belongs to the accepted search and keeps the persisted stamp");
    }

    private static void failedWorldSwitchDiscard(Path root) throws IOException {
        MapStore store = seeded(root);
        var oldHit = candidate(32, 15, TARGET, 520, 250, false);
        store.write(EAST, new BitSet(), List.of(Prediction.of(oldHit, false, false, false)));
        store.publish(new Status("old-stamp", 0, new Status.Job(1, Status.DONE, 1, 0, 1, 0, 1, null), Map.of()));
        // A non-empty directory at 0.0.tsv (hash 0) makes discard fail before removing the old hit at 1.0.tsv.
        Path blocker = Files.createDirectories(root.resolve("tiles").resolve(ORIGIN.file()));
        Files.writeString(blocker.resolve("keeps-directory-nonempty"), "");

        MapJob.World next = new MapJob.World("new-stamp", null,
                stop -> new MapJob.TileWork(tile -> TileLand.EMPTY, root.resolve("region"),
                        (x, z) -> List.of(), tile -> terrain(tile, -1, -1)));
        Status.Job failed = search(store, next, STRUCTURE, 520, 250);
        check(failed.state().equals(Status.FAILED) && "old-stamp".equals(store.status().stamp())
                        && Files.exists(root.resolve("tiles").resolve(EAST.file())),
                "a failed world-switch discard keeps the last trusted stamp instead of certifying old tiles");

        Witnesses.deleteTree(blocker);
        Status.Job retried = search(store, next, STRUCTURE, 520, 250);
        check(retried.state().equals(Status.DONE) && "new-stamp".equals(store.status().stamp())
                        && retried.find().found() == null,
                "retrying after a failed world-switch discard clears the old world's tiles and does not trust them");

        // Same invariant when status.json is absent over leftover tiles: never certify them under the new stamp.
        Path fresh = root.resolve("no-status");
        MapStore freshStore = new MapStore(fresh);
        freshStore.write(EAST, new BitSet(), List.of(Prediction.of(oldHit, false, false, false)));
        Path freshBlocker = Files.createDirectories(fresh.resolve("tiles").resolve(ORIGIN.file()));
        Files.writeString(freshBlocker.resolve("keeps-directory-nonempty"), "");
        MapJob.World freshWorld = new MapJob.World("new-stamp", null,
                stop -> new MapJob.TileWork(tile -> TileLand.EMPTY, fresh.resolve("region"),
                        (x, z) -> List.of(), tile -> terrain(tile, -1, -1)));
        MapJob.find(() -> freshWorld, freshStore, new RegionStamps(), STRUCTURE, 520, 250, null).run();
        check(freshStore.status() == null && Files.exists(fresh.resolve("tiles").resolve(EAST.file())),
                "a failed initial discard without status never certifies leftover tiles");
        Witnesses.deleteTree(freshBlocker);
        Status.Job freshRetried = search(freshStore, freshWorld, STRUCTURE, 520, 250);
        check(freshRetried.state().equals(Status.DONE) && "new-stamp".equals(freshStore.status().stamp())
                        && freshRetried.find().found() == null,
                "retrying after a failed initial discard clears leftover tiles and produces a clean result");
    }

    private static void standaloneStartupLeftovers(Path root) throws IOException {
        // Startup settle remembers the world and writes names.json and status.json without creating tiles.
        Path leftovers = root.resolve("leftovers");
        var world = new MapJob.World("new-stamp", null,
                stop -> new MapJob.TileWork(tile -> TileLand.EMPTY, leftovers.resolve("region"),
                        (x, z) -> List.of(), tile -> terrain(tile, -1, -1)));
        var origin = new Status.Spawn(520, 250);
        MapStore store = new MapStore(leftovers);
        var jobs = new MapJobs(store);
        try {
            jobs.settle(world, () -> new MapNames(List.of(TARGET), List.of()));
            until(() -> jobs.find(spawn -> world, STRUCTURE, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the startup settle");
            check(store.status() != null && "new-stamp".equals(store.status().stamp())
                            && store.readNamesBytes() != null && store.tiles(MapLayer.STRUCTURES).isEmpty(),
                    "startup settle writes names.json and status.json with no tiles");
            Files.delete(leftovers.resolve("status.json"));
            check(jobs.find(spawn -> { throw new IllegalStateException("world setup failed"); },
                    STRUCTURE, () -> origin, null) == MapJobs.FindOutcome.STARTED,
                    "first search is admitted after startup settle");
            until(() -> jobs.find(spawn -> world, STRUCTURE, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the search whose world setup fails without status");
            Status emptyFailed = store.status();
            check(emptyFailed != null && "new-stamp".equals(emptyFailed.stamp())
                            && emptyFailed.job().state().equals(Status.FAILED)
                            && emptyFailed.job().error().contains("world setup failed"),
                    "a first-job failure with no tiles uses the startup-remembered stamp");

            // Now remove status.json and plant leftover tiles and a discard blocker while the world stays remembered.
            Files.delete(leftovers.resolve("status.json"));
            var oldHit = candidate(32, 15, TARGET, 520, 250, false);
            store.write(EAST, new BitSet(), List.of(Prediction.of(oldHit, false, false, false)));
            Path blocker = Files.createDirectories(leftovers.resolve("tiles").resolve(ORIGIN.file()));
            Files.writeString(blocker.resolve("keeps-directory-nonempty"), "");

            // F1 (world setup fails) with leftovers and no status must NOT certify leftovers under the remembered stamp.
            CountDownLatch f1Ran = new CountDownLatch(1);
            until(() -> jobs.find(spawn -> { f1Ran.countDown(); throw new IllegalStateException("world setup failed"); },
                    STRUCTURE, () -> origin, null) != MapJobs.FindOutcome.RUNNING,
                    "before the search whose world setup fails over leftovers");
            await(f1Ran);
            // F2 (discard fails) with leftovers and no status must NOT certify leftovers under the remembered stamp.
            CountDownLatch f2Started = new CountDownLatch(1);
            until(() -> jobs.find(spawn -> { f2Started.countDown(); return world; },
                    STRUCTURE, () -> origin, null) != MapJobs.FindOutcome.RUNNING,
                    "before the search whose discard fails over leftovers");
            await(f2Started);
            until(() -> jobs.find(spawn -> world, STRUCTURE, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the search whose discard fails over leftovers");
            check(store.status() == null && Files.exists(leftovers.resolve("tiles").resolve(EAST.file())),
                    "startup's cached stamp never certifies leftover tiles when status is absent");

            Witnesses.deleteTree(blocker);
            check(jobs.find(spawn -> world, STRUCTURE, () -> origin, null) == MapJobs.FindOutcome.STARTED,
                    "retrying after clearing the blocker is admitted");
            until(() -> jobs.find(spawn -> world, STRUCTURE, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the retried search");
            Status retried = store.status();
            check("new-stamp".equals(retried.stamp()) && retried.job().state().equals(Status.DONE)
                            && retried.job().find().found() == null,
                    "retrying after a failed leftover discard wipes the old tile and finishes cleanly");
        } finally {
            jobs.shutdown();
        }
    }

    private static void worldSwitchClearsOldFindHit(Path root) throws IOException {
        MapStore store = seeded(root);
        var oldHit = candidate(31, 15, TARGET, 505, 250, false);
        store.write(ORIGIN, new BitSet(), List.of(Prediction.of(oldHit, false, false, false)));
        var sure = new MapFind.Query(MapFind.Kind.STRUCTURE, TARGET, true);
        var oldJob = new Status.Job(7, Status.FAILED, 0, 0, 0, 0, 1, 1, "old search failed",
                new MapFind.Progress(sure, new MapFind.Hit(505, 250, true)), null);
        store.publish(new Status("old-stamp", 0, oldJob, Map.of()));
        // Discard deletes tiles/0.0.tsv first, then fails deleting the overlay directory terrain/0.0.tsv.
        Path overlayBlocker = Files.createDirectories(root.resolve("terrain").resolve(ORIGIN.file()));
        Files.writeString(overlayBlocker.resolve("keeps-directory-nonempty"), "");

        MapJob.World next = new MapJob.World("new-stamp", null,
                stop -> new MapJob.TileWork(tile -> TileLand.EMPTY, root.resolve("region"),
                        (x, z) -> List.of(), tile -> terrain(tile, -1, -1)));
        MapJob.settle(() -> next, store, new RegionStamps()).run();
        Status afterFail = store.status();
        check(!Files.exists(root.resolve("tiles").resolve(ORIGIN.file()))
                        && "old-stamp".equals(afterFail.stamp())
                        && afterFail.job().state().equals(Status.FAILED)
                        && "old search failed".equals(afterFail.job().error())
                        && afterFail.job().find().found() == null,
                "a world switch clears an old failed find hit before discard deletes its structure tile");

        Witnesses.deleteTree(overlayBlocker);
        MapJob.settle(() -> next, store, new RegionStamps()).run();
        Status recovered = store.status();
        check("new-stamp".equals(recovered.stamp()) && recovered.job() == null,
                "retrying settle after clearing the overlay blocker completes the world switch");
    }

    private static void failedNeighbour(Path root, Overlapless rule) throws IOException {
        MapStore store = seeded(root);
        var neighbour = candidate(32, 15, OTHER, 520, 250, false);
        store.write(EAST, new BitSet(), List.of(Prediction.of(neighbour, false, true, false)));
        Path partial = Files.createDirectories(root.resolve("tiles").resolve(EAST.file() + ".partial"));
        Files.writeString(partial.resolve("keeps-directory-nonempty"), "");
        var world = game(root, rule,
                (x, z) -> x == 31 && z == 15 ? List.of(candidate(x, z, TARGET, 505, 250, false)) : List.of(),
                tile -> terrain(tile, -1, -1));
        Status.Job job = search(store, world, STRUCTURE, 500, 250);
        if (rule == null) {
            check(done(job, 1, new MapFind.Hit(505, 250, true)),
                    "without Overlapless, a blocked neighbour write cannot prevent a new hit");
            return;
        }
        check(job.state().equals(Status.FAILED) && job.done() == 1 && store.structureCount == 2
                        && job.error().contains(EAST.file() + ".partial")
                        && new MapFind.Hit(505, 250, true).equals(job.find().found()),
                "the new tile and hit count even if rewriting an already mapped neighbour then fails");
    }

    private static void refusals(Path root) throws IOException {
        CountDownLatch preparing = new CountDownLatch(1), unblock = new CountDownLatch(1);
        AtomicInteger statusWrites = new AtomicInteger(), spawnReads = new AtomicInteger();
        MapStore inventory = new MapStore(root, (file, text) -> {
            statusWrites.incrementAndGet();
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        var jobs = new MapJobs(inventory);
        var source = game(root, (x, z) -> List.of(), tile -> terrain(tile, -1, -1));
        var initial = new Status.Spawn(-13, 20);
        var moved = new Status.Spawn(768, 768);
        var world = new MapJob.World(source.stamp(), source.rule(), source.source(), source.modName(), initial);
        var expectedNames = new MapNames(List.of(TARGET), List.of(TARGET));
        var unknown = new MapFind.Query(MapFind.Kind.STRUCTURE, OTHER, false);
        String runningID = "0000000000000005";
        try {
            jobs.settle(world, () -> expectedNames);
            until(() -> jobs.find(spawn -> world, unknown, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the startup settle");
            Status startup = inventory.status();
            check(initial.equals(startup.spawn()) && startup.job() == null && !startup.json().contains("\"players\"")
                            && java.util.Arrays.equals(expectedNames.document().bytes(), inventory.readNamesBytes()),
                    "settling an empty map writes names.json and records overworld spawn without live positions");

            int before = statusWrites.get();
            check(jobs.find(spawn -> world, STRUCTURE, () -> null, "0000000000000001") == MapJobs.FindOutcome.NO_SPAWN,
                    "a search needs spawn");
            refusal(inventory, startup, "0000000000000001", "The map does not know the overworld spawn yet.");
            check(jobs.find(spawn -> world, unknown, () -> initial, "0000000000000002") == MapJobs.FindOutcome.UNKNOWN,
                    "an unavailable registry name is refused");
            refusal(inventory, startup, "0000000000000002", "The overworld cannot hold that structure: " + OTHER + ".");
            inventory.structureCount = MapJobs.MOST_STORED_TILES;
            check(jobs.find(spawn -> world, STRUCTURE, () -> initial, "0000000000000004") == MapJobs.FindOutcome.FULL,
                    "admission uses the worker's full count without listing a directory");
            refusal(inventory, startup, "0000000000000004", "The map is full.");
            check(statusWrites.get() == before + 3, "each correlated refusal immediately writes status.json");
            check(jobs.find(spawn -> world, unknown, () -> initial, null) == MapJobs.FindOutcome.UNKNOWN
                            && statusWrites.get() == before + 3,
                    "a manual refusal does not rewrite status");
            refusal(inventory, startup, "0000000000000004", "The map is full.");

            inventory.structureCount = 0;
            check(jobs.find(spawn -> {
                preparing.countDown();
                await(unblock);
                return new MapJob.World(world.stamp(), world.rule(), world.source(), world.modName(), spawn);
            }, STRUCTURE, () -> {
                spawnReads.incrementAndGet();
                return moved;
            }, REQUEST) == MapJobs.FindOutcome.STARTED, "the correlated search starts");
            await(preparing);
            Status running = inventory.status();
            check(REQUEST.equals(running.job().requestID()) && running.lastCommand() == null,
                    "the first running search status echoes its request ID and clears the old refusal");
            int active = statusWrites.get();
            check(jobs.find(spawn -> world, STRUCTURE, () -> initial, runningID) == MapJobs.FindOutcome.RUNNING,
                    "a second search cannot start while the first owns the map");
            refusal(inventory, running, runningID, "A map job is already running.");
            check(statusWrites.get() == active + 1 && jobs.stop(), "RUNNING writes status and stop reaches the search");
        } finally {
            unblock.countDown();
            jobs.shutdown();
        }
        Status stopped = inventory.status();
        check(stopped.job().state().equals(Status.STOPPED) && stopped.job().total() == 0
                        && stopped.job().x1() == 1 && stopped.job().z1() == 1 && REQUEST.equals(stopped.job().requestID())
                        && stopped.job().active() == null && moved.equals(stopped.spawn()) && spawnReads.get() == 1,
                "the search captures shared spawn once for its origin and publishes it with the settled job");
        refusal(inventory, stopped, runningID, "A map job is already running.");
    }

    private static void refusalBeforeFirstStatus(Path root) throws IOException {
        CountDownLatch started = new CountDownLatch(1), unblock = new CountDownLatch(1);
        var source = game(root, (x, z) -> List.of(), tile -> terrain(tile, -1, -1));
        var spawn = new Status.Spawn(-31, 42);
        var world = new MapJob.World(source.stamp(), source.rule(), source.source(), source.modName(), spawn);
        MapStore store = new MapStore(root);
        var jobs = new MapJobs(store);
        try {
            jobs.settle(world, () -> {
                started.countDown();
                await(unblock);
                return new MapNames(List.of(TARGET), List.of());
            });
            await(started);
            check(!store.hasStatus(), "an untouched map starts without status.json until startup writes it");
            check(jobs.find(origin -> world, STRUCTURE, () -> spawn, REQUEST) == MapJobs.FindOutcome.RUNNING,
                    "startup has not yet released command admission");
            refusal(store, new Status(world.stamp(), 0, null, Map.of(), spawn, null),
                    REQUEST, "A map job is already running.");
            check(store.tiles(MapLayer.STRUCTURES).isEmpty(), "a refusal never generates map tiles");
        } finally {
            unblock.countDown();
            jobs.shutdown();
        }
        refusal(store, new Status(world.stamp(), 0, null, Map.of(), spawn, null),
                REQUEST, "A map job is already running.");
        check(store.readNamesBytes() != null, "completing startup writes names.json while keeping the early refusal");
    }

    private static void refusal(MapStore store, Status previous, String id, String reason) throws IOException {
        check(previous.withLastCommand(new Status.CommandResult(id, "rejected", reason)).equals(store.status()),
                "the refusal is persisted without altering any other status field: " + reason);
    }

    private static MapStore seeded(Path root) throws IOException {
        MapStore store = new MapStore(root);
        store.publish(new Status("stamp", 0, null, Map.of()));
        return store;
    }

    private static Status.Job search(MapStore store, MapJob.World world, MapFind.Query query, int x, int z) throws IOException {
        MapJob.find(() -> world, store, new RegionStamps(), query, x, z, null).run();
        return store.status().job();
    }

    private static boolean done(Status.Job job, int count, MapFind.Hit hit) {
        return job.state().equals(Status.DONE) && job.done() == count && Objects.equals(job.find().found(), hit);
    }

    private static MapJob.World unopened(Overlapless rule, String reason) {
        return new MapJob.World("stamp", rule, stop -> { throw new AssertionError(reason); });
    }

    private static MapJob.World game(Path root, BiFunction<Integer, Integer, List<Candidate>> rows, MapJob.PredictTerrain terrain) {
        return game(root, null, rows, terrain);
    }

    private static MapJob.World game(Path root, Overlapless rule, BiFunction<Integer, Integer, List<Candidate>> rows,
                                     MapJob.PredictTerrain terrain) {
        return new MapJob.World("stamp", rule, stop -> new MapJob.TileWork(tile -> {
            throw new AssertionError("there is no saved region to scan");
        }, root.resolve("regions"), rows::apply, terrain));
    }

    private static Candidate candidate(int chunkX, int chunkZ, String name, int x, int z, boolean tied) {
        var footprint = new BoundingBox(chunkX * 16, 60, chunkZ * 16, chunkX * 16 + 15, 60, chunkZ * 16 + 15);
        var box = new BoundingBox(x, 60, z, x, 60, z);
        return new Candidate(chunkX, chunkZ, name, new Layout(footprint, box, 1, 1), tied, false, 1);
    }

    private static TerrainTile terrain(TilePos tile, int x, int z) {
        int size = TerrainSampler.SIZE, heights = TerrainSampler.HEIGHT_SIZE;
        short[] cells = new short[size * size];
        if (x >= 0) cells[z * size + x] = 1;
        var palette = List.of(new BiomeColours.Entry(OTHER, 0, 0), new BiomeColours.Entry(TARGET, 0, 0));
        return new TerrainTile(tile.x(), tile.z(), 63, -64, new short[heights * heights], cells, palette);
    }
}
