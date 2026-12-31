package contour.map;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Path;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

/**
 * Layout and judgement run on one map thread at a time; chunk reads use the game's storage worker.
 * Region stamps carry across jobs, not server starts.
 */
public final class MapJobs {
    /** The map's folder, in the server's own. */
    public static final String FOLDER = ".porterbayou-map";
    public static final String THREAD = "contour-map";
    /** The most one job is asked for: a few minutes of one core. */
    static final int MOST_TILES = 256;
    /** The per-layer limit; terrain and structures occupy the same squares after reconciliation. */
    static final int MOST_STORED_TILES = 4_096;
    /** Time allowed for a job to notice the stop and finish its current work. */
    private static final long STOP_WAIT_MILLIS = 10_000;
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String ALREADY_RUNNING = "A map job is already running.";

    private final MapStore store;
    // Guarded by this; the map worker does not hold the store's status lock when it enters this monitor.
    private boolean closing;
    private RegionStamps regionsSeen = new RegionStamps();
    private MapJob job;
    private Thread thread;
    private MapNames names;
    private Set<TilePos> inventory;

    public MapJobs() { this(FMLPaths.GAMEDIR.get().resolve(FOLDER)); }

    MapJobs(Path root) { this(new MapStore(root)); }

    MapJobs(MapStore store) {
        this.store = store;
        inventory = readInventory();
    }

    private Set<TilePos> readInventory() {
        try {
            return Set.copyOf(store.tiles(MapLayer.STRUCTURES));
        } catch (IOException | DirectoryIteratorException failure) {
            LOGGER.warn("Could not refresh map admission inventory", failure);
            return null;
        }
    }

    private boolean idle() { return thread == null; }

    private void begin(MapJob job, Supplier<MapNames> catalog) {
        this.job = job;
        thread = Thread.ofPlatform().daemon().name(THREAD).start(() -> {
            try {
                if (catalog != null) buildNames(catalog);
                if (job != null) job.run();
            } finally {
                Set<TilePos> current = readInventory();
                synchronized (this) {
                    inventory = current;
                    thread = null;
                    this.job = null;
                }
            }
        });
    }

    private void buildNames(Supplier<MapNames> catalog) {
        try {
            MapNames found = catalog.get();
            store.writeNames(found.document().bytes());
            synchronized (this) { names = found; }
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            LOGGER.error("The overworld's search names could not be listed", unavailable);
        }
    }

    /** Read shared spawn on the server thread, without recording players or polling world state. */
    private static Status.Spawn spawn(ServerLevel overworld) {
        BlockPos pos = overworld.getSharedSpawnPos();
        return pos == null ? null : new Status.Spawn(pos.getX(), pos.getZ());
    }

    enum Outcome { STARTED, RUNNING, FULL }

    record Generation(Outcome outcome, int onDisk) {
        String failure() {
            return switch (outcome) {
                case RUNNING -> ALREADY_RUNNING;
                case FULL -> "The map holds " + onDisk + " tiles. It can hold at most "
                        + MOST_STORED_TILES + ", and the new area would not fit.";
                case STARTED -> null;
            };
        }
    }

    /** Starts a job for the tiles from x1, z1 to x2, z2 inclusive, if they fit and no job is running. */
    Generation generate(MinecraftServer server, int x1, int z1, int x2, int z2, String requestID) throws IOException {
        ServerLevel overworld = server.overworld();
        Status.Spawn spawn = spawn(overworld);
        return generate(() -> MapJob.game(overworld, spawn), x1, z1, x2, z2, requestID);
    }

    synchronized Generation generate(Supplier<MapJob.World> world, int x1, int z1, int x2, int z2, String requestID)
            throws IOException {
        if (closing || !idle()) return rejectGeneration(requestID, Outcome.RUNNING, 0);
        if (inventory == null) inventory = readInventory();
        if (inventory == null) throw new IOException("map inventory unavailable");
        if (!fits(inventory, x1, z1, x2, z2)) return rejectGeneration(requestID, Outcome.FULL, inventory.size());
        store.clearCommand();
        begin(MapJob.generate(world, store, regionsSeen, x1, z1, x2, z2, requestID), null);
        return new Generation(Outcome.STARTED, inventory.size());
    }

    static boolean fits(Set<TilePos> tiles, int x1, int z1, int x2, int z2) {
        int total = tiles.size();
        for (int z = z1; z <= z2; z++) {
            for (int x = x1; x <= x2; x++) if (!tiles.contains(new TilePos(x, z))) total++;
        }
        return total <= MOST_STORED_TILES;
    }

    private Generation rejectGeneration(String requestID, Outcome outcome, int onDisk) {
        Generation result = new Generation(outcome, onDisk);
        reject(requestID, result.failure());
        return result;
    }

    enum FindOutcome {
        STARTED, RUNNING, UNKNOWN, FULL, NO_SPAWN;

        String failure(MapFind.Query query) {
            return switch (this) {
                case RUNNING -> ALREADY_RUNNING;
                case UNKNOWN -> "The overworld cannot hold that " + query.kind().wire + ": " + query.name() + ".";
                case FULL -> "The map is full.";
                case NO_SPAWN -> "The map does not know the overworld spawn yet.";
                case STARTED -> null;
            };
        }
    }

    synchronized FindOutcome find(MinecraftServer server, MapFind.Query query, String requestID) {
        ServerLevel overworld = server.overworld();
        if (overworld == null) return rejectFind(requestID, query, FindOutcome.NO_SPAWN);
        return find(origin -> MapJob.game(overworld, origin), query, () -> spawn(overworld), requestID);
    }

    synchronized FindOutcome find(Function<Status.Spawn, MapJob.World> world, MapFind.Query query,
                                  Supplier<Status.Spawn> spawn, String requestID) {
        if (closing || !idle()) return rejectFind(requestID, query, FindOutcome.RUNNING);
        if (names == null || !names.holds(query)) return rejectFind(requestID, query, FindOutcome.UNKNOWN);
        if (store.structureCount >= MOST_STORED_TILES) return rejectFind(requestID, query, FindOutcome.FULL);
        Status.Spawn origin = spawn.get();
        if (origin == null) return rejectFind(requestID, query, FindOutcome.NO_SPAWN);
        store.clearCommand();
        begin(MapJob.find(() -> world.apply(origin), store, regionsSeen, query, origin.x(), origin.z(), requestID), null);
        return FindOutcome.STARTED;
    }

    private FindOutcome rejectFind(String requestID, MapFind.Query query, FindOutcome outcome) {
        reject(requestID, outcome.failure(query));
        return outcome;
    }

    private void reject(String requestID, String reason) {
        if (requestID == null) return;
        try {
            store.reject(new Status.CommandResult(requestID, "rejected", reason));
        } catch (IOException failure) {
            LOGGER.warn("The map command refusal could not be written", failure);
        }
    }

    /** Asks the running job to end. Returns false when none is running. */
    synchronized boolean stop() {
        if (job == null) return false;
        job.stop();
        return true;
    }

    /** Records shared spawn before the first status, including on a published map with no tiles. */
    public void settle(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        try {
            settle(MapJob.game(overworld, spawn(overworld)), () -> MapNames.game(overworld));
        } catch (RuntimeException | LinkageError failure) {
            LOGGER.error("The map's world could not be set up", failure);
        }
    }

    synchronized void settle(MapJob.World world, Supplier<MapNames> catalog) {
        regionsSeen = new RegionStamps();
        names = null;
        store.rememberWorld(world.stamp(), world.spawn());
        begin(MapJob.settle(() -> world, store, regionsSeen), catalog);
    }

    /** Stops the running map job before the server exits. */
    public void shutdown() {
        Thread running;
        synchronized (this) {
            if (closing) return;
            closing = true;
            running = thread;
            if (job != null) job.stop();
        }
        try {
            if (running != null) running.join(STOP_WAIT_MILLIS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (running != null && running.isAlive()) LOGGER.warn("The map job did not stop before shutdown");
    }
}
