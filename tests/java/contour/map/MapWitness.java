package contour.map;

import static contour.Witnesses.await;
import static contour.Witnesses.check;
import static contour.Witnesses.until;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import contour.Prediction;
import contour.Witnesses;
import contour.placement.Overlapless;
import contour.placement.Placement;
import contour.structure.Candidate;
import contour.structure.Layout;

/** Witnesses of the map on disk: its names and formats, and that tiles judged as they come end up judged right. */
public final class MapWitness {
    private static final Overlapless RULE = new Overlapless(Set.of("test:exempt"), "none");
    private static final String REQUEST = "0123456789abcdef";

    private MapWitness() {}

    public static void run() {
        tiles();
        files();
        savedFiles();
        status();
        commandGrammar();
        Witnesses.withTempDir("contour-map-witness", scratch -> {
            migrateSpawn(scratch.resolve("spawn"));
            generationCorrelation(scratch.resolve("correlation"));
            commandReplies(scratch.resolve("replies"));
            generationFull(scratch.resolve("full"));
            atlas(scratch);
            reach(scratch.resolve("reach"));
            symlinks(scratch.resolve("links"));
            mods(scratch.resolve("mods"));
            brokenModName(scratch.resolve("broken-mod-name"));
            modLimits();
            FindWitness.run(scratch.resolve("find"));
            refresh(scratch.resolve("refresh"));
            refreshWakesPublisher(scratch.resolve("refresh-wake"));
            failedFirstGenerateStatusWrite(scratch.resolve("failed-first-generate"));
            failedGenerateKeepsItsCount(scratch.resolve("failed-generate-count"));
            regionStamps(scratch.resolve("regions"));
            savedSurface(scratch.resolve("surface"));
            storageWaits();
            stoppedWait(scratch.resolve("stop-new"), true, false);
            stoppedWait(scratch.resolve("stop-refresh"), true, true);
            stoppedWait(scratch.resolve("stop-settle"), false, true);
            TerrainWitness.run(scratch.resolve("terrain"));
            GatekeeperWitness.run(scratch.resolve("gatekeepers"));
        });
    }

    static MapJob.World world(Path root, TileLand.ChunkPredictor predict, MapJob.PredictTerrain terrain) {
        return world(root, tile -> TileLand.EMPTY, predict, terrain, namespace -> null);
    }

    static MapJob.World world(Path root, SavedLand save, TileLand.ChunkPredictor predict,
                              MapJob.PredictTerrain terrain, Function<String, String> modName) {
        return new MapJob.World("ab", null, stop -> new MapJob.TileWork(save, root.resolve("region"), predict, terrain), modName);
    }

    private static void tiles() {
        check(TilePos.ofChunk(-1, 32).equals(new TilePos(-1, 1)), "chunks below zero round down to their tile");
        check(new TilePos(-1, 1).area().toString().equals("-32,32,-1,63"), "a tile is 32 chunks a side");
        check(new TilePos(24, -16).equals(TilePos.ofFile("24.-16.tsv")), "a tile is found by its file's name");
        check(new TilePos(-999999, 0).equals(TilePos.ofFile("-999999.0.tsv"))
                        && new TilePos(0, 999999).equals(TilePos.ofFile("0.999999.tsv")), "canonical tile limits");
        for (String name : new String[] {"-0.1.tsv", "007.1.tsv", "1.2.tsv.partial", "a.b.tsv", "1.tsv", "1.2.3.tsv",
                "1234567.0.tsv", "0.-0.tsv", "0.-01.tsv", "1.+2.tsv", ".1.tsv", "1.-.tsv", "1.٢.tsv",
                "1.2.pbtr", "1.2.pbsf", "1.2.TSV", "1.2.tsv\n"}) {
            check(TilePos.ofFile(name) == null, "not a tile's file: " + name);
        }
    }

    private static Candidate candidate(int chunkX, int chunkZ, String name, int west, int east, int y1, int y2, boolean tied, int blocks) {
        BoundingBox box = new BoundingBox((chunkX - west) * 16, y1, chunkZ * 16, (chunkX + east) * 16 + 15, y2, chunkZ * 16 + 15);
        return new Candidate(chunkX, chunkZ, name, new Layout(box, box, 1, 4_000_000_000L), tied, false, blocks);
    }

    private static Candidate saved(Candidate start) {
        return new Candidate(start.chunkX(), start.chunkZ(), start.structure(), start.layout(), false, true, start.blocks());
    }

    private static TileLand predicted(List<Candidate> candidates) { return new TileLand(new BitSet(), candidates); }

    private static BitSet bits(int... slots) {
        BitSet bits = new BitSet();
        for (int slot : slots) bits.set(slot);
        return bits;
    }

    private static void files() {
        TilePos tile = new TilePos(-1, 0);
        List<Candidate> candidates = List.of(candidate(-3, 4, "test:plain", 1, 2, 60, 70, false, -1),
                candidate(-32, 31, "test:exempt", 0, 0, -64, 319, true, 0));
        String text = TileFile.text(new BitSet(), Placement.judge(candidates, 2, RULE, 2, (x1, z1, x2, z2) -> false));
        check(text.equals("#contour-tile 1\n"
                + "-3\t4\ttest:plain\t-64\t60\t64\t-1\t70\t79\t1\t-64\t60\t64\t-1\t70\t79\t4000000000\tpossible\tedge\t-1\n"
                + "-32\t31\ttest:exempt\t-512\t-64\t496\t-497\t319\t511\t1\t-512\t-64\t496\t-497\t319\t511\t4000000000\tempty\tempty,tie,exempt,edge\t0\n"),
                "a tile's file lists every field in order");
        check(predicted(candidates).equals(TileFile.read(text, tile)), "a tile's file gives its predicted candidates back");
        check(TileLand.EMPTY.equals(TileFile.read("#contour-tile 1\n", tile)), "a tile without starts or decided land is a header alone");
        String row = text.split("\n")[1];
        for (String broken : new String[] {"", "#contour-tile 2\n" + row + "\n", "#contour-tile 1\n" + row,
                "#contour-tile 1\n" + row + "\textra\n", "#contour-tile 1\n" + row.replace("test:plain", "Test Plain") + "\n",
                "#contour-tile 1\n" + row.replace("\tedge\t", "\tnear\t") + "\n",
                "#contour-tile 1\n" + row.replace("-64\t60\t64\t-1\t", "-1\t60\t64\t-64\t") + "\n",
                "#contour-tile 1\n" + row.replace("\t70\t", "\t7x\t") + "\n",
                "#contour-tile 1\n" + row.replaceFirst("-3\t4", "-33\t4") + "\n"}) {
            check(TileFile.read(broken, tile) == null, "not a tile's file: " + broken.replace('\t', ' ').replace('\n', '|'));
        }
    }

    private static void savedFiles() {
        TilePos tile = new TilePos(-1, 0);
        Candidate first = saved(candidate(-31, 0, "test:exempt", 0, 0, 20, 40, false, 9));
        Candidate second = saved(candidate(-29, 0, "test:empty", 0, 0, 20, 40, false, 0));
        Candidate prediction = candidate(-30, 0, "test:guess", 1, 1, 20, 40, false, -1);
        TileLand land = new TileLand(bits(1, 3, 1_023), List.of(first, prediction, second));
        List<Prediction> judged = Placement.judge(land.candidates(), 3, RULE, 2, (x1, z1, x2, z2) -> false);
        check(judged.get(0).state() == Prediction.State.SURE && judged.get(0).reasons().equals("saved"),
                "a saved start is sure at the edge and in a footprint that meets another");
        check(judged.get(1).state() == Prediction.State.POSSIBLE && judged.get(1).reasons().equals("meets,edge"),
                "a predicted start can meet the saved starts around it");
        check(judged.get(2).state() == Prediction.State.EMPTY && judged.get(2).reasons().equals("empty,saved"),
                "an empty saved start is still saved and not judged");
        String text = TileFile.text(land.decided(), judged);
        String header = "#contour-tile 1\n";
        String marker = "#saved 0a" + "00".repeat(126) + "80\n";
        check(text.startsWith(header + marker), "the bitmap follows the header in region slot and low-bit-first order");
        TileLand read = TileFile.read(text, tile);
        check(land.equals(read), "all rows and the bitmap read back, including a decided chunk with no start");
        check(text.equals(TileFile.text(read.decided(), Placement.judge(read.candidates(), 3, RULE, 2,
                (x1, z1, x2, z2) -> false))), "reading and writing a saved tile preserves its bytes");

        String rows = text.substring(header.length() + marker.length());
        String predictedRow = TileFile.row(new StringBuilder(), judged.get(1)).append('\n').toString();
        for (String bad : List.of(text.replace("#saved 0a", "#saved 08"), text.replace("\tsure\tsaved\t", "\tsure\t-\t"),
                text.replace("\tsure\tsaved\t", "\tpossible\tsaved\t"),
                text.replace("\tempty\tempty,saved\t", "\tempty\tsaved,empty\t"),
                text.replace("\tmeets,edge\t", "\tedge,meets\t"),
                header + "#saved 0a\n" + rows, header + marker.replace("0a", "0A") + rows,
                header + "#saved " + "00".repeat(128) + "\n" + rows,
                header + predictedRow + marker, header + marker + marker + rows)) {
            check(TileFile.read(bad, tile) == null, "inconsistent or malformed saved tile is refused");
        }
        for (String reason : List.of("tie", "exempt", "meets", "edge")) {
            check(TileFile.read(text.replace("\tsure\tsaved\t", "\tsure\tsaved," + reason + "\t"), tile) == null,
                    "a saved start cannot also have reason " + reason);
        }
    }

    private static void status() {
        var mods = Map.of("minecraft", "Minecraft");
        Status running = new Status("ab", 10, new Status.Job(7, Status.RUNNING, -2, 0, 1, 3, 5, null), mods);
        check(running.json().equals("{\"schema\":2,\"stamp\":\"ab\",\"dimension\":\"minecraft:overworld\",\"tileChunks\":32,"
                + "\"reach\":10,\"job\":{\"id\":7,\"state\":\"running\",\"tiles\":[-2,0,1,3],\"total\":16,\"done\":5},"
                + "\"mods\":{\"minecraft\":\"Minecraft\"}}\n"),
                "the status prints every field in order without a persisted change log");
        check(running.equals(Status.parse(running.json())), "a status reads back as written");
        IOException failure = new IOException("full");
        Status failed = Status.failed(running, failure);
        check(new Status("ab", 10, running.job().with(Status.FAILED, 5, failure.toString()), mods).equals(failed),
                "a failure before a new job exists ends the job left running");
        check(failed.equals(Status.parse(failed.json())), "a failed job keeps its error");
        check(Status.failed(failed, new IOException("still full")) == null, "a failed job keeps its error on reopening");
        Status none = new Status("ab", 0, null, Map.of());
        check(none.equals(Status.parse(none.json())) && !none.json().contains("job"), "a status may tell of no job");
        Status.Spawn spawn = new Status.Spawn(-34, 56);
        Status.CommandResult rejection = new Status.CommandResult("0000000000000001", "rejected", "Already running.");
        var job = new Status.Job(7, Status.RUNNING, -2, 0, 1, 3, 5, null, REQUEST).withActive(new TilePos(1, -2));
        Status correlated = new Status("ab", 10, job, mods, spawn, rejection);
        String json = correlated.json();
        check(json.contains("\"requestID\":\"" + REQUEST + "\"")
                        && json.contains("\"active\":[1,-2]")
                        && json.contains("\"spawn\":[-34,56],\"lastCommand\":{\"id\":\"0000000000000001\","
                        + "\"outcome\":\"rejected\",\"reason\":\"Already running.\"}") && !json.contains("\"players\"")
                        && correlated.equals(Status.parse(json))
                        && job.with(Status.DONE, 5, null).active() == null,
                "correlations, active tile, and static spawn are optional status fields that round-trip with the job");
        for (String broken : new String[] {"", "[]", "{}", "{\"schema\":2}",
                running.json().replace("\"reach\":10", "\"reach\":\"far\""),
                running.json().replace("\"reach\":10", "\"reach\":-1"),
                running.json().replace("[-2,0,1,3]", "[-2,0,1]"),
                running.json().replace("\"tileChunks\":32", "\"tileChunks\":16"),
                running.json().replace("\"minecraft:overworld\"", "\"minecraft:the_nether\""),
                running.json().replace("\"schema\":2", "\"schema\":1"),
                running.json().replace("\"schema\":2", "\"schema\":2.1"),
                running.json().replace("\"mods\":", "\"revision\":1,\"mods\":"),
                running.json().replace("\"mods\":", "\"since\":0,\"mods\":"),
                running.json().replace("\"mods\":", "\"changed\":[],\"mods\":"),
                json.replace(REQUEST, REQUEST.toUpperCase(java.util.Locale.ROOT)),
                json.replace("\"rejected\"", "\"accepted\""),
                json.replace("\"spawn\":[-34,56]", "\"spawn\":[-34]"),
                json.replace("\"active\":[1,-2]", "\"active\":[1]"),
                json.replace("\"active\":[1,-2]", "\"active\":[\"a\",-2]"),
                json.replace("\"state\":\"running\"", "\"state\":\"done\""),
                none.json().replace("}\n", ",\"players\":[]}\n")}) {
            check(Status.parse(broken) == null, "not a status: " + broken);
        }
    }

    private static void commandGrammar() {
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        MapCommand.register(dispatcher, null);
        var source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, 4,
                "Console", Component.literal("Console"), null, null);
        for (String base : List.of("contour generate -1 0 32 17", "contour find structure mod:target",
                "contour find structure mod:target sure", "contour find biome mod:target")) {
            var manual = dispatcher.parse(base, source);
            check(!manual.getReader().canRead() && manual.getContext().getCommand() != null
                            && (!base.endsWith(" sure") || manual.getContext().getNodes().getLast().getNode().getName().equals("sure")),
                    "the manual command can end at its last required word: " + base);
            var correlated = dispatcher.parse(base + " " + REQUEST, source);
            check(!correlated.getReader().canRead()
                            && correlated.getContext().getCommand() != null
                            && correlated.getContext().getNodes().getLast().getNode().getName().equals("requestID"),
                    "the command accepts the correlation after its last word: " + base);
            for (String invalid : List.of("0123456789abcde", "0123456789abcdeF", "0123456789abcdeg")) {
                try {
                    dispatcher.execute(base + " " + invalid, source);
                    throw new AssertionError("an invalid request ID must not reach the jobs");
                } catch (CommandSyntaxException rejected) {
                    check(rejected.getMessage().equals("[Contour] A request ID must contain exactly 16 lowercase hexadecimal characters."),
                            "invalid correlations explain the required format");
                }
            }
        }
        for (String extra : List.of("contour find biome mod:target sure " + REQUEST, "contour stop " + REQUEST,
                "contour find structure mod:target " + REQUEST + " sure")) {
            try {
                dispatcher.execute(extra, source);
                throw new AssertionError("unexpected trailing words must not reach the jobs");
            } catch (CommandSyntaxException expected) {
                // No registered grammar branch accepts these trailing words.
            }
        }
    }

    private static void migrateSpawn(Path root) throws IOException {
        var tile = new TilePos(0, 0);
        AtomicInteger writes = new AtomicInteger();
        MapStore store = new MapStore(root, (file, text) -> {
            writes.incrementAndGet();
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        var world = new MapJob.World("ab", null, stop -> new MapJob.TileWork(t -> TileLand.EMPTY,
                root.resolve("region"), (x, z) -> List.of(), TerrainWitness::sample),
                namespace -> null, new Status.Spawn(-12, 40));
        store.write(tile, new BitSet(), List.of());
        store.writeTerrain(TerrainWitness.sample(tile));
        Status expected = new Status("ab", 0, new Status.Job(7, Status.DONE, 0, 0, 0, 0, 1, null),
                Map.of(), world.spawn(), null);
        Path file = root.resolve("status.json");
        Files.writeString(file, expected.json().replace("}\n", ",\"players\":[{\"name\":\"Alex\",\"x\":1,\"z\":2}]}\n"));
        MapJob.settle(() -> world, store, new RegionStamps()).run();
        check(writes.get() == 1 && Files.readString(file).equals(expected.json())
                        && store.tiles(MapLayer.STRUCTURES).equals(Set.of(tile)),
                "settle republishes a legacy status without live positions while keeping its job, spawn, and tiles");
    }

    private static void generationCorrelation(Path root) throws IOException {
        AtomicInteger writes = new AtomicInteger();
        List<TilePos> activeSeen = new ArrayList<>();
        MapStore store = new MapStore(root, (file, text) -> {
            writes.incrementAndGet();
            Status parsed = Status.parse(text);
            if (parsed != null && parsed.job() != null && parsed.job().active() != null) {
                activeSeen.add(parsed.job().active());
            }
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        Status initial = new Status("ab", 0, null, Map.of(), new Status.Spawn(-20, 30),
                new Status.CommandResult("0000000000000001", "rejected", "Previous refusal."));
        store.publish(initial);
        CountDownLatch readStatus = new CountDownLatch(1), proceed = new CountDownLatch(1);
        var world = new MapJob.World("ab", null, stop -> new MapJob.TileWork(tile -> TileLand.EMPTY,
                root.resolve("region"), (x, z) -> List.of(), TerrainWitness::sample), namespace -> null, initial.spawn());
        var jobs = new MapJobs(store);
        try {
            check(jobs.generate(() -> {
                readStatus.countDown();
                await(proceed);
                return world;
            }, 0, 0, 0, 0, REQUEST).outcome() == MapJobs.Outcome.STARTED, "generation accepts a request ID");
            await(readStatus);
            int before = writes.get();
            String refused = "0000000000000002";
            check(jobs.generate(() -> world, 0, 0, 0, 0, refused).outcome() == MapJobs.Outcome.RUNNING,
                    "the first accepted generation owns the map");
            var rejection = new Status.CommandResult(refused, "rejected", "A map job is already running.");
            check(writes.get() == before + 1 && initial.withLastCommand(rejection).equals(store.status()),
                    "RUNNING is persisted before the refused generation returns");
            proceed.countDown();
            var probe = new MapFind.Query(MapFind.Kind.STRUCTURE, "mod:probe", false);
            until(() -> jobs.find(spawn -> world, probe, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the correlated generation");
            Status done = store.status();
            check(done.job().state().equals(Status.DONE) && REQUEST.equals(done.job().requestID())
                            && done.job().active() == null && activeSeen.equals(List.of(new TilePos(0, 0)))
                            && rejection.equals(done.lastCommand()) && initial.spawn().equals(done.spawn()),
                    "generation reports active tile while predicting, clears it on completion, and preserves a racing refusal");
            check(jobs.generate(() -> world, 0, 0, 0, 0, null).outcome() == MapJobs.Outcome.STARTED,
                    "a manually issued generation can still start");
            until(() -> jobs.find(spawn -> world, probe, () -> null, null) != MapJobs.FindOutcome.RUNNING,
                    "the manual generation");
            Status manual = store.status();
            check(manual.job().state().equals(Status.DONE) && manual.job().requestID() == null
                            && manual.lastCommand() == null,
                    "even an uncorrelated job clears the stale refusal");
        } finally {
            proceed.countDown();
            jobs.shutdown();
        }
    }

    private static void commandReplies(Path root) throws IOException {
        List<String> messages = new ArrayList<>(), failures = new ArrayList<>();
        var source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, 4,
                "Console", Component.literal("Console"), null, null) {
            @Override public void sendSuccess(Supplier<Component> message, boolean broadcast) {
                check(!broadcast, "map replies are private to the operator");
                messages.add(message.get().getString());
            }
            @Override public void sendFailure(Component message) { failures.add(message.getString()); }
        };
        MapStore store = new MapStore(root);
        store.publish(new Status("ab", 0, null, Map.of(), new Status.Spawn(0, 0), null));
        CountDownLatch started = new CountDownLatch(1), proceed = new CountDownLatch(1);
        var world = new MapJob.World("ab", null, stop -> new MapJob.TileWork(tile -> TileLand.EMPTY,
                root.resolve("region"), (x, z) -> List.of(), TerrainWitness::sample), namespace -> null, new Status.Spawn(0, 0));
        var jobs = new MapJobs(store);
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        MapCommand.register(dispatcher, jobs);
        try {
            check(dispatcher.execute("contour stop", source) == 0
                            && dispatcher.execute("contour generate 0 0 131072 0", source) == 0 && messages.isEmpty()
                            && failures.equals(List.of("[Contour] No map job is running.",
                                    "[Contour] That area is 257 map tiles. One job maps at most 256, an area of 8192 by 8192 blocks.")),
                    "map refusals carry one prefix: " + failures);
            check(jobs.generate(() -> {
                started.countDown();
                await(proceed);
                return world;
            }, 0, 0, 0, 0, null).outcome() == MapJobs.Outcome.STARTED, "the job to stop starts");
            await(started);
            check(dispatcher.execute("contour stop", source) == 1 && failures.size() == 2
                            && messages.equals(List.of("[Contour] Stopping the map job.")),
                    "stop acknowledges the running job with one prefix: " + messages);
        } catch (CommandSyntaxException unexpected) {
            throw new AssertionError(unexpected);
        } finally {
            proceed.countDown();
            jobs.shutdown();
        }
    }

    private static void generationFull(Path root) throws IOException {
        Path tiles = Files.createDirectories(root.resolve("tiles"));
        for (int i = 0; i < MapJobs.MOST_STORED_TILES; i++) Files.createFile(tiles.resolve(i + ".0.tsv"));
        AtomicInteger writes = new AtomicInteger();
        MapStore store = new MapStore(root, (file, text) -> {
            writes.incrementAndGet();
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        Status initial = new Status("ab", 7, new Status.Job(2, Status.DONE, 0, 0, 0, 0, 1, null),
                Map.of("minecraft", "Minecraft"), new Status.Spawn(-5, 10), null);
        store.publish(initial);
        var jobs = new MapJobs(store);
        try {
            var refusal = jobs.generate(() -> { throw new AssertionError("a full map cannot start a job"); },
                    0, 0, 0, 1, REQUEST);
            check(refusal.outcome() == MapJobs.Outcome.FULL && writes.get() == 2
                            && initial.withLastCommand(new Status.CommandResult(REQUEST, "rejected", refusal.failure()))
                                    .equals(store.status()),
                    "generation that would exceed the tile limit persists FULL without altering the last job");
            Files.createFile(tiles.resolve("-1.0.tsv"));
            check(jobs.generate(() -> world(root, (x, z) -> List.of(), TerrainWitness::sample),
                            0, 0, 0, 0, REQUEST).outcome() == MapJobs.Outcome.STARTED,
                    "admission uses the last published inventory, not a tick-thread directory scan");
            until(() -> jobs.find(spawn -> null, new MapFind.Query(MapFind.Kind.STRUCTURE, "test:none", false),
                    () -> null, null) != MapJobs.FindOutcome.RUNNING, "worker capacity check");
            Status.Job failed = store.status().job();
            check(failed.state().equals(Status.FAILED) && failed.error().contains((MapJobs.MOST_STORED_TILES + 1) + " tiles")
                            && store.tiles(MapLayer.STRUCTURES).size() == MapJobs.MOST_STORED_TILES + 1,
                    "the worker rejects over-capacity inventory before refreshing any tile");
        } finally {
            jobs.shutdown();
        }
    }

    /** Whatever order tiles come in, and however the work is split up, each tile's file ends as if judged at once. */
    private static void atlas(Path scratch) throws IOException {
        Random random = new Random(20261222);
        int width = 14, depth = 10;
        Map<TilePos, List<Candidate>> land = new HashMap<>();
        List<TilePos> tiles = new ArrayList<>();
        for (int z = -4; z < depth - 4; z++) {
            for (int x = -6; x < width - 6; x++) {
                TilePos tile = new TilePos(x, z);
                tiles.add(tile);
                List<Candidate> candidates = new ArrayList<>();
                for (int i = random.nextInt(7); i > 0; i--) {
                    int chunkX = tile.area().x1() + random.nextInt(TilePos.CHUNKS), chunkZ = tile.area().z1() + random.nextInt(TilePos.CHUNKS);
                    int y = random.nextInt(3) * 40;
                    candidates.add(candidate(chunkX, chunkZ, random.nextInt(9) == 0 ? "test:exempt" : "test:plain",
                            random.nextInt(5), random.nextInt(5), y, y + 30, random.nextInt(11) == 0, random.nextInt(13) == 0 ? 0 : -1));
                }
                land.put(tile, candidates);
            }
        }
        // One far-reaching structure, met late in every order below: tiles judged before it must be judged again.
        TilePos last = tiles.get(tiles.size() - 1);
        land.get(last).add(candidate(last.area().x1() + 20, last.area().z1() + 5, "test:plain", 19, 2, 0, 30, false, -1));

        List<Candidate> all = new ArrayList<>();
        tiles.forEach(tile -> all.addAll(land.get(tile)));
        int reach = Placement.reach(all);
        check(reach == 19, "the far-reaching structure sets the reach");
        Set<TilePos> everywhere = new HashSet<>(tiles);
        Placement.Known known = (x1, z1, x2, z2) -> {
            for (int z = z1 >> 5; z <= z2 >> 5; z++) {
                for (int x = x1 >> 5; x <= x2 >> 5; x++) if (!everywhere.contains(new TilePos(x, z))) return false;
            }
            return true;
        };
        Map<TilePos, String> expected = new HashMap<>();
        List<Prediction> judged = Placement.judge(all, all.size(), RULE, reach, known);
        int from = 0, sure = 0, possible = 0;
        for (TilePos tile : tiles) {
            int count = land.get(tile).size();
            expected.put(tile, TileFile.text(new BitSet(), judged.subList(from, from + count)));
            from += count;
        }
        for (Prediction prediction : judged) {
            if (prediction.state() == Prediction.State.SURE) sure++;
            if (prediction.state() == Prediction.State.POSSIBLE) possible++;
        }
        check(sure > 50 && possible > 50, "the made-up land has both sure and possible structures");

        List<TilePos> shuffled = new ArrayList<>(tiles.subList(0, tiles.size() - 1));
        Collections.shuffle(shuffled, random);
        shuffled.add(last);
        int run = 0;
        for (List<TilePos> order : List.of(tiles, shuffled)) {
            for (int jobs : new int[] {1, 3}) {
                // From no reach, the far-reaching structure has every tile judged again at the end. With the
                // reach known from the start nothing is, and judging tile by tile has to get there alone.
                for (int first : new int[] {0, reach}) {
                    Path root = scratch.resolve("run" + run++);
                    MapStore store = new MapStore(root);
                    int reached = first;
                    for (int job = 0; job < jobs; job++) {
                        // Each job starts from the folder alone, as a restarted server does.
                        Atlas atlas = new Atlas(store, RULE, reached, store.tiles(MapLayer.STRUCTURES));
                        for (TilePos tile : order.subList(job * order.size() / jobs, (job + 1) * order.size() / jobs)) {
                            List<Candidate> candidates = land.get(tile);
                            atlas.add(tile, predicted(candidates), Placement.reach(candidates), null);
                        }
                        check(atlas.writes() >= order.size() / jobs, "every written tile increments the in-process write count");
                        reached = atlas.reach();
                    }
                    check(reached == reach && store.tiles(MapLayer.STRUCTURES).equals(everywhere), "every tile is on disk");
                    for (TilePos tile : tiles) {
                        check(expected.get(tile).equals(Files.readString(root.resolve("tiles").resolve(tile.file()))),
                                "tile " + tile + " ends as if all were judged at once (" + jobs + " jobs, from reach " + first + ")");
                    }
                }
            }
        }

        // Work cut off between a tile and its neighbours leaves a verdict behind the land; judging all mends it.
        Path folder = scratch.resolve("cut").resolve("tiles");
        MapStore store = new MapStore(scratch.resolve("cut"));
        Atlas atlas = new Atlas(store, RULE, reach, store.tiles(MapLayer.STRUCTURES));
        for (TilePos tile : tiles) {
            List<Candidate> candidates = land.get(tile);
            atlas.add(tile, predicted(candidates), Placement.reach(candidates), null);
        }
        // Far from the first tile, which is about to stop being predicted land.
        TilePos stale = tiles.subList(5 * width + 5, tiles.size()).stream()
                .filter(tile -> expected.get(tile).contains("\tsure\t-\t")).findFirst().orElseThrow();
        Files.writeString(folder.resolve(stale.file()), expected.get(stale).replace("\tsure\t-\t", "\tpossible\tedge\t"));
        Files.writeString(folder.resolve(tiles.get(0).file()), "not a tile\n");
        Files.writeString(folder.resolve("5.5.tsv.partial"), "half");
        Set<TilePos> found = store.tiles(MapLayer.STRUCTURES);
        check(found.equals(everywhere) && Files.exists(folder.resolve("5.5.tsv.partial")),
                "listing tiles stays read-only while a write may be in flight");
        check(store.prepareTiles(true).equals(found) && !Files.exists(folder.resolve("5.5.tsv.partial")),
                "producer cleanup clears what a cut-off write left");
        Atlas mended = new Atlas(store, RULE, reach, found);
        mended.judgeAll();
        check(expected.get(stale).equals(Files.readString(folder.resolve(stale.file()))) && mended.writes() > 0,
                "judging all mends a stale tile");
        check(!mended.known(tiles.get(0)) && !Files.exists(folder.resolve(tiles.get(0).file())),
                "a file that is not a tile's is removed and its land is no longer known");
    }

    private static void reach(Path root) throws IOException {
        MapStore store = new MapStore(root);
        TilePos near = new TilePos(0, 0), far = new TilePos(2, 0);
        Path nearFile = root.resolve("tiles").resolve(near.file());
        Atlas atlas = new Atlas(store, RULE, 0, store.tiles(MapLayer.STRUCTURES));
        atlas.add(near, predicted(List.of(candidate(16, 16, "test:plain", 0, 0, 20, 30, false, -1))), 0, null);
        check(Files.readString(nearFile).contains("\tsure\t-\t"), "the near structure is sure at the old reach");

        List<Candidate> found = List.of(candidate(64, 16, "test:plain", 48, 0, 20, 30, false, -1));
        int longer = Placement.reach(found);
        Status.Job job = new Status.Job(1, Status.RUNNING, 2, 0, 2, 0, 0, null);
        store.publish(new Status("ab", atlas.reach(), job, Map.of()));
        // The run records the reach first, then is cut off after writing only the new tile.
        store.publish(new Status("ab", longer, job, Map.of()));
        store.write(far, new BitSet(), Placement.judge(found, found.size(), RULE, longer, (x1, z1, x2, z2) -> false));
        Status cut = store.status();
        Atlas mended = new Atlas(store, RULE, cut.reach(), store.tiles(MapLayer.STRUCTURES));
        mended.judgeAll();
        check(Files.readString(nearFile).contains("\tpossible\tmeets,edge\t"),
                "the recorded reach lets a restarted atlas find the far structure that can displace the near one");
    }

    private static void symlinks(Path root) throws IOException {
        Path tiles = Files.createDirectories(root.resolve("tiles"));
        Path target = Files.writeString(root.resolve("target"), "leave me alone");
        TilePos tile = new TilePos(1, 2);
        Path partial = Files.createSymbolicLink(tiles.resolve("1.2.tsv.partial"), target);
        MapStore store = new MapStore(root);
        check(store.write(tile, new BitSet(), List.of()) && Files.readString(target).equals("leave me alone")
                && !Files.isSymbolicLink(tiles.resolve(tile.file())) && !Files.isSymbolicLink(partial),
                "a tile write replaces a planted partial link without following it");

        Path livePartial = Files.writeString(tiles.resolve("2.3.tsv.partial"), "in progress");
        check(store.tiles(MapLayer.STRUCTURES).equals(Set.of(tile)) && Files.exists(livePartial),
                "listing tiles never deletes an in-progress partial file");
        store.prepareTiles(true);
        check(!Files.exists(livePartial), "producer cleanup removes abandoned partial files");

        Path other = Files.createDirectory(root.resolve("other"));
        Path link = Files.createSymbolicLink(other.resolve("tiles"), tiles);
        try {
            new MapStore(other).write(tile, new BitSet(), List.of());
            check(false, "a tile cannot be written through a linked folder");
        } catch (IOException failure) {
            check(failure.getMessage().contains(link.toString()), "a linked tile folder is named in the failure");
        }

        // A layer directory swapped for a symlink between listing and deletion must not delete files outside the map.
        Path swapped = Files.createDirectory(root.resolve("swapped"));
        Path victimDir = Files.createDirectory(root.resolve("victim"));
        Path victim = Files.writeString(victimDir.resolve(tile.file()), "outside victim");
        MapStore swapStore = new MapStore(swapped);
        swapStore.write(tile, new BitSet(), List.of());
        Set<TilePos> listed = swapStore.tiles(MapLayer.STRUCTURES);
        Witnesses.deleteTree(swapped.resolve("tiles"));
        Files.createSymbolicLink(swapped.resolve("tiles"), victimDir);
        swapStore.discard(MapLayer.STRUCTURES, listed);
        check(Files.exists(victim) && "outside victim".equals(Files.readString(victim)),
                "discard never deletes through a layer directory swapped for a symlink");
    }

    private static void mods(Path root) throws IOException {
        List<String> lookups = new ArrayList<>();
        SavedLand noSave = tile -> { throw new AssertionError("there is no saved region to scan"); };
        MapJob.World world = world(root, noSave, (x, z) -> {
            if (z != 0 || x != 0 && x != 32) return List.of();
            return List.of(candidate(x, z, "known_mod:start", 0, 0, 1, 2, false, -1),
                    candidate(x, z, x == 0 ? "minecraft:village" : "missing_mod:start", 0, 0, 1, 2, false, -1));
        }, TerrainWitness::sample, id -> {
            lookups.add(id);
            return id.equals("known_mod") ? "🌳".repeat(81) : null;
        });
        AtomicInteger writes = new AtomicInteger();
        MapStore.StatusWriter counting = (file, text) -> {
            writes.incrementAndGet();
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        };
        MapStore store = new MapStore(root, counting);
        RegionStamps regions = new RegionStamps();
        MapJob.generate(() -> world, store, regions, 0, 0, 1, 0, null).run();
        String expectedMods = "\"mods\":{\"known_mod\":\"" + "🌳".repeat(80) + "\",\"minecraft\":\"Minecraft\"}";
        String initial = Files.readString(root.resolve("status.json"));
        check(initial.contains(expectedMods) && lookups.equals(List.of("known_mod", "missing_mod")),
                "the union is sorted, caps display names by code point, and omits namespaces without a loaded mod");
        int doneWrites = writes.get();
        MapJob.settle(() -> world, store, regions).run();
        check(writes.get() == doneWrites && lookups.size() == 2,
                "unchanged tiles neither resolve nor republish mod names");

        MapStore restarted = new MapStore(root, counting);
        MapJob.settle(() -> world, restarted, new RegionStamps()).run();
        check(writes.get() == doneWrites && lookups.equals(List.of("known_mod", "missing_mod", "missing_mod")),
                "settling after a restart reuses published display names and does not rewrite the unchanged status");

        Files.delete(root.resolve("tiles/0.0.tsv"));
        MapJob.settle(() -> world, restarted, regions).run();
        check(restarted.status().mods().equals(Map.of("known_mod", "🌳".repeat(80))) && lookups.size() == 3,
                "removing a tile drops its last namespace but preserves a namespace still in another tile");
    }

    private static void brokenModName(Path root) throws IOException {
        List<String> lookups = new ArrayList<>();
        SavedLand noSave = tile -> { throw new AssertionError("there is no saved region to scan"); };
        MapJob.World world = world(root, noSave, (x, z) -> {
            if (z != 0 || x != 0 && x != 32) return List.of();
            String name = x == 0 ? "alpha_mod:start" : "zeta_mod:start";
            return List.of(candidate(x, z, "broken_mod:start", 0, 0, 1, 2, false, -1),
                    candidate(x, z, name, 0, 0, 1, 2, false, -1));
        }, TerrainWitness::sample, id -> {
            lookups.add(id);
            if (id.equals("broken_mod")) throw new IllegalStateException("mod metadata unavailable");
            return id.equals("alpha_mod") ? "Alpha" : "Zeta";
        });
        MapStore store = new MapStore(root);
        MapJob.generate(() -> world, store, new RegionStamps(), 0, 0, 1, 0, null).run();
        Status finalStatus = store.status();
        check(finalStatus != null && finalStatus.job().state().equals(Status.DONE)
                        && finalStatus.mods().equals(Map.of("alpha_mod", "Alpha", "zeta_mod", "Zeta")),
                "a failed name lookup leaves the other labels intact and the map job completes");
        check(lookups.equals(List.of("alpha_mod", "broken_mod", "zeta_mod")),
                "adding a namespace on the next tile rebuilds the names without retrying the failed lookup");
    }

    private static void modLimits() {
        TilePos tile = new TilePos(0, 0);
        List<Candidate> rows = new ArrayList<>();
        for (int i = 519; i >= 0; i--) {
            rows.add(candidate(0, 0, "mod_" + (1000 + i) + ":start", 0, 0, 1, 2, false, -1));
        }
        MapMods inventory = new MapMods();
        inventory.start("ab", Set.of(tile), null, id -> "Mod");
        inventory.record(tile, rows);
        check(List.copyOf(inventory.names().keySet()).equals(
                        IntStream.range(1000, 1512).mapToObj(i -> "mod_" + i).toList()),
                "the 512-entry limit keeps the sorted prefix");

        MapMods wide = new MapMods();
        wide.start("ab", Set.of(tile), null, id -> "\0".repeat(80));
        wide.record(tile, rows);
        Map<String, String> names = wide.names();
        Status status = new Status("ab", 0, null, names);
        String text = status.json();
        int bytes = text.substring(text.indexOf(",\"mods\":"), text.length() - 2)
                .getBytes(StandardCharsets.UTF_8).length;
        check(bytes <= 16 * 1024 && bytes + 494 > 16 * 1024 && status.equals(Status.parse(text)),
                "the byte limit counts JSON escapes and the emitted prefix cannot fit another entry");
    }

    private static void refresh(Path root) throws IOException {
        TilePos tile = new TilePos(0, 0), east = new TilePos(1, 0);
        Candidate firstPart = candidate(0, 15, "test:first_part", 0, 0, 20, 30, false, -1);
        Candidate keptZ = candidate(16, 1, "test:kept_z", 0, 0, 20, 30, false, -1);
        Candidate keptA = candidate(16, 1, "test:kept_a", 0, 0, 20, 30, false, -1);
        Candidate regained = candidate(0, 17, "test:regained", 0, 0, 20, 30, false, -1);
        Candidate displaced = candidate(31, 10, "test:displaced", 0, 0, 20, 30, false, -1);
        Candidate recordedZ = saved(candidate(31, 10, "test:saved_z", 0, 2, 20, 30, false, 8));
        Candidate recordedA = saved(candidate(31, 10, "test:saved_a", 0, 0, 20, 30, false, 6));
        Candidate neighbour = candidate(33, 10, "test:east", 0, 0, 20, 30, false, -1);
        int lost = TilePos.slot(0, 17), gained = TilePos.slot(31, 10), empty = TilePos.slot(24, 4);
        Map<TilePos, TileLand> save = new HashMap<>();
        save.put(tile, new TileLand(bits(lost), List.of()));
        SavedLand reader = save::get;
        List<Integer> queries = new ArrayList<>();
        TileLand.ChunkPredictor predictor = (x, z) -> {
            queries.add(TilePos.slot(x, z));
            if (x == 0 && z == 15) return List.of(firstPart);
            if (x == 16 && z == 1) return List.of(keptZ, keptA);
            if (x == 0 && z == 17) return List.of(regained);
            if (x == 31 && z == 10) return List.of(displaced);
            return List.of();
        };
        Atlas.BeforeWider unexpected = reach -> check(false, "the reach did not grow");
        MapStore store = new MapStore(root);
        Atlas start = new Atlas(store, RULE, 2, store.tiles(MapLayer.STRUCTURES));
        start.reconcile(tile, null, reader.scan(tile), predictor, unexpected, null);
        start.add(east, predicted(List.of(neighbour)), 0, null);
        check(queries.size() == 1_023 && !queries.contains(lost), "fresh work predicts all but the already decided chunk");
        Path eastFile = root.resolve("tiles").resolve(east.file()), tileFile = root.resolve("tiles").resolve(tile.file());
        check(Files.readString(eastFile).contains("\tsure\t-\t"), "the neighbour starts sure before the saved footprint arrives");

        save.put(tile, new TileLand(bits(gained, empty), List.of(recordedZ, recordedA)));
        queries.clear();
        Atlas refresh = new Atlas(store, RULE, 2, store.tiles(MapLayer.STRUCTURES));
        refresh.reconcile(tile, refresh.land(tile), reader.scan(tile), predictor, unexpected, null);
        check(queries.equals(List.of(lost)), "only the formerly decided chunk is predicted during refresh");
        TileLand refreshed = TileFile.read(Files.readString(tileFile), tile);
        check(refreshed.equals(new TileLand(bits(gained, empty), List.of(firstPart, keptZ, keptA, recordedA, recordedZ, regained))),
                "refresh keeps predictions in layout order, removes displaced rows and sorts saved starts by name");
        check(Files.readString(eastFile).contains("\tpossible\tmeets\t") && refresh.writes() == 2,
                "a changed saved start changes its neighbour's judgment and writes both tiles");

        MapStore freshStore = new MapStore(root.resolve("fresh"));
        Atlas fresh = new Atlas(freshStore, RULE, 2, freshStore.tiles(MapLayer.STRUCTURES));
        queries.clear();
        fresh.reconcile(tile, null, reader.scan(tile), predictor, unexpected, null);
        fresh.add(east, predicted(List.of(neighbour)), 0, null);
        check(queries.size() == 1_022 && !queries.contains(gained) && !queries.contains(empty),
                "fresh work skips decided chunks even when the save has no starts there");
        check(Files.mismatch(tileFile, freshStore.root().resolve("tiles").resolve(tile.file())) == -1
                && Files.mismatch(eastFile, freshStore.root().resolve("tiles").resolve(east.file())) == -1,
                "at the same reach, refreshed files are byte-identical to fresh files");

        Atlas again = new Atlas(store, RULE, 2, store.tiles(MapLayer.STRUCTURES));
        queries.clear();
        again.reconcile(tile, again.land(tile), reader.scan(tile), predictor, unexpected, null);
        check(queries.isEmpty() && again.writes() == 0,
                "unchanged save and predictions require no layouts or tile writes");
    }

    private static void refreshWakesPublisher(Path root) throws IOException {
        TilePos outside = new TilePos(0, 0);
        Files.createDirectories(root.resolve("region"));
        AtomicInteger statusWrites = new AtomicInteger();
        MapStore store = new MapStore(root, (file, text) -> {
            statusWrites.incrementAndGet();
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        AtomicReference<TileLand> outsideSaved = new AtomicReference<>(TileLand.EMPTY);
        MapJob.World world = world(root, tile -> tile.equals(outside) ? outsideSaved.get() : TileLand.EMPTY,
                (x, z) -> List.of(), TerrainWitness::sample, namespace -> null);
        RegionStamps regions = new RegionStamps();
        MapJob.generate(() -> world, store, regions, 0, 0, 0, 0, null).run();

        // Mutate (0, 0)'s region: settle rewrites 0.0.tsv with done, reach, and mods unchanged,
        // and still rewrites status.json once so host-side sync sees the tile update promptly.
        Files.writeString(root.resolve("region").resolve(outside.regionFile()), "changed");
        outsideSaved.set(new TileLand(bits(0, 0), List.of()));
        statusWrites.set(0);
        MapJob.settle(() -> world, store, regions).run();
        check(statusWrites.get() == 1,
                "rewriting a tile during settle touches status.json once even when status fields did not change");
        statusWrites.set(0);
        MapJob.settle(() -> world, store, regions).run();
        check(statusWrites.get() == 0,
                "a subsequent settle with no tile changes does not rewrite status.json");
    }

    private static void failedFirstGenerateStatusWrite(Path root) throws IOException {
        // S2 (world switch): old 10-tile DONE job at reach 5, followed by a 1-tile generate whose first write fails once.
        Path switched = root.resolve("world-switch");
        MapStore seed = new MapStore(switched);
        seed.write(new TilePos(0, 0), new BitSet(), List.of());
        seed.publish(new Status("old-stamp", 5, new Status.Job(1, Status.DONE, 0, 0, 9, 0, 10, null), Map.of()));
        AtomicInteger writes = new AtomicInteger();
        MapStore failOnce = new MapStore(switched, (file, text) -> {
            if (writes.incrementAndGet() == 1) throw new IOException("transient status failure");
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        MapJob.World next = new MapJob.World("new-stamp", null,
                stop -> new MapJob.TileWork(tile -> TileLand.EMPTY, switched.resolve("region"),
                        (x, z) -> List.of(), TerrainWitness::sample));
        MapJob.generate(() -> next, failOnce, new RegionStamps(), 0, 0, 0, 0, REQUEST).run();
        Status parsed = failOnce.status();
        check(parsed != null && "new-stamp".equals(parsed.stamp()) && parsed.reach() == 0
                        && parsed.job().id() == 2 && parsed.job().state().equals(Status.FAILED)
                        && parsed.job().total() == 1 && parsed.job().done() == 0
                        && REQUEST.equals(parsed.job().requestID()) && parsed.job().error().contains("transient status failure"),
                "a failed first generate write after a world switch publishes from Prepared without mixing old job progress");

        // S1 (same world): old 10-tile DONE job, followed by a 1-tile generate whose first write fails once.
        Path same = root.resolve("same-world");
        new MapStore(same).publish(new Status("ab", 5, new Status.Job(1, Status.DONE, 0, 0, 9, 0, 10, null), Map.of()));
        writes.set(0);
        MapStore sameFailOnce = new MapStore(same, (file, text) -> {
            if (writes.incrementAndGet() == 1) throw new IOException("transient same failure");
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        MapJob.World sameWorld = world(same, (x, z) -> List.of(), TerrainWitness::sample);
        MapJob.generate(() -> sameWorld, sameFailOnce, new RegionStamps(), 0, 0, 0, 0, null).run();
        Status sameParsed = sameFailOnce.status();
        check(sameParsed != null && "ab".equals(sameParsed.stamp()) && sameParsed.job().id() == 2
                        && sameParsed.job().state().equals(Status.FAILED)
                        && sameParsed.job().total() == 1 && sameParsed.job().done() == 0,
                "a failed first generate write on the same world never copies the previous job's done count");

        // S0 (no status): 1-tile generate whose first write fails once still publishes FAILED 0/1 under Prepared.
        Path fresh = root.resolve("no-status");
        writes.set(0);
        MapStore freshFailOnce = new MapStore(fresh, (file, text) -> {
            if (writes.incrementAndGet() == 1) throw new IOException("transient fresh failure");
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        });
        MapJob.World freshWorld = world(fresh, (x, z) -> List.of(), TerrainWitness::sample);
        MapJob.generate(() -> freshWorld, freshFailOnce, new RegionStamps(), 0, 0, 0, 0, null).run();
        Status freshParsed = freshFailOnce.status();
        check(freshParsed != null && "ab".equals(freshParsed.stamp()) && freshParsed.job().id() == 1
                        && freshParsed.job().state().equals(Status.FAILED)
                        && freshParsed.job().total() == 1 && freshParsed.job().done() == 0,
                "a failed first generate write without prior status publishes FAILED 0/1 under Prepared");
    }

    private static void failedGenerateKeepsItsCount(Path root) throws IOException {
        // (0, 0) is unchanged, so the second job counts it without a status write; (1, 0) then fails its scan.
        Files.createDirectories(root.resolve("region"));
        MapStore store = new MapStore(root);
        MapJob.World world = world(root, tile -> { throw new IllegalStateException("scan failed"); },
                (x, z) -> List.of(), TerrainWitness::sample, namespace -> null);
        RegionStamps regions = new RegionStamps();
        MapJob.generate(() -> world, store, regions, 0, 0, 1, 0, null).run();
        check(store.status().job().state().equals(Status.DONE), "squares with no saved region are mapped without a scan");
        Files.writeString(root.resolve("region").resolve(new TilePos(1, 0).regionFile()), "changed");
        MapJob.generate(() -> world, store, regions, 0, 0, 1, 0, null).run();
        Status.Job failed = store.status().job();
        check(failed.id() == 2 && failed.state().equals(Status.FAILED) && failed.total() == 2 && failed.done() == 1
                        && failed.error().contains("scan failed"),
                "a failed job reports the squares it had counted, whether or not a status write had recorded them");
    }

    private static void regionStamps(Path root) throws IOException {
        Files.createDirectory(root);
        TilePos tile = new TilePos(-1, 2);
        Path region = root.resolve(tile.regionFile());
        RegionStamps cache = new RegionStamps();
        List<TilePos> scans = new ArrayList<>();
        SavedLand reader = found -> {
            scans.add(found);
            return TileLand.EMPTY;
        };
        RegionStamps.Read absent = cache.newer(root, tile, false, reader);
        check(absent.saved().equals(TileLand.EMPTY) && scans.isEmpty() && !Files.exists(region),
                "a new absent region is undecided without asking the game to scan it");
        cache.applied(tile, absent);
        check(cache.newer(root, tile, true, reader) == null && scans.isEmpty(), "an absent stamp is cached");

        FileTime first = FileTime.fromMillis(1_000_000);
        SavedLand queued = new SavedLand() {
            @Override
            public void beforeStamp() throws IOException {
                Files.writeString(region, "made visible by the game's barrier");
                Files.setLastModifiedTime(region, first);
            }

            @Override
            public TileLand scan(TilePos found) throws IOException {
                TileLand result = reader.scan(found);
                Files.setLastModifiedTime(region, FileTime.fromMillis(2_000_000));
                return result;
            }
        };
        cache.applied(tile, cache.newer(root, tile, true, queued));
        check(scans.equals(List.of(tile)), "a region made present by the barrier is scanned");
        cache.applied(tile, cache.newer(root, tile, true, reader));
        check(scans.equals(List.of(tile, tile)), "a write during the scan invalidates the stamp taken before it");
        check(cache.newer(root, tile, true, reader) == null && scans.size() == 2, "an unchanged region stamp skips the scan");
        check(new RegionStamps().newer(root, tile, true, reader) != null && scans.size() == 3,
                "a first-seen present stamp is scanned even with a tile already on disk");
        Files.delete(region);
        RegionStamps.Read gone = cache.newer(root, tile, true, reader);
        check(gone.saved().equals(TileLand.EMPTY) && scans.size() == 3, "a removed region is reclassified without scanning it");
    }

    static SurfaceFile.Tile surfaceTile(int shade) {
        byte[] pixels = new byte[256 * 256];
        pixels[0] = (byte)(4 + shade);
        return new SurfaceFile.Tile(List.of(new SurfaceFile.Colour(0, 0xA0B060)), pixels);
    }

    private static void savedSurface(Path root) throws IOException {
        TilePos tile = new TilePos(-1, 2);
        MapStore store = new MapStore(root.resolve("map"));
        RegionStamps regions = new RegionStamps();
        Path files = Files.createDirectories(root.resolve("region"));
        Path region = Files.writeString(files.resolve(tile.regionFile()), "chunk records");
        Files.setLastModifiedTime(region, FileTime.fromMillis(1_000_000));
        List<TilePos> scans = new ArrayList<>();
        SurfaceFile.Tile[] current = {surfaceTile(2)};
        SavedLand reader = new SavedLand() {
            @Override public TileLand scan(TilePos found) { throw new AssertionError("the job needs both layers in one scan"); }

            @Override public Region scanRegion(TilePos found) {
                scans.add(found);
                BitSet full = new BitSet();
                if (current[0] != null) full.set(0);
                return new Region(TileLand.EMPTY, current[0], full);
            }
        };
        var world = world(root, reader, (x, z) -> List.of(), TerrainWitness::sample, namespace -> null);
        Path mapRoot = root.resolve("map");
        MapJob.generate(() -> world, store, regions, tile.x(), tile.z(), tile.x(), tile.z(), null).run();
        check(store.status().job().state().equals(Status.DONE) && store.status().job().done() == 1
                        && Arrays.equals(readTile(mapRoot, MapLayer.SURFACE, tile), SurfaceFile.bytes(current[0])),
                "a generated square includes the surface from its saved scan");
        MapJob.settle(() -> world, store, regions).run();
        check(scans.equals(List.of(tile)), "an unchanged region stamp does not rescan saved pixels");

        current[0] = surfaceTile(1);
        Files.setLastModifiedTime(region, FileTime.fromMillis(2_000_000));
        MapJob.settle(() -> world, store, regions).run();
        check(scans.size() == 2
                        && Arrays.equals(readTile(mapRoot, MapLayer.SURFACE, tile), SurfaceFile.bytes(current[0])),
                "a changed region republishes surface even when its structures are unchanged");

        current[0] = null;
        Files.setLastModifiedTime(region, FileTime.fromMillis(3_000_000));
        MapJob.settle(() -> world, store, regions).run();
        check(scans.size() == 3 && !Files.exists(mapRoot.resolve("surface").resolve(tile.file()))
                        && Files.exists(mapRoot.resolve("tiles").resolve(tile.file())),
                "zero counted chunks remove an old surface without removing the square");
        MapJob.settle(() -> world, store, regions).run();
        check(scans.size() == 3 && store.tiles(MapLayer.SURFACE).isEmpty(), "an empty region keeps no surface tile");
    }

    private static byte[] readTile(Path root, MapLayer layer, TilePos tile) throws IOException {
        Path file = root.resolve(layer.folder).resolve(tile.file());
        return Files.exists(file) ? Files.readAllBytes(file) : null;
    }

    /** A future that advances a fake monotonic clock by each requested slice without sleeping. */
    private static final class SlicedStorage extends CompletableFuture<Void> {
        private final int readyAt;
        private final Runnable onSlice;
        private final List<Long> slices = new ArrayList<>();
        private long time;

        SlicedStorage(int readyAt, Runnable onSlice) {
            this.readyAt = readyAt;
            this.onSlice = onSlice;
        }

        @Override
        public Void get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            long nanos = unit.toNanos(timeout);
            slices.add(nanos);
            time += nanos;
            onSlice.run();
            if (slices.size() == readyAt) complete(null);
            return super.get(0, TimeUnit.NANOSECONDS);
        }
    }

    private static void storageWaits() throws IOException {
        SlicedStorage slow = new SlicedStorage(3, () -> {});
        new StorageWait(() -> false, () -> slow.time, 5, 17).await(slow, "scanning");
        check(slow.slices.equals(List.of(5L, 5L, 5L)), "ordinary slowness across several slices does not fail the wait");

        SlicedStorage hung = new SlicedStorage(0, () -> {});
        try {
            new StorageWait(() -> false, () -> hung.time, 5, 17).await(hung, "scanning");
        } catch (IOException failure) {
            check(failure.getCause() instanceof TimeoutException && hung.slices.equals(List.of(5L, 5L, 5L, 2L)),
                    "a worker that never answers fails at the upper bound, including a final short slice");
            return;
        }
        check(false, "a worker that never answers cannot leave the wait running");
    }

    private static void stoppedWait(Path root, boolean asked, boolean known) throws IOException {
        MapStore store = new MapStore(root);
        TilePos tile = new TilePos(0, 0);
        byte[] previousSurface = null;
        if (known) {
            store.write(tile, new BitSet(), List.of());
            SurfaceFile.Tile previous = surfaceTile(2);
            store.writeSurface(tile, previous);
            previousSurface = SurfaceFile.bytes(previous);
        }
        Status before = new Status("ab", 0, null, Map.of());
        store.publish(before);
        Path regions = Files.createDirectory(root.resolve("region"));
        Files.writeString(regions.resolve(tile.regionFile()), "game's region");
        Path file = root.resolve("tiles").resolve(tile.file());
        RegionStamps cache = new RegionStamps();
        MapJob[] running = new MapJob[1];
        // A scan may complete in the same slice that stop arrives; it must still be abandoned.
        SlicedStorage slow = new SlicedStorage(asked ? 1 : 0, () -> running[0].stop());
        MapJob.World world = new MapJob.World("ab", RULE, stopping -> {
            StorageWait wait = new StorageWait(stopping, () -> slow.time, 5, 17);
            SavedLand reader = new SavedLand() {
                @Override
                public void beforeStamp() throws IOException {
                    if (!asked) wait.await(slow, "waiting for queued writes");
                }

                @Override
                public TileLand scan(TilePos found) throws IOException {
                    check(asked, "a stop during the write barrier must not reach the scan");
                    wait.await(slow, "scanning");
                    return new TileLand(bits(0), List.of());
                }

                @Override
                public Region scanRegion(TilePos found) throws IOException {
                    return new Region(scan(found), surfaceTile(1), bits(0));
                }
            };
            return new MapJob.TileWork(reader, regions, (x, z) -> {
                throw new AssertionError("a stopped tile must not be laid out");
            }, tilePos -> {
                throw new AssertionError("a stopped tile must not sample terrain");
            });
        });
        running[0] = asked ? MapJob.generate(() -> world, store, cache, 0, 0, 0, 0, null)
                : MapJob.settle(() -> world, store, cache);
        running[0].run();
        Status after = store.status();
        check(slow.slices.equals(List.of(5L)),
                "a stop during either storage wait follows ordinary job completion promptly");
        if (asked) {
            check(after.job().state().equals(Status.STOPPED) && after.job().done() == 0 && after.job().error() == null,
                    "an abandoned requested tile is not counted and Generate ends stopped, not failed");
        } else {
            check(after.equals(before), "an abandoned startup refresh ends quietly without changing its status");
        }
        check(known ? Files.readString(file).equals(TileFile.HEADER + "\n") : !Files.exists(file),
                "a stop during the wait leaves the tile untouched");
        check(Arrays.equals(previousSurface, readTile(root, MapLayer.SURFACE, tile)),
                "a stop during the wait leaves the earlier surface byte-for-byte intact, or absent for a new square");
        check(cache.newer(regions, tile, true, ignored -> TileLand.EMPTY) != null,
                "a stopped tile does not cache its current region stamp");
    }
}
