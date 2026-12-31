package contour.map;

import static contour.Witnesses.check;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.structure.Candidate;
import contour.structure.Layout;

/** Witnesses that a portal takes only the name of a Gatekeeper that the save ties to it, and drops it when the save does. */
final class GatekeeperWitness {
    private static final String COMMON = "eternal_starlight:portal_ruins_common", FOREST = "eternal_starlight:portal_ruins_forest";
    /** From an ATM10 8.7 save: the portal starts in chunk 4,2 and its Gatekeeper is saved with chunk 3,1. */
    private static final BoundingBox BOX = new BoundingBox(52, 88, 26, 64, 94, 32);
    private static final Candidate PORTAL = portal(4, 2, COMMON, BOX);
    private static final ChunkPos BESIDE = new ChunkPos(3, 1);
    private static final TilePos TILE = new TilePos(0, 0);

    private GatekeeperWitness() {}

    static void run(Path root) throws IOException {
        names(root.resolve("names"));
        rows();
        refresh(root.resolve("refresh"));
    }

    private static Candidate portal(int chunkX, int chunkZ, String structure, BoundingBox box) {
        return new Candidate(chunkX, chunkZ, structure, new Layout(box, box, 1, 7), false, true, 5);
    }

    private static CompoundTag unanchored(String name) {
        CompoundTag entity = new CompoundTag();
        entity.putString("id", "eternal_starlight:the_gatekeeper");
        entity.putString("gatekeeper_name", name);
        return entity;
    }

    private static CompoundTag initial(double... coordinates) {
        ListTag pos = new ListTag();
        for (double coordinate : coordinates) pos.add(DoubleTag.valueOf(coordinate));
        CompoundTag initial = new CompoundTag();
        initial.putString("dimension", "minecraft:overworld");
        initial.put("pos", pos);
        return initial;
    }

    private static CompoundTag gatekeeper(String name, double x, double y, double z) {
        CompoundTag entity = unanchored(name);
        entity.put("initial_pos", initial(x, y, z));
        return entity;
    }

    private static CompoundTag strantran() { return gatekeeper("Strantran", 54.5, 90, 29.5); }

    /** How Eternal Starlight 0.1.0 to 0.5.1 saves the origin. */
    private static CompoundTag legacy(String name) {
        CompoundTag entity = unanchored(name);
        entity.putDouble("initial_x", 54.5);
        entity.putDouble("initial_y", 90);
        entity.putDouble("initial_z", 29.5);
        return entity;
    }

    private static final class Save implements SavedLand, SavedLand.Entities {
        private final Path root;
        private final List<Candidate> starts;
        private final Map<ChunkPos, CompoundTag> chunks = new HashMap<>();
        private final List<ChunkPos> requested = new ArrayList<>();
        private int scans, reads, clock;
        private ChunkPos unreadable;
        private boolean stopped;

        Save(Path root, Candidate... starts) throws IOException {
            this.root = root;
            this.starts = List.of(starts);
            Files.createDirectories(root.resolve("region"));
            Files.createDirectories(root.resolve("entities"));
        }

        void touch(String folder, TilePos region) throws IOException {
            Path file = Files.writeString(root.resolve(folder).resolve(region.regionFile()), "chunk records");
            Files.setLastModifiedTime(file, FileTime.fromMillis(++clock * 1_000_000L));
        }

        Save put(ChunkPos pos, CompoundTag... gatekeepers) throws IOException {
            ListTag entities = new ListTag();
            entities.addAll(Arrays.asList(gatekeepers));
            CompoundTag chunk = new CompoundTag();
            chunk.put("Entities", entities);
            chunks.put(pos, chunk);
            touch("entities", TilePos.ofChunk(pos.x, pos.z));
            return this;
        }

        TileLand land() {
            BitSet decided = new BitSet();
            for (Candidate start : starts) if (start.saved()) decided.set(TilePos.slot(start.chunkX(), start.chunkZ()));
            return new TileLand(decided, starts);
        }

        List<Integer> names() throws IOException {
            return Gatekeepers.find(land(), root.resolve("region"), this).land().candidates().stream()
                    .map(Candidate::gatekeeper).toList();
        }

        @Override
        public TileLand scan(TilePos tile) {
            scans++;
            return land();
        }

        @Override
        public Region scanRegion(TilePos tile) { return new Region(scan(tile), MapWitness.surfaceTile(2), new BitSet()); }

        @Override
        public Entities entities() { return this; }

        @Override
        public void synchronize() throws IOException { if (stopped) throw new StorageWait.Stopped(); }

        @Override
        public List<CompoundTag> read(List<ChunkPos> asked) throws Unreadable {
            reads++;
            requested.addAll(asked);
            for (ChunkPos pos : asked) {
                check(Files.exists(root.resolve("entities").resolve(TilePos.ofChunk(pos.x, pos.z).regionFile())),
                        "a missing entity region must not be asked for: the game would create it");
                if (pos.equals(unreadable)) throw new Unreadable();
            }
            return asked.stream().map(chunks::get).filter(Objects::nonNull).toList();
        }
    }

    private static void refuses(Path root, String why, Consumer<CompoundTag> change) throws IOException {
        CompoundTag entity = strantran();
        change.accept(entity);
        check(new Save(root, PORTAL).put(BESIDE, entity).names().equals(List.of(0)), "no name for a Gatekeeper with " + why);
    }

    private static void names(Path root) throws IOException {
        Save absent = new Save(root.resolve("none"), PORTAL);
        check(absent.names().equals(List.of(0)) && absent.reads == 0, "absent entity regions need no reads and name nobody");
        check(new Save(root, PORTAL).put(BESIDE, strantran()).names().equals(List.of(4)),
                "a Gatekeeper saved with a neighbouring chunk names the portal its origin is in");
        check(new Save(root, PORTAL).put(BESIDE, gatekeeper("LeoMC4096", 54.5, 90, 29.5)).names().equals(List.of(1))
                && new Save(root, PORTAL).put(BESIDE, legacy("BrainCrash_mgm")).names().equals(List.of(18)),
                "the first and last names keep their numbers, and the older origin fields are read");

        refuses(root, "another entity's type", entity -> entity.putString("id", "eternal_starlight:starlight_golem"));
        refuses(root, "no name", entity -> entity.remove("gatekeeper_name"));
        refuses(root, "a name that is not text", entity -> entity.putInt("gatekeeper_name", 4));
        refuses(root, "a name in other case", entity -> entity.putString("gatekeeper_name", "strantran"));
        refuses(root, "a name from a data pack", entity -> entity.putString("gatekeeper_name", "Someone"));
        refuses(root, "only a name tag", entity -> {
            entity.putString("gatekeeper_name", "");
            entity.putString("CustomName", "\"Strantran\"");
        });
        refuses(root, "no origin", entity -> {
            entity.remove("initial_pos");
            entity.put("Pos", initial(54.5, 90, 29.5).get("pos"));
        });
        refuses(root, "an origin in another dimension",
                entity -> entity.getCompound("initial_pos").putString("dimension", "eternal_starlight:starlight"));
        refuses(root, "an origin without a dimension", entity -> entity.getCompound("initial_pos").remove("dimension"));
        refuses(root, "two coordinates", entity -> entity.put("initial_pos", initial(54.5, 90)));
        refuses(root, "a coordinate that is not a number", entity -> entity.put("initial_pos", initial(Double.NaN, 90, 29.5)));
        refuses(root, "coordinates of another type", entity -> {
            ListTag floats = new ListTag();
            for (float coordinate : new float[] {54.5F, 90, 29.5F}) floats.add(FloatTag.valueOf(coordinate));
            entity.getCompound("initial_pos").put("pos", floats);
        });
        refuses(root, "an origin one block past the portal", entity -> entity.put("initial_pos", initial(65, 90, 29.5)));
        refuses(root, "an origin above the portal", entity -> entity.put("initial_pos", initial(54.5, 95, 29.5)));
        refuses(root, "a malformed origin beside the older fields", entity -> {
            entity.merge(legacy("Strantran"));
            entity.putInt("initial_pos", 1);
        });
        refuses(root, "only two of the older fields", entity -> {
            entity.merge(legacy("Strantran"));
            entity.remove("initial_pos");
            entity.remove("initial_y");
        });

        CompoundTag kuLouD = gatekeeper("KuLouD", 54.5, 90, 29.5), unknown = gatekeeper("Someone", 54.5, 90, 29.5);
        check(new Save(root, PORTAL).put(BESIDE, strantran(), strantran()).names().equals(List.of(4)),
                "a Gatekeeper saved twice while it changed chunks still has one name");
        check(new Save(root, PORTAL).put(BESIDE, strantran(), kuLouD).names().equals(List.of(0))
                && new Save(root, PORTAL).put(BESIDE, unknown, strantran()).names().equals(List.of(0)),
                "two Gatekeepers of one portal with different names leave it unnamed");
        check(new Save(root, PORTAL, portal(4, 2, FOREST, BOX)).put(BESIDE, strantran()).names().equals(List.of(0, 0)),
                "an origin inside two portals names neither");
        Candidate east = portal(6, 2, FOREST, new BoundingBox(96, 88, 32, 105, 94, 41));
        ChunkPos eastOnly = new ChunkPos(8, 2);
        Save overlap = new Save(root, PORTAL, east)
                .put(new ChunkPos(6, 2), strantran(), gatekeeper("LeoMC4096", 100.5, 90, 37.5))
                .put(eastOnly, kuLouD);
        check(overlap.names().equals(List.of(4, 1)), "overlapping searches still name each portal from its own chunks and origin");
        check(overlap.requested.stream().distinct().count() == overlap.requested.size(), "overlapping searches read each chunk once");
        overlap.unreadable = eastOnly;
        check(overlap.names().equals(List.of(4, 0)), "an unreadable chunk leaves only the portals that need it unnamed");

        Candidate corner = portal(0, 0, COMMON, new BoundingBox(0, 60, 0, 12, 66, 6));
        check(new Save(root.resolve("corner"), corner).put(new ChunkPos(-1, -1), gatekeeper("KuLouD", 2.5, 62, 3.5))
                .names().equals(List.of(3)), "a Gatekeeper across the corner of a region is found, with no other region there");

        Save other = new Save(root, new Candidate(4, 2, COMMON, PORTAL.layout(), false, false, 5),
                portal(5, 2, "eternal_starlight:golem_forge", BOX),
                new Candidate(6, 2, COMMON, PORTAL.layout(), false, true, 0)).put(BESIDE, strantran());
        check(other.names().equals(List.of(0, 0, 0)) && other.reads == 0,
                "predicted portals, other structures and portals with no blocks are not looked up");
    }

    private static String text(TileLand land) {
        return TileFile.text(land.decided(), land.candidates().stream().map(start -> Prediction.of(start, false, false, false)).toList());
    }

    private static TileLand land(Candidate start) {
        BitSet decided = new BitSet();
        decided.set(TilePos.slot(start.chunkX(), start.chunkZ()));
        return new TileLand(decided, List.of(start));
    }

    private static void rows() {
        String plain = text(land(PORTAL)), named = text(land(PORTAL.withGatekeeper(4)));
        check(plain.endsWith("\tsure\tsaved\t5\n") && named.equals(plain.replace("\tsaved\t", "\tsaved,gatekeeper=4\t")),
                "a known Gatekeeper changes only the reasons");
        for (String text : List.of(plain, named)) {
            check(text.equals(text(TileFile.read(text, TILE))), "rows with and without a name keep their bytes");
        }
        List<Prediction.State> states = new ArrayList<>();
        check(TileFile.pins(named, TILE, (name, state, box) -> {
            check(name.equals(COMMON) && box.equals(BOX), "a name leaves the registry name and the pin alone");
            states.add(state);
        }) && states.equals(List.of(Prediction.State.SURE)), "a named portal is a sure pin");
        for (String wrong : List.of("0", "19", "31", "-4", "+4", "04", "", " 4", "4,tie", "Strantran", "99999999999")) {
            check(TileFile.read(named.replace("gatekeeper=4", "gatekeeper=" + wrong), TILE) == null, "not a Gatekeeper: " + wrong);
        }
        for (String wrong : List.of(named.replace(COMMON, "eternal_starlight:golem_forge"), named.replace("\tsure\t", "\tpossible\t"),
                named.replace("\t5\n", "\t0\n"), named.replaceFirst("#saved .*\n", ""),
                named.replace("saved,gatekeeper=4", "gatekeeper=4"), named.replace("saved,gatekeeper=4", "gatekeeper=4,saved"))) {
            check(TileFile.read(wrong, TILE) == null, "only a sure saved portal has a Gatekeeper");
        }
    }

    private static void refresh(Path root) throws IOException {
        Save save = new Save(root, PORTAL);
        save.touch("region", TILE);
        List<ChunkPos> laidOut = new ArrayList<>();
        BoundingBox elsewhere = new BoundingBox(160, 60, 160, 170, 70, 170);
        Candidate guess = new Candidate(10, 10, "test:guess", new Layout(elsewhere, elsewhere, 1, 1), true, false, -1);
        MapJob.World world = MapWitness.world(root, save, (x, z) -> {
            laidOut.add(new ChunkPos(x, z));
            return x == 10 && z == 10 ? List.of(guess) : List.of();
        }, TerrainWitness::sample, namespace -> null);
        MapStore store = new MapStore(root.resolve("map"));
        RegionStamps regions = new RegionStamps();
        Path tile = store.root().resolve("tiles").resolve(TILE.file()), surface = store.root().resolve("surface").resolve(TILE.file());
        MapJob.generate(() -> world, store, regions, 0, 0, 0, 0, null).run();
        String plain = Files.readString(tile), named = plain.replace("\tsaved\t", "\tsaved,gatekeeper=4\t");
        check(plain.contains("\tsure\tsaved\t") && !named.equals(plain), "the portal is mapped before anyone meets its Gatekeeper");
        laidOut.clear();

        save.put(BESIDE, strantran());
        MapJob.settle(() -> world, store, regions).run();
        check(Files.readString(tile).equals(named) && Files.exists(surface), "an entity write alone adds the name");
        check(save.scans == 1 && laidOut.isEmpty(), "an entity write alone neither scans chunks nor lays any out");
        int reads = save.reads;
        MapJob.settle(() -> world, store, regions).run();
        check(save.reads == reads, "unchanged entity regions are not read again");

        save.touch("region", TILE);
        MapJob.settle(() -> world, store, regions).run();
        check(save.scans == 2 && Files.readString(tile).equals(named), "a chunk write alone keeps the name");

        save.stopped = true;
        save.put(BESIDE);
        MapJob.settle(() -> world, store, regions).run();
        check(Files.readString(tile).equals(named), "a stop while waiting for entities leaves the tile untouched");
        save.stopped = false;
        MapJob.settle(() -> world, store, regions).run();
        check(Files.readString(tile).equals(plain), "a Gatekeeper gone from the save takes its name with it");

        save.put(BESIDE, strantran());
        save.unreadable = BESIDE;
        MapJob.settle(() -> world, store, regions).run();
        check(Files.readString(tile).equals(plain), "an entity chunk that cannot be read names nobody");
        save.unreadable = null;
        MapJob.settle(() -> world, store, regions).run();
        check(Files.readString(tile).equals(named), "an unreadable entity chunk is tried again without another write");
        check(save.scans == 2 && laidOut.isEmpty(), "none of these entity changes scanned chunks");
    }
}
