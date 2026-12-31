package contour.map;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.terrain.TerrainSampler;
import contour.terrain.TerrainTile;

/** One search's plan and observed matches. Later squares can change a previously written structure's verdict. */
final class MapFind {
    enum Kind {
        STRUCTURE("structure"), BIOME("biome");
        final String wire;
        Kind(String wire) { this.wire = wire; }
    }

    record Query(Kind kind, String name, boolean sure) {}
    record Hit(int x, int z, boolean sure) { String state() { return sure ? "sure" : "possible"; } }
    record Progress(Query query, Hit found) {
        Progress withoutHit() { return found == null ? this : new Progress(query, null); }
    }

    private record Ranked(TilePos tile, Hit hit, long distance) implements Comparable<Ranked> {
        @Override public int compareTo(Ranked other) {
            int cmp = Long.compare(distance, other.distance);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(hit.z, other.hit.z);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(hit.x, other.hit.x);
            if (cmp != 0) return cmp;
            cmp = Boolean.compare(!hit.sure, !other.hit.sure);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(tile.z(), other.tile.z());
            return cmp != 0 ? cmp : Integer.compare(tile.x(), other.tile.x());
        }
    }

    private record Step(TilePos tile, long distance) implements Comparable<Step> {
        @Override public int compareTo(Step other) {
            int cmp = Long.compare(distance, other.distance);
            if (cmp != 0) return cmp;
            cmp = Integer.compare(tile.z(), other.tile.z());
            return cmp != 0 ? cmp : Integer.compare(tile.x(), other.tile.x());
        }
    }

    private static final int CORNER_LIMIT = 999_999_999;
    private static final int MIN_TILE = Math.floorDiv(-MapCommand.FARTHEST, TilePos.BLOCKS);
    private static final int MAX_TILE = Math.floorDiv(MapCommand.FARTHEST, TilePos.BLOCKS);

    private final Query query;
    private final int x, z;
    private final Map<TilePos, Ranked> bySquare = new HashMap<>();
    private final TreeSet<Ranked> closest = new TreeSet<>();
    private long margin;
    private int done;

    MapFind(Query query, int x, int z) {
        this.query = query;
        this.x = x;
        this.z = z;
        margin = query.kind == Kind.STRUCTURE ? 144 : 0;
    }

    Progress progress() { return new Progress(query, closest.isEmpty() ? null : closest.first().hit); }

    boolean biome() { return query.kind == Kind.BIOME; }

    int done() { return done; }

    void committed(TilePos tile, TerrainTile terrain) {
        done++;
        if (biome()) terrain(tile, terrain);
    }

    /** A rejected structures file does not establish mapped land. A missing overlay does not invalidate it. */
    boolean read(MapStore store, TilePos tile) throws IOException {
        String rows = store.structureRows(tile);
        boolean valid;
        if (biome()) {
            valid = TileFile.valid(rows, tile);
            if (valid && (closest.isEmpty() || squareDistance(tile, x, z, 0) <= closest.first().distance)) {
                terrain(tile, store.terrain(tile, query.name));
            }
        } else {
            Square scan = new Square(tile);
            valid = TileFile.pins(rows, tile, scan);
            if (valid) scan.use();
        }
        if (!valid) removed(tile);
        return valid;
    }

    /** Called only after these exact rows have been committed to the map, including neighbours rejudged by the atlas. */
    void written(TilePos tile, List<Prediction> predictions) {
        if (query.kind != Kind.STRUCTURE) return;
        Square scan = new Square(tile);
        for (Prediction row : predictions) scan.add(row.structure(), row.state(), row.layout().pieceBox());
        scan.use();
    }

    void removed(TilePos tile) { replace(tile, null); }

    private final class Square implements TileFile.Pins {
        private final TilePos tile;
        private Ranked best;
        private long observed;

        Square(TilePos tile) { this.tile = tile; }

        @Override
        public void add(String name, Prediction.State state, BoundingBox box) {
            // Round like the dashboard; use long so even an unrenderable pin can widen the working bound.
            int x1 = box.minX(), z1 = box.minZ(), x2 = box.maxX(), z2 = box.maxZ();
            int mx = (int)Math.floorDiv((long)x1 + x2 + 1, 2), mz = (int)Math.floorDiv((long)z1 + z2 + 1, 2);
            observed = Math.max(observed, Math.max(outside(tile.x(), mx), outside(tile.z(), mz)));
            if (state == Prediction.State.EMPTY || query.sure && state != Prediction.State.SURE
                    || !query.name.equals(name) || x1 < -CORNER_LIMIT || z1 < -CORNER_LIMIT
                    || x2 > CORNER_LIMIT || z2 > CORNER_LIMIT) return;
            best = better(tile, mx, mz, state == Prediction.State.SURE, best);
        }

        void use() {
            margin = Math.max(margin, observed);
            replace(tile, best);
        }
    }

    void terrain(TilePos tile, TerrainTile terrain) {
        Ranked best = null;
        if (terrain != null) {
            int index = 0;
            var names = terrain.biomes();
            while (index < names.size() && !names.get(index).name().equals(query.name)) index++;
            if (index < names.size()) {
                int startX = tile.x() * TilePos.BLOCKS, startZ = tile.z() * TilePos.BLOCKS;
                short[] cells = terrain.biome();
                for (int i = 0; i < cells.length; i++) {
                    if (Short.toUnsignedInt(cells[i]) == index) {
                        int cx = startX + 4 * (i % TerrainSampler.SIZE) + 2, cz = startZ + 4 * (i / TerrainSampler.SIZE) + 2;
                        best = better(tile, cx, cz, true, best);
                    }
                }
            }
        }
        replace(tile, best);
    }

    private Ranked better(TilePos tile, int bx, int bz, boolean sure, Ranked best) {
        long dx = (long)bx - x, dz = (long)bz - z, score = dx * dx + dz * dz;
        if (best != null && score > best.distance) return best;
        Ranked candidate = new Ranked(tile, new Hit(bx, bz, sure), score);
        return best == null || candidate.compareTo(best) < 0 ? candidate : best;
    }

    private void replace(TilePos tile, Ranked best) {
        Ranked previous = best == null ? bySquare.remove(tile) : bySquare.put(tile, best);
        if (previous != null) closest.remove(previous);
        if (best != null) closest.add(best);
    }

    /** Nearest first by the unwidened square; each square can be reached through strictly nearer squares. */
    static List<TilePos> plan(int x, int z, Set<TilePos> mapped) {
        int count = Math.min(MapJobs.MOST_TILES, MapJobs.MOST_STORED_TILES - mapped.size());
        if (count <= 0) return List.of();
        PriorityQueue<Step> frontier = new PriorityQueue<>();
        Set<TilePos> queued = new HashSet<>();
        enqueue(frontier, queued, origin(x, z), x, z);
        List<TilePos> plan = new ArrayList<>(count);
        while (plan.size() < count && !frontier.isEmpty()) {
            TilePos tile = frontier.remove().tile;
            if (!mapped.contains(tile)) plan.add(tile);
            if (plan.size() == count) break;
            enqueue(frontier, queued, new TilePos(tile.x() - 1, tile.z()), x, z);
            enqueue(frontier, queued, new TilePos(tile.x() + 1, tile.z()), x, z);
            enqueue(frontier, queued, new TilePos(tile.x(), tile.z() - 1), x, z);
            enqueue(frontier, queued, new TilePos(tile.x(), tile.z() + 1), x, z);
        }
        return plan;
    }

    private static void enqueue(PriorityQueue<Step> frontier, Set<TilePos> queued, TilePos tile, int x, int z) {
        if (tile.x() >= MIN_TILE && tile.x() <= MAX_TILE && tile.z() >= MIN_TILE && tile.z() <= MAX_TILE && queued.add(tile)) {
            frontier.add(new Step(tile, squareDistance(tile, x, z, 0)));
        }
    }

    static TilePos origin(int x, int z) { return new TilePos(Math.floorDiv(x, TilePos.BLOCKS), Math.floorDiv(z, TilePos.BLOCKS)); }

    static long outside(int tile, int block) {
        long first = (long)tile * TilePos.BLOCKS;
        return Math.max(0, Math.max(first - block, block - (first + TilePos.BLOCKS - 1)));
    }

    static long squareDistance(TilePos tile, int x, int z, long margin) {
        long dx = Math.max(0, outside(tile.x(), x) - margin), dz = Math.max(0, outside(tile.z(), z) - margin);
        return dx * dx + dz * dz;
    }

    /** Widening can change the nearest-square order, so check the entire unvisited suffix, not just the next tile. */
    final class LookAhead {
        private final List<TilePos> plan;
        private final long[] closestSquare;
        private long measuredMargin = -1;

        LookAhead(List<TilePos> plan) {
            this.plan = plan;
            closestSquare = new long[plan.size() + 1];
            closestSquare[plan.size()] = Long.MAX_VALUE;
        }

        boolean canImprove(int from) {
            if (from >= plan.size()) return false;
            if (closest.isEmpty()) return true;
            if (measuredMargin != margin) {
                measuredMargin = margin;
                for (int i = plan.size() - 1; i >= from; i--) {
                    long candidate = squareDistance(plan.get(i), x, z, margin);
                    closestSquare[i] = Math.min(candidate, closestSquare[i + 1]);
                }
            }
            return closestSquare[from] < closest.first().distance;
        }
    }
}
