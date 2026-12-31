package contour.terrain;

import java.util.LinkedHashMap;
import java.util.Map;

/** What one {@link HeightShare} was asked and could answer from memory. Plain fields: it is written on hot paths. */
public final class ReuseStats {
    public long heightAsks, heightHits, columnAsks, columnHits, cornerAsks, cornerHits, lazyFills, restFills;
    public long surfaceAsks, surfaceHits, planeAsks, planeHits, chunkAsks, chunkHits;
    /** Asks for another world's terrain, which are passed through. */
    public long foreign;
    /** Under audit: reused or staged values that differ from the game's own. */
    public long mismatches;

    public void add(ReuseStats other) {
        heightAsks += other.heightAsks;
        heightHits += other.heightHits;
        columnAsks += other.columnAsks;
        columnHits += other.columnHits;
        cornerAsks += other.cornerAsks;
        cornerHits += other.cornerHits;
        lazyFills += other.lazyFills;
        restFills += other.restFills;
        surfaceAsks += other.surfaceAsks;
        surfaceHits += other.surfaceHits;
        planeAsks += other.planeAsks;
        planeHits += other.planeHits;
        chunkAsks += other.chunkAsks;
        chunkHits += other.chunkHits;
        foreign += other.foreign;
        mismatches += other.mismatches;
    }

    /** Every counter by name. */
    public Map<String, Long> counters() {
        Map<String, Long> counters = new LinkedHashMap<>();
        counters.put("heightAsks", heightAsks);
        counters.put("heightHits", heightHits);
        counters.put("columnAsks", columnAsks);
        counters.put("columnHits", columnHits);
        counters.put("cornerAsks", cornerAsks);
        counters.put("cornerHits", cornerHits);
        counters.put("lazyFills", lazyFills);
        counters.put("restFills", restFills);
        counters.put("surfaceAsks", surfaceAsks);
        counters.put("surfaceHits", surfaceHits);
        counters.put("planeAsks", planeAsks);
        counters.put("planeHits", planeHits);
        counters.put("chunkAsks", chunkAsks);
        counters.put("chunkHits", chunkHits);
        counters.put("foreign", foreign);
        counters.put("mismatches", mismatches);
        return counters;
    }
}
