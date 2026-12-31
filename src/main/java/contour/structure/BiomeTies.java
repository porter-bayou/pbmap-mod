package contour.structure;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import net.minecraft.world.level.biome.Climate;

/**
 * Settles the biome lookups that have more than one answer while one thread lays out a chunk's structures.
 *
 * <p>The game's biome search starts from the answer the asking thread got last and keeps it when the new point is
 * as near it as any other entry. Where a pack's biomes overlap (in All the Mods 10, cave biomes of several mods,
 * and Ars Elemental's forests over Ars Nouveau's archwood forest), one point so has several answers, and which
 * one a structure's biome test gets depends on what that thread generated before. A prediction cannot know that
 * history. It takes the answer a thread with no history gets unless another answer is preferred. Each run notes
 * the other answers that have not yet been preferred, since a different layout can reach different lookups.
 */
public final class BiomeTies {
    private static final ThreadLocal<BiomeTies> ACTIVE = new ThreadLocal<>();

    private final Set<Object> untried = new LinkedHashSet<>();
    private final Set<Object> tried = new LinkedHashSet<>();
    private final IntArrayList nearest = new IntArrayList();
    private final long[] target = new long[ClimateTree.DIMENSIONS];
    private Object prefer;
    private boolean alternatives;

    /** The watch of this thread's current layout, or null. */
    public static BiomeTies active() { return ACTIVE.get(); }

    /** @param prefer the biome to take wherever it is among the tied, or null to start a new chunk */
    void open(Object prefer) {
        alternatives = true;
        this.prefer = prefer;
        if (prefer == null) tried.clear();
        else tried.add(prefer);
        untried.clear();
        ACTIVE.set(this);
    }

    /** Makes each lookup take its no-history answer, without asking for alternative layouts. */
    public void open() {
        alternatives = false;
        ACTIVE.set(this);
    }

    public void close() { ACTIVE.remove(); }

    /** Biomes passed over at a tied lookup in this run that have not had a run preferring them in this chunk. */
    Set<Object> untried() { return untried; }

    /**
     * Called when the game has searched a tree.
     *
     * @param found the game's leaf the search ended on
     * @return the node to answer with in its place, or -1 to keep it
     */
    public int after(ClimateTree tree, Object found, Climate.TargetPoint point) {
        target[0] = point.temperature();
        target[1] = point.humidity();
        target[2] = point.continentalness();
        target[3] = point.erosion();
        target[4] = point.depth();
        target[5] = point.weirdness();
        return settle(tree, found, target);
    }

    /** {@link #after} for a point as the tree holds it. */
    int settle(ClimateTree tree, Object found, long[] point) {
        if (!alternatives) {
            int take = tree.firstNearest(point, found);
            return tree.leaf(take) == found ? -1 : take;
        }
        tree.nearest(point, found, nearest);
        int take = nearest.getInt(0);
        Object first = tree.value(take);
        boolean differ = false, preferred = first.equals(prefer);
        for (int i = 1; i < nearest.size(); i++) {
            Object value = tree.value(nearest.getInt(i));
            if (value.equals(first)) continue;
            differ = true;
            if (!preferred && value.equals(prefer)) {
                take = nearest.getInt(i);
                preferred = true;
            }
        }
        if (!differ) return -1;
        Object answer = tree.value(take);
        for (int i = preferred ? 0 : 1; i < nearest.size(); i++) {
            Object value = tree.value(nearest.getInt(i));
            if (!value.equals(answer) && !tried.contains(value)) untried.add(value);
        }
        return tree.leaf(take) == found ? -1 : take;
    }
}
