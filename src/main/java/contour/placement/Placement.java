package contour.placement;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.structure.Candidate;

/**
 * What the first-come rule can do to candidates. The rule drops a structure whose footprint meets one already
 * written, and which of two is written first depends on the order the land generates in. So a candidate whose
 * footprint meets another's may be dropped; one that meets none cannot be, as far as the candidates around it
 * are all known. Saved starts can be met but cannot be dropped.
 */
public final class Placement {
    private Placement() {}

    /** Which land's starts are known, from prediction or the save. */
    public interface Known {
        /** Whether every chunk of the rectangle, inclusive, is known. */
        boolean covers(int chunkX1, int chunkZ1, int chunkX2, int chunkZ2);
    }

    private static Footprint footprint(Candidate candidate) {
        BoundingBox box = candidate.layout().box();
        return Footprint.of(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
    }

    /** For each of the first {@code count} footprints, whether it meets any other footprint in the list. */
    public static boolean[] meeting(List<Footprint> footprints, int count) {
        boolean[] meets = new boolean[count];
        if (count == 0) return meets;

        Long2ObjectOpenHashMap<IntArrayList> columns = new Long2ObjectOpenHashMap<>();
        for (int i = 0, size = footprints.size(); i < size; i++) {
            Footprint box = footprints.get(i);
            boolean own = i < count;
            for (int x = box.chunkX1(); x <= box.chunkX2(); x++) {
                for (int z = box.chunkZ1(); z <= box.chunkZ2(); z++) {
                    long key = (long)x << 32 | z & 0xFFFFFFFFL;
                    IntArrayList sharing = own ? columns.computeIfAbsent(key, unused -> new IntArrayList()) : columns.get(key);
                    if (sharing == null) continue;
                    for (int j = 0, length = sharing.size(); j < length; j++) {
                        int other = sharing.getInt(j);
                        if ((!meets[other] || own && !meets[i]) && box.meets(footprints.get(other))) {
                            meets[other] = true;
                            if (own) meets[i] = true;
                        }
                    }
                    if (own) sharing.add(i);
                }
            }
        }
        return meets;
    }

    /** The longest reach of the candidates from their start chunks, in chunks; 0 for none. */
    public static int reach(List<Candidate> candidates) {
        int reach = 0;
        for (Candidate candidate : candidates) {
            reach = Math.max(reach, footprint(candidate).reach(candidate.chunkX(), candidate.chunkZ()));
        }
        return reach;
    }

    /**
     * Whether a candidate starting in unknown land could meet the footprint unseen. No bound on a structure's
     * size is known, so the longest reach stands in for it: a footprint is at the edge unless the land that far
     * around it is all known.
     */
    public static boolean edge(Footprint box, int reach, Known known) {
        return !known.covers(box.chunkX1() - reach, box.chunkZ1() - reach, box.chunkX2() + reach, box.chunkZ2() + reach);
    }

    /**
     * Says of the first {@code count} candidates what the rule can do to each, given all of them. The others
     * only stand by to be met.
     *
     * @param rule  the server's first-come rule, or null when it has none: then every candidate is written,
     *              whatever it meets
     * @param reach the longest reach to allow for, see {@link #edge}
     */
    public static List<Prediction> judge(List<Candidate> candidates, int count, Overlapless rule, int reach, Known known) {
        List<Prediction> predictions = new ArrayList<>(count);
        if (rule == null || candidates.subList(0, count).stream().allMatch(Candidate::saved)) {
            for (int i = 0; i < count; i++) predictions.add(Prediction.of(candidates.get(i), false, false, false));
            return predictions;
        }
        List<Footprint> footprints = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) footprints.add(footprint(candidate));
        boolean[] meets = meeting(footprints, count);
        for (int i = 0; i < count; i++) {
            Candidate candidate = candidates.get(i);
            predictions.add(candidate.saved() ? Prediction.of(candidate, false, false, false)
                    : Prediction.of(candidate, rule.exempt().contains(candidate.structure()), meets[i],
                            edge(footprints.get(i), reach, known)));
        }
        return predictions;
    }
}
