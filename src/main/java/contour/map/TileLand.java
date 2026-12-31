package contour.map;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import contour.Area;
import contour.structure.Candidate;

/** The starts of a tile and which chunks came from the save, even when they held no starts. */
record TileLand(BitSet decided, List<Candidate> candidates) {
    private static final Comparator<Candidate> BY_NAME = Comparator.comparing(Candidate::structure);
    static final TileLand EMPTY = new TileLand(new BitSet(), List.of());

    @FunctionalInterface
    interface ChunkPredictor {
        List<Candidate> candidates(int x, int z);
    }

    /** Only what came from the save, as a scan of the same chunks gives it. */
    TileLand savedOnly() { return new TileLand(decided, candidates.stream().filter(Candidate::saved).toList()); }

    /** Saved chunks replace their old rows; predict only where neither storage nor the old file has an answer. */
    static TileLand reconcile(TilePos tile, TileLand before, TileLand saved, ChunkPredictor predictor) {
        Int2ObjectOpenHashMap<List<Candidate>> kept = new Int2ObjectOpenHashMap<>();
        if (before != null) {
            for (Candidate candidate : before.candidates) {
                int slot = TilePos.slot(candidate.chunkX(), candidate.chunkZ());
                if (!candidate.saved() && !saved.decided.get(slot)) append(kept, slot, candidate);
            }
        }
        for (Candidate candidate : saved.candidates) {
            append(kept, TilePos.slot(candidate.chunkX(), candidate.chunkZ()), candidate);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Area part : tile.area().tiles()) {
            for (int z = part.z1(); z <= part.z2(); z++) {
                for (int x = part.x1(); x <= part.x2(); x++) {
                    int slot = TilePos.slot(x, z);
                    List<Candidate> rows = kept.get(slot);
                    if (rows != null) {
                        if (saved.decided.get(slot) && rows.size() > 1) rows.sort(BY_NAME);
                        candidates.addAll(rows);
                    } else if (!saved.decided.get(slot) && (before == null || before.decided.get(slot))) {
                        candidates.addAll(predictor.candidates(x, z));
                    }
                }
            }
        }
        return new TileLand(saved.decided, candidates);
    }

    private static void append(Int2ObjectOpenHashMap<List<Candidate>> chunks, int slot, Candidate candidate) {
        chunks.computeIfAbsent(slot, unused -> new ArrayList<>()).add(candidate);
    }
}
