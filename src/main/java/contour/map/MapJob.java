package contour.map;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.ModList;
import org.slf4j.Logger;
import contour.AreaPredictor;
import contour.PredictionOptions;
import contour.placement.Overlapless;
import contour.terrain.TerrainTile;

/**
 * One run of the map's thread. It discards tiles of another seed or mod set and repairs cut-off work, then
 * refreshes every known tile from chunk storage, never the game's live chunks. Requested tiles not yet on
 * disk are built the same way: read decided chunks from the save and predict only the rest. Terrain is inferred
 * once per tile and written first. Saved surface travels with the saved scan, not with terrain prediction.
 */
final class MapJob implements Runnable {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final Supplier<World> world;
    private final MapStore store;
    private final RegionStamps regionsSeen;
    private final boolean asked;
    private final int x1, z1, x2, z2;
    private final Search search;
    private final String requestID;
    private volatile boolean stopping;

    private record Search(MapFind.Query query, int x, int z) {}

    /** A world whose inventory on disk matches {@code stamp}: only constructed after any stale tiles are gone. */
    private record Prepared(String stamp, World world, Atlas atlas, boolean same, Status.CommandResult lastCommand) {
        Status snapshot(MapStore store, Status.Job job) { return snapshot(store, atlas.reach(), job); }

        Status snapshot(MapStore store, int reach, Status.Job job) {
            return new Status(stamp, reach, job, store.mods().names(), world.spawn(), lastCommand);
        }
    }

    /** Keep world-specific setup separate from the on-disk job lifecycle. */
    record World(String stamp, Overlapless rule, OpenTiles source, Function<String, String> modName, Status.Spawn spawn) {
        World(String stamp, Overlapless rule, OpenTiles source) {
            this(stamp, rule, source, namespace -> null, null);
        }

        World(String stamp, Overlapless rule, OpenTiles source, Function<String, String> modName) {
            this(stamp, rule, source, modName, null);
        }
    }

    @FunctionalInterface
    interface OpenTiles {
        TileWork open(BooleanSupplier stopping) throws IOException;
    }

    @FunctionalInterface
    interface PredictTerrain {
        /** Null if the job stopped before sampling a complete tile. */
        TerrainTile sample(TilePos tile);
    }

    record TileWork(SavedLand save, Path regions, TileLand.ChunkPredictor predict, PredictTerrain terrain) {}

    private MapJob(Supplier<World> world, MapStore store, RegionStamps regionsSeen, boolean asked,
                   int x1, int z1, int x2, int z2, Search search, String requestID) {
        this.world = world;
        this.store = store;
        this.regionsSeen = regionsSeen;
        this.asked = asked;
        this.x1 = x1;
        this.z1 = z1;
        this.x2 = x2;
        this.z2 = z2;
        this.search = search;
        this.requestID = requestID;
    }

    /** Brings the tiles from x1, z1 to x2, z2 inclusive up to date, creating missing tiles. */
    static MapJob generate(Supplier<World> world, MapStore store, RegionStamps regionsSeen,
                           int x1, int z1, int x2, int z2, String requestID) {
        return new MapJob(world, store, regionsSeen, true, x1, z1, x2, z2, null, requestID);
    }

    static MapJob find(Supplier<World> world, MapStore store, RegionStamps regionsSeen, MapFind.Query query,
                       int x, int z, String requestID) {
        return new MapJob(world, store, regionsSeen, true, 0, 0, 0, 0, new Search(query, x, z), requestID);
    }

    /** Only brings the folder in line, as every server start does. */
    static MapJob settle(Supplier<World> world, MapStore store, RegionStamps regionsSeen) {
        return new MapJob(world, store, regionsSeen, false, 0, 0, 0, 0, null, null);
    }

    static World game(ServerLevel level, Status.Spawn spawn) {
        AreaPredictor predictor = new AreaPredictor(level);
        return new World(Stamp.of(level, predictor.rule()), predictor.rule(), stopping -> {
            GameSavedLand save = new GameSavedLand(level, stopping);
            var worker = predictor.worker(PredictionOptions.FULL);
            return new TileWork(save, save.regions(), (x, z) -> {
                if (stopping.getAsBoolean()) throw new CancellationException();
                return worker.candidates(x, z);
            }, tile -> worker.terrain(tile.x(), tile.z(), stopping));
        }, namespace -> ModList.get().getModContainerById(namespace)
                .map(container -> container.getModInfo().getDisplayName()).orElse(null), spawn);
    }

    /** Stop before committing a partial tile, never halfway through neighbour repair. */
    void stop() { stopping = true; }

    @Override
    public void run() {
        if (search != null) runFind();
        else runMap();
    }

    private void runMap() {
        Prepared map = null;
        Status before = null;
        Status.Job job = null;
        try {
            MapStore.StatusFile loaded = store.loadStatus();
            before = loaded.value();
            if (asked) job = new Status.Job(nextID(before), Status.RUNNING, x1, z1, x2, z2, 0, null, requestID);
            World currentWorld = world.get();
            Status.Job prior = before == null ? null : before.job();
            boolean cutOff = interrupted(prior);
            Status.Job checkpoint = cutOff ? prior.withoutFindHit() : prior;
            Status published = before;
            if (checkpoint != prior) {
                // A discard or repair can remove or alter the pin's tile and then fail before finishing.
                published = before.withJob(checkpoint);
                store.publish(published);
            }
            map = prepare(currentWorld, before, null);
            // A startup settle may itself have been cut off, without a job in the status to say so.
            if (!asked || map.same() && cutOff) map.atlas().judgeAll();
            MapFind.Progress interruptedFind = map.same() && cutOff ? prior.find() : null;
            Status.Job last = map.same() ? checkpoint : null;
            if (last != null && last.state().equals(Status.RUNNING)) last = last.with(Status.STOPPED, last.done(), null);
            if (asked) {
                published = map.snapshot(store, job);
                store.publish(published);
            }

            boolean unnotifiedWrites = !asked && map.atlas().writes() > 0;
            List<TilePos> known = map.atlas().tiles();
            TileWork work = asked || !known.isEmpty() ? map.world().source().open(() -> stopping) : null;
            int done = 0;
            boolean refreshStopped = false;
            for (TilePos tile : known) {
                if (stopping) { refreshStopped = true; break; }
                TileLand previous = map.atlas().land(tile);
                if (previous == null) continue;
                int writes = map.atlas().writes();
                if (!update(map, tile, previous, work, null, asked ? job : interruptedFind != null ? checkpoint : last)) {
                    refreshStopped = true;
                    break;
                }
                if (asked && tile.x() >= x1 && tile.x() <= x2 && tile.z() >= z1 && tile.z() <= z2) {
                    job = job.with(Status.RUNNING, ++done, null);
                }
                if (map.atlas().writes() != writes) {
                    Status next = asked || interruptedFind == null ? map.snapshot(store, asked ? job : last) : published;
                    if (!next.equals(published)) {
                        store.publish(next);
                        published = next;
                        unnotifiedWrites = false;
                    } else {
                        unnotifiedWrites = true;
                    }
                }
            }
            if (!asked && interruptedFind != null && interruptedFind.found() != null) {
                last = last.with(last.state(), last.done(), last.error(), revalidate(map, interruptedFind));
            }
            Status refreshed = map.snapshot(store, asked ? job : last);
            // Bump status.json when a refresh rewrote tiles on disk so host-side sync notices immediately.
            if (!refreshed.equals(published) || unnotifiedWrites || loaded.legacy() && published == before) {
                store.publish(refreshed);
            }
            if (!asked) return;

            int alreadyKnown = done, total = (x2 - x1 + 1) * (z2 - z1 + 1);
            long begin = System.nanoTime();
            tiles:
            for (int z = z1; z <= z2; z++) {
                for (int x = x1; x <= x2; x++) {
                    if (stopping) break tiles;
                    TilePos tile = new TilePos(x, z);
                    if (map.atlas().known(tile)) continue;
                    job = job.withActive(tile);
                    store.publish(map.snapshot(store, job));
                    if (!update(map, tile, null, work, null, job)) break tiles;
                    job = job.with(Status.RUNNING, ++done, null);
                    store.publish(map.snapshot(store, job));
                }
            }
            boolean complete = !refreshStopped && done == total;
            job = job.with(complete ? Status.DONE : Status.STOPPED, done, null);
            store.publish(map.snapshot(store, job));
            if (complete) {
                LOGGER.info("Map job {} done: {} tiles built in {} s, {} were already current on disk", job.id(),
                        done - alreadyKnown, String.format("%.1f", (System.nanoTime() - begin) / 1e9), alreadyKnown);
            } else {
                LOGGER.info("Map job {} stopped with {} of {} tiles current on disk", job.id(), done, total);
            }
        } catch (IOException | RuntimeException | Error failure) {
            LOGGER.error("The map job failed", failure);
            try {
                if (job != null) {
                    publishFailure(map, before, job.with(Status.FAILED, job.done(), String.valueOf(failure)));
                } else {
                    Status failed = Status.failed(store.status(), failure);
                    if (failed != null) store.publish(failed);
                }
            } catch (IOException | RuntimeException unwritable) {
                LOGGER.error("The map status could not be written", unwritable);
            }
        }
    }

    private void runFind() {
        MapFind find = new MapFind(search.query, search.x, search.z);
        Status before = null;
        Prepared map = null;
        Status.Job job = findJob(1, List.of(), find.progress());
        boolean verdictsCurrent = true;
        try {
            before = store.status();
            long id = nextID(before);
            job = findJob(id, List.of(), find.progress());
            if (before != null) store.publish(before.withJob(job));
            World currentWorld = world.get();
            map = prepare(currentWorld, before, find);
            if (before == null) store.publish(map.snapshot(store, job));
            if (map.same() && interrupted(before.job())) map.atlas().judgeAll();
            List<TilePos> mapped = map.atlas().tiles();
            if (find.biome()) mapped.sort(Comparator.comparingLong(tile -> MapFind.squareDistance(tile, search.x, search.z, 0)));
            List<TilePos> rejected = null;
            for (TilePos tile : mapped) {
                if (stopping) break;
                if (!find.read(store, tile)) {
                    if (rejected == null) rejected = new ArrayList<>();
                    rejected.add(tile);
                }
            }
            if (rejected != null) {
                verdictsCurrent = false;
                map.atlas().rejectAndRejudge(rejected);
                verdictsCurrent = true;
            }
            List<TilePos> plan = stopping ? List.of() : map.atlas().plan(search.x, search.z);
            MapFind.LookAhead ahead = find.new LookAhead(plan);
            if (!ahead.canImprove(0)) plan = List.of();
            job = findJob(id, plan, find.progress());
            store.publish(map.snapshot(store, job));
            TileWork work = plan.isEmpty() || stopping ? null : map.world().source().open(() -> stopping);
            boolean stopped = stopping;
            for (TilePos tile : plan) {
                if (stopping) { stopped = true; break; }
                if (!ahead.canImprove(find.done())) break;
                job = job.withActive(tile);
                store.publish(map.snapshot(store, job));
                if (!update(map, tile, null, work, find, job)) { stopped = true; break; }
                job = job.with(Status.RUNNING, find.done(), null, find.progress());
                store.publish(map.snapshot(store, job));
            }
            store.publish(map.snapshot(store, job.with(stopped ? Status.STOPPED : Status.DONE, find.done(), null, find.progress())));
        } catch (IOException | RuntimeException | Error failure) {
            LOGGER.error("The map search failed", failure);
            try {
                MapFind.Progress result = verdictsCurrent ? find.progress() : find.progress().withoutHit();
                Status.Job failed = job.with(Status.FAILED, find.done(), String.valueOf(failure), result);
                publishFailure(map, before, failed);
            } catch (IOException | RuntimeException unwritable) {
                LOGGER.error("The map status could not be written", unwritable);
            }
        }
    }

    private void publishFailure(Prepared map, Status before, Status.Job failed) throws IOException {
        if (map != null) store.publish(map.snapshot(store, failed));
        else {
            Status trusted = before != null ? before : store.emptyStatus();
            if (trusted != null) store.publish(trusted.withJob(failed));
        }
    }

    /** Returns a trusted map for {@code currentWorld} only after any stale tiles from another stamp are gone. */
    private Prepared prepare(World currentWorld, Status before, MapFind find) throws IOException {
        String currentStamp = currentWorld.stamp();
        boolean same = before != null && before.stamp().equals(currentStamp);
        if (!same) regionsSeen.clear();
        Set<TilePos> structures = store.prepareTiles(same);
        if (asked && search == null && !MapJobs.fits(structures, x1, z1, x2, z2)) {
            throw new IOException(new MapJobs.Generation(MapJobs.Outcome.FULL, structures.size()).failure());
        }
        Atlas atlas = new Atlas(store, currentWorld.rule(), same ? before.reach() : 0, structures, find);
        store.mods().start(currentStamp, structures, same ? before : null, currentWorld.modName());
        store.rememberWorld(currentStamp, currentWorld.spawn());
        return new Prepared(currentStamp, currentWorld, atlas, same, before == null ? null : before.lastCommand());
    }

    private static boolean interrupted(Status.Job job) {
        return job != null && (job.state().equals(Status.RUNNING) || job.state().equals(Status.FAILED));
    }

    /** Keep the saved pin only if the reconciled files still give it an admissible verdict. */
    private MapFind.Progress revalidate(Prepared map, MapFind.Progress saved) throws IOException {
        MapFind.Hit pin = saved.found();
        MapFind verifier = new MapFind(saved.query(), pin.x(), pin.z());
        for (TilePos tile : map.atlas().tiles()) {
            if (stopping) break;
            verifier.read(store, tile);
        }
        MapFind.Hit found = verifier.progress().found();
        boolean samePin = found != null && found.x() == pin.x() && found.z() == pin.z();
        return samePin ? new MapFind.Progress(saved.query(), found) : saved.withoutHit();
    }

    private Status.Job findJob(long id, List<TilePos> plan, MapFind.Progress find) {
        TilePos first = plan.isEmpty() ? MapFind.origin(search.x, search.z) : plan.getFirst();
        int lowX = first.x(), lowZ = first.z(), highX = lowX, highZ = lowZ;
        for (TilePos tile : plan) {
            lowX = Math.min(lowX, tile.x());
            lowZ = Math.min(lowZ, tile.z());
            highX = Math.max(highX, tile.x());
            highZ = Math.max(highZ, tile.z());
        }
        return new Status.Job(id, Status.RUNNING, lowX, lowZ, highX, highZ, plan.size(), 0, null, find, requestID);
    }

    private static long nextID(Status before) { return (before == null || before.job() == null ? 0 : before.job().id()) + 1; }

    /** False means the tile was abandoned before applying anything from its scan. */
    private boolean update(Prepared map, TilePos tile, TileLand previous, TileWork work, MapFind find, Status.Job current)
            throws IOException {
        RegionStamps.Read read;
        Gatekeepers.Names names;
        try {
            read = regionsSeen.newer(work.regions(), tile, previous != null, work.save());
            names = read == null ? regionsSeen.names(work.regions(), tile, previous, work.save())
                    : Gatekeepers.find(read.saved(), work.regions(), work.save().entities());
        } catch (StorageWait.Stopped stopped) {
            return false;
        }
        if (stopping) return false;
        boolean findBiome = find != null && find.biome();
        TerrainTile terrain = findBiome ? store.terrain(tile) : null;
        if (findBiome ? terrain == null : !store.hasTerrain(tile)) {
            terrain = work.terrain().sample(tile);
            if (terrain == null) return false;
            store.writeTerrain(terrain);
            if (stopping) return false;
        }
        if (read != null) store.writeSurface(tile, read.surface());
        if (names instanceof Gatekeepers.Found found) {
            try {
                map.atlas().reconcile(tile, previous, found.land(), work.predict(),
                        reach -> store.publish(map.snapshot(store, reach, current)), terrain);
            } catch (CancellationException cancelled) {
                if (!stopping) throw cancelled;
                return false;
            }
            regionsSeen.applied(tile, found);
        }
        if (read != null) regionsSeen.applied(tile, read);
        return true;
    }
}
