package contour;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.map.MapWitness;
import contour.map.SavedSurfaceWitness;
import contour.map.SurfaceFileWitness;
import contour.placement.Footprint;
import contour.placement.Overlapless;
import contour.placement.Placement;
import contour.regions.RegionWitness;
import contour.structure.Candidate;
import contour.structure.ClimateTreeWitness;
import contour.structure.Layout;
import contour.structure.LayoutWitness;
import contour.terrain.ClimateShareWitness;
import contour.terrain.DensityHeightWitness;
import contour.terrain.NoiseColumnWitness;
import contour.terrain.RandomSpreadWitness;
import contour.terrain.TerrainSamplerWitness;

/**
 * Checks of the mod's logic that needs no running game. Run by tools/check.py against the built jar; exits
 * non-zero with the first failure.
 */
public final class Witnesses {
    private Witnesses() {}

    public static void check(boolean holds, String what) {
        if (!holds) throw new AssertionError(what);
    }

    @FunctionalInterface
    public interface PathAction {
        void run(Path dir) throws Exception;
    }

    @FunctionalInterface
    public interface IOAction {
        void run() throws IOException;
    }

    public static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    public static void withTempDir(String prefix, PathAction action) {
        try {
            Path scratch = Files.createTempDirectory(prefix);
            try {
                action.run(scratch);
            } finally {
                deleteTree(scratch);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    public static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS), "worker thread reached its handoff");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    /** Polls until {@code settled} holds; a worker that never gets there fails the witness instead of hanging the gate. */
    public static void until(BooleanSupplier settled, String phase) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!settled.getAsBoolean()) {
            check(System.nanoTime() < deadline, "worker thread finished " + phase);
            Thread.yield();
        }
    }

    public static void rejectsIO(IOAction action, String what) {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(what);
    }

    private static boolean rejects(Runnable action) {
        try {
            action.run();
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    public static void main(String[] args) throws IOException, ReflectiveOperationException {
        if (args.length == 1 && args[0].equals("density")) {
            DensityHeightWitness.main(args);
            var world = RandomState.create(VanillaRegistries.createLookup().asGetterLookup(), NoiseGeneratorSettings.OVERWORLD, 73L);
            ClimateShareWitness.run(world);
            NoiseColumnWitness.run(world);
            RandomSpreadWitness.run(world);
            return;
        }
        area();
        tileStrips();
        tileOrder();
        options();
        states();
        footprints();
        placement();
        ClimateTreeWitness.run();
        LayoutWitness.run();
        RegionWitness.run();
        DensityHeightWitness.run();
        TerrainSamplerWitness.run();
        SurfaceFileWitness.run();
        SavedSurfaceWitness.run();
        MapWitness.run();
        System.out.println("witnesses passed");
    }

    private static void area() {
        Area area = Area.parse("-20,-5,13,10");
        check(area.chunks() == 34 * 16, "chunk count of an area that crosses zero");
        List<Area> tiles = area.tiles();
        check(tiles.size() == 3, "34 by 16 chunks make three tiles");
        check(tiles.get(0).equals(new Area(-20, -5, -5, 10)), "first tile starts at the low corner");
        check(tiles.get(2).equals(new Area(12, -5, 13, 10)), "last tile is clipped to the area");
        check(tiles.stream().mapToLong(Area::chunks).sum() == area.chunks(), "tiles cover the area exactly");
        check(area.toString().equals("-20,-5,13,10"), "an area prints as it parses");
        check(rejects(() -> Area.parse("3,0,2,0")), "an area with reversed bounds is refused");
        check(rejects(() -> Area.parse("1,2,3")), "an area needs four numbers");
        check(area.covers(-20, -5, 13, 10) && !area.covers(-21, 0, 0, 0) && !area.covers(0, 0, 0, 11), "an area covers what lies inside it");
    }

    private static void tileStrips() {
        Area area = new Area(-20, -5, 13, 30);
        var strips = new AreaPredictor.TileStrips(area, area.tiles().size(), 2);
        for (int next : new int[]{0, 1, 2, 5, 4}) {
            check(strips.claim(0) == next, "a strip remains spatially adjacent at the end of a tile row");
        }
        check(strips.claim(0) == 8, "an idle worker steals from the far end of the next strip");
        check(strips.claim(1) == 3, "the other worker still starts at its own near end");
        check(strips.claim(0) == 7, "further steals move inward from the far end");
        check(strips.claim(1) == 6, "the near end gets the last unclaimed tile");
        check(strips.claim(0) == -1 && strips.claim(1) == -1, "front and back claims never cross");
    }

    private static void tileOrder() {
        Area area = new Area(-20, -5, 13, 30);
        List<Area> tiles = area.tiles();
        List<List<Candidate>> expectedByTile = new ArrayList<>();
        for (int i = 0; i < tiles.size(); i++) {
            expectedByTile.add(List.of(candidate(i, "a:first", false, false, 1),
                    candidate(i, "a:second", false, false, 1)));
        }
        List<Candidate> expected = expectedByTile.stream().flatMap(List::stream).toList();
        for (int threads : new int[]{1, 2, 4, tiles.size() + 5}) {
            var strips = new AreaPredictor.TileStrips(area, tiles.size(), threads);
            check(strips.workers() == Math.min(threads, tiles.size()), "each worker has a nonempty strip");
            List<List<Candidate>> byTile = new ArrayList<>();
            for (int i = 0; i < tiles.size(); i++) byTile.add(null);
            long chunks = 0;
            // Give later strips each turn first so completion order differs from tile order.
            boolean claimed;
            do {
                claimed = false;
                for (int lane = strips.workers() - 1; lane >= 0; lane--) {
                    int i = strips.claim(lane);
                    if (i < 0) continue;
                    check(byTile.set(i, expectedByTile.get(i)) == null, "each tile is claimed at most once");
                    chunks += tiles.get(i).chunks();
                    claimed = true;
                }
            } while (claimed);
            check(chunks == area.chunks(), "strips cover every chunk, including clipped tiles");
            check(AreaPredictor.candidatesInTileOrder(byTile).equals(expected),
                    "strips retain row-major tile output and candidate order with " + threads + " requested workers");
        }
    }

    private static void options() {
        String full = "exact+corners+surface+cells+columns+lazy8+climate+reuse";
        PredictionOptions options = PredictionOptions.parse(full);
        check(options.toString().equals(full) && options.lazy() == 8 && options.sharing(), "options print as they parse");
        check(PredictionOptions.parse("none") == PredictionOptions.NONE && !PredictionOptions.NONE.sharing(), "none shares nothing");
        check(PredictionOptions.parse("corners+lazy").lazy() == 24, "lazy alone takes the default margin");
        check(rejects(() -> PredictionOptions.parse("lazy8")), "lazy without corners is refused");
        check(rejects(() -> PredictionOptions.parse("audit")), "audit with nothing to audit is refused");
        check(rejects(() -> PredictionOptions.parse("exact+fast")), "an unknown mode is refused");
    }

    private static void states() {
        check(Prediction.State.of(0, false, true, true, true, true) == Prediction.State.EMPTY, "nothing to build is empty whatever else holds");
        check(Prediction.State.of(-1, false, true, true, false, false) == Prediction.State.POSSIBLE, "a tie outweighs the exemption");
        check(Prediction.State.of(-1, false, false, true, true, true) == Prediction.State.SURE, "an exempt structure is sure though it meets one at the edge");
        check(Prediction.State.of(5, false, false, false, true, false) == Prediction.State.POSSIBLE, "meeting another makes it possible");
        check(Prediction.State.of(5, false, false, false, false, true) == Prediction.State.POSSIBLE, "the edge makes it possible");
        check(Prediction.State.of(5, false, false, false, false, false) == Prediction.State.SURE, "nothing against it makes it sure");
        check(new Prediction(0, 0, "a:b", null, 0, false, true, true, true, true, 0).reasons().equals("empty,tie,exempt,meets,edge"),
                "reasons come in their fixed order");
        check(new Prediction(0, 0, "a:b", null, -1, false, false, false, false, false, 0).reasons().equals("-"), "no reason prints as a dash");
    }

    private static void footprints() {
        Footprint low = Footprint.of(-17, 60, -1, -1, 70, 15);
        check(low.equals(new Footprint(-2, -1, -1, 0, 60, 70)), "block coordinates below zero round down to their chunk");
        Footprint beside = Footprint.of(0, 70, 0, 15, 80, 15), above = Footprint.of(-16, 71, 0, -1, 90, 15);
        check(!low.meets(beside), "footprints in neighbouring chunk columns do not meet");
        check(!low.meets(above) && !above.meets(low), "footprints in one column do not meet when their heights are apart");
        Footprint touching = Footprint.of(-16, 70, 0, -1, 90, 15);
        check(low.meets(touching) && touching.meets(low), "sharing a column and one height is meeting");
        check(low.reach(-1, 0) == 1, "reach is the farthest side from the start chunk");
        Footprint remote = new Footprint(20, 20, 22, 22, 60, 70);
        List<Footprint> footprints = List.of(low, beside, above, remote, touching, remote);
        for (int count = 0; count <= footprints.size(); count++) {
            boolean[] meets = Placement.meeting(footprints, count);
            check(meets.length == count, "meeting returns only the requested prefix");
            for (int i = 0; i < count; i++) {
                boolean expected = false;
                for (int j = 0; j < footprints.size(); j++) {
                    if (i != j && footprints.get(i).meets(footprints.get(j))) {
                        expected = true;
                        break;
                    }
                }
                check(meets[i] == expected, "indexed meeting agrees with pairwise meeting at " + i + " of " + count);
            }
        }
        Area area = new Area(-4, -4, 3, 3);
        check(!Placement.edge(low, 2, area::covers), "a footprint the reach inside the predicted land is not at the edge");
        check(Placement.edge(low, 3, area::covers), "a footprint within the reach of land not predicted is at the edge");
        check(Placement.edge(Footprint.of(48, 0, 0, 48, 0, 0), 1, area::covers) && !Placement.edge(Footprint.of(48, 0, 0, 48, 0, 0), 0, area::covers),
                "the reach counts from the footprint's own sides");
    }

    private static void placement() {
        List<Candidate> candidates = List.of(
                candidate(-2, "a:target", false, false, 1),
                candidate(0, "a:target", false, false, 1),
                candidate(2, "a:target", false, false, 1),
                candidate(4, "a:target", false, false, 1),
                candidate(6, "a:target", false, false, 1),
                candidate(8, "a:target", false, false, 1),
                candidate(-2, "a:saved", false, true, 1),
                candidate(0, "a:saved", false, true, 1),
                candidate(2, "a:exempt", false, false, 1),
                candidate(4, "a:tied", true, false, 1),
                candidate(6, "a:empty", false, false, 0));
        Overlapless rule = new Overlapless(Set.of("a:exempt"), "");
        Placement.Known known = (x1, z1, x2, z2) -> true;
        int count = 7;
        List<Prediction> own = Placement.judge(candidates, count, rule, 0, known);
        check(own.stream().map(Prediction::reasons).toList().equals(List.of("meets", "meets", "meets", "meets", "meets", "-", "saved")),
                "saved, exempt, tied and empty starts obstruct own candidates regardless of the prefix boundary");
        List<Prediction> all = Placement.judge(candidates, candidates.size(), rule, 0, known);
        check(all.subList(0, count).equals(own), "judging the neighbours too does not change own predictions");
        check(all.subList(count, all.size()).stream().map(Prediction::reasons).toList()
                        .equals(List.of("saved", "exempt,meets", "tie,meets", "empty,meets")),
                "obstructions keep their own reasons when reported");
    }

    private static Candidate candidate(int chunkX, String structure, boolean tied, boolean saved, int blocks) {
        int x = chunkX * 16;
        BoundingBox box = new BoundingBox(x, 60, 0, x, 60, 0);
        return new Candidate(chunkX, 0, structure, new Layout(box, box, 1, 1), tied, saved, blocks);
    }
}
