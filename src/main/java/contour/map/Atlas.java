package contour.map;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import contour.Prediction;
import contour.placement.Overlapless;
import contour.placement.Placement;
import contour.structure.Candidate;
import contour.terrain.TerrainTile;

/**
 * Tiles judged against the starts around them. A new tile or a changed saved chunk can change the predicted
 * verdicts in neighbouring tiles, so both are judged again. Only the tiles last used are held in memory.
 */
final class Atlas {
    private static final int MAX_HELD = 512;
    private static final Comparator<TilePos> ROW_ORDER = Comparator.comparingInt(TilePos::z).thenComparingInt(TilePos::x);

    private final MapStore store;
    private final Overlapless rule;
    private final Set<TilePos> known;
    private record Held(TileLand land, String text) {}
    private int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
    private final Map<TilePos, Held> held = new LinkedHashMap<>(128, 0.75f, true) {
        private static final long serialVersionUID = 1L;
        @Override protected boolean removeEldestEntry(Map.Entry<TilePos, Held> eldest) {
            long rows = rule == null ? 1 : 2L * span() + 1;
            return size() > Math.clamp(rows * ((long) maxX - minX + 1L), 128, MAX_HELD);
        }
    };
    private final MapFind find;
    private int reach, writes;

    Atlas(MapStore store, Overlapless rule, int reach, Set<TilePos> known) {
        this(store, rule, reach, known, null);
    }

    Atlas(MapStore store, Overlapless rule, int reach, Set<TilePos> known, MapFind find) {
        this.store = store;
        this.rule = rule;
        this.reach = reach;
        this.known = known;
        this.find = find;
        store.structureCount = known.size();
        for (TilePos tile : known) include(tile);
    }

    private void include(TilePos tile) {
        minX = Math.min(minX, tile.x());
        maxX = Math.max(maxX, tile.x());
    }

    int reach() { return reach; }

    int writes() { return writes; }

    List<TilePos> plan(int x, int z) { return MapFind.plan(x, z, known); }

    boolean known(TilePos tile) { return known.contains(tile); }

    /** How many tiles away a candidate can start and still meet one of a given tile. */
    private int span() { return Math.max(1, (2 * reach + TilePos.CHUNKS - 1) / TilePos.CHUNKS); }

    private boolean covers(int chunkX1, int chunkZ1, int chunkX2, int chunkZ2) {
        TilePos low = TilePos.ofChunk(chunkX1, chunkZ1), high = TilePos.ofChunk(chunkX2, chunkZ2);
        for (int z = low.z(); z <= high.z(); z++) {
            for (int x = low.x(); x <= high.x(); x++) if (!known.contains(new TilePos(x, z))) return false;
        }
        return true;
    }

    @FunctionalInterface
    private interface TileVisit {
        void accept(TilePos tile) throws IOException;
    }

    private void forEachNeighbour(TilePos tile, TileVisit visit) throws IOException {
        int span = span();
        for (int z = tile.z() - span; z <= tile.z() + span; z++) {
            for (int x = tile.x() - span; x <= tile.x() + span; x++) {
                TilePos other = new TilePos(x, z);
                if (!other.equals(tile) && known.contains(other)) visit.accept(other);
            }
        }
    }

    TileLand land(TilePos tile) throws IOException {
        Held entry = load(tile);
        return entry == null ? null : entry.land();
    }

    private Held load(TilePos tile) throws IOException {
        if (!known.contains(tile)) return null;
        Held entry = held.get(tile);
        if (entry != null) return entry;
        String text = store.structureRows(tile);
        TileLand land = text == null ? null : TileFile.read(text, tile);
        if (land == null) {
            store.removeSquare(tile);
            forget(tile);
            return null;
        }
        entry = new Held(land, text);
        held.put(tile, entry);
        if (store.mods().needs(tile)) store.mods().record(tile, land.candidates());
        return entry;
    }

    /** Remove all rejected coverage before judging the squares that could have relied on any of it. */
    void rejectAndRejudge(List<TilePos> rejected) throws IOException {
        for (TilePos tile : rejected) {
            store.removeSquare(tile);
            forget(tile);
        }
        if (rule == null) return; // Without the first-come rule, neighbouring coverage cannot change a verdict.
        Set<TilePos> affected = new HashSet<>();
        for (TilePos tile : rejected) forEachNeighbour(tile, affected::add);
        for (TilePos tile : sorted(affected)) judge(tile);
    }

    private void forget(TilePos tile) {
        if (!known.remove(tile)) return;
        held.remove(tile);
        store.structureCount--;
        store.mods().remove(tile);
        if (find != null) find.removed(tile);
    }

    private void judge(TilePos tile) throws IOException {
        Held entry = load(tile);
        if (entry != null) judge(tile, entry, false, null);
    }

    private void judge(TilePos tile, Held entry, boolean fresh, TerrainTile terrain) throws IOException {
        TileLand own = entry.land();
        List<Candidate> all = own.candidates();
        if (rule != null && !all.stream().allMatch(Candidate::saved)) {
            List<Candidate> nearby = new ArrayList<>(all);
            forEachNeighbour(tile, other -> {
                TileLand around = land(other);
                if (around != null) nearby.addAll(around.candidates());
            });
            all = nearby;
        }
        List<Prediction> rows = Placement.judge(all, own.candidates().size(), rule, reach, this::covers);
        String text = TileFile.text(own.decided(), rows);
        boolean wrote = store.write(tile, text, entry.text());
        if (wrote) writes++;
        if (wrote || held.get(tile) != entry) held.put(tile, new Held(own, text));
        if (fresh) {
            store.structureCount++;
            if (find != null) find.committed(tile, terrain);
        }
        if (wrote && find != null) find.written(tile, rows);
    }

    @FunctionalInterface
    interface BeforeWider {
        void record(int reach) throws IOException;
    }

    /** Brings new and known tiles into line the same way. At the same reach the resulting text is history-independent. */
    void reconcile(TilePos tile, TileLand before, TileLand saved, TileLand.ChunkPredictor predictor,
                   BeforeWider beforeWider, TerrainTile terrain) throws IOException {
        TileLand land = TileLand.reconcile(tile, before, saved, predictor);
        if (land.equals(before)) return;
        int longest = Placement.reach(land.candidates());
        // If cut off after the file is written, the next run must know how far to look.
        if (longest > reach) beforeWider.record(longest);
        add(tile, land, longest, terrain);
    }

    /** Judges an added or changed tile and the tiles its candidates can meet. */
    void add(TilePos tile, TileLand land, int longest, TerrainTile terrain) throws IOException {
        boolean fresh = known.add(tile);
        if (fresh) include(tile);
        Held previous = held.get(tile);
        boolean wider = longest > reach;
        if (wider) reach = longest;
        // The changed tile first: its neighbours' verdicts should refer to what readers already see.
        judge(tile, new Held(land, previous == null ? null : previous.text()), fresh, terrain);
        store.mods().record(tile, land.candidates());
        if (rule == null) return;
        if (wider) judgeAll();
        else forEachNeighbour(tile, this::judge);
    }

    /** Row by row, so that the tiles around each one are still held. */
    List<TilePos> tiles() { return sorted(known); }

    private static List<TilePos> sorted(Collection<TilePos> tiles) {
        List<TilePos> ordered = new ArrayList<>(tiles);
        ordered.sort(ROW_ORDER);
        return ordered;
    }

    /** Judges every tile again: when the reach has grown, and after work that was cut off part way. */
    void judgeAll() throws IOException {
        if (rule != null) for (TilePos tile : tiles()) judge(tile);
    }
}
