package contour.structure;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Set;
import contour.Witnesses;

/** The tie search of {@link ClimateTree} and what {@link BiomeTies} makes of it, on a tree built by hand. */
public final class ClimateTreeWitness {
    private ClimateTreeWitness() {}

    /** One leaf box per row: low and high in the first dimension only; the others are 0 to 0. */
    private static ClimateTree tree(int[] first, int[] count, long[][] box, Object[] values) {
        int nodes = first.length;
        long[] low = new long[nodes * ClimateTree.DIMENSIONS], high = new long[nodes * ClimateTree.DIMENSIONS];
        Object[] leaves = new Object[nodes];
        for (int node = 0; node < nodes; node++) {
            low[node * ClimateTree.DIMENSIONS] = box[node][0];
            high[node * ClimateTree.DIMENSIONS] = box[node][1];
            if (first[node] < 0) leaves[node] = "leaf" + node;
        }
        return new ClimateTree(low, high, first, count, leaves, values);
    }

    public static void run() {
        // Root with two branches. Leaves 3 and 4 overlap on 40..60; leaf 5 is apart; leaf 6 repeats leaf 3's box.
        ClimateTree tree = tree(new int[] {1, 3, 5, -1, -1, -1, -1}, new int[] {2, 2, 2, 0, 0, 0, 0},
                new long[][] {{0, 100}, {0, 80}, {0, 100}, {0, 60}, {40, 80}, {90, 100}, {0, 60}},
                new Object[] {null, null, null, "forest", "jungle", "desert", "forest"});
        long[] point = new long[ClimateTree.DIMENSIONS];
        IntArrayList nearest = new IntArrayList();

        point[0] = 50;
        tree.nearest(point, null, nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(3, 4, 6)), "every box holding the point is found, in search order");
        Witnesses.check(tree.value(nearest.getInt(1)).equals("jungle") && tree.leaf(4).equals("leaf4"), "a found leaf gives its value and the game's leaf");
        Witnesses.check(tree.firstNearest(point, tree.leaf(6)) == nearest.getInt(0), "a known zero-distance tie takes the first leaf");
        // The leaves are known by identity, as the game's are.
        for (Object known : new Object[] {tree.leaf(3), tree.leaf(4), tree.leaf(5), tree.leaf(6), "a leaf of another tree"}) {
            tree.nearest(point, known, nearest);
            Witnesses.check(nearest.equals(IntArrayList.of(3, 4, 6)), "a known leaf does not change what is found: " + known);
        }

        point[0] = 85;
        tree.nearest(point, null, nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(4, 5)), "two boxes equally far from the point tie");
        tree.nearest(point, tree.leaf(5), nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(4, 5)), "a tie is found whole when the known leaf is one side of it");
        Witnesses.check(tree.firstNearest(point, tree.leaf(5)) == nearest.getInt(0), "a known positive-distance tie takes the first leaf");
        Object foreign = new String((String) tree.leaf(3));
        Witnesses.check(tree.firstNearest(point, foreign) == nearest.getInt(0), "an equal but foreign leaf cannot supply a distance");

        point[0] = 95;
        tree.nearest(point, tree.leaf(3), nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(5)), "a nearer box clears the farther ones found before it");

        point[0] = 102;
        tree.nearest(point, null, nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(5)) && tree.firstNearest(point, null) == nearest.getInt(0),
                "without a known distance the search improves a positive candidate");

        point[0] = 50;
        point[1] = 7;
        tree.nearest(point, null, nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(3, 4, 6)), "a distance shared by all in another dimension keeps the tie");

        ClimateTree single = tree(new int[] {-1}, new int[] {0}, new long[][] {{0, 1}}, new Object[] {"plains"});
        single.nearest(point, null, nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(0)) && single.firstNearest(point, null) == nearest.getInt(0),
                "a tree that is one leaf answers with it");

        ClimateTree uneven = tree(new int[] {1, 3, -1, -1, 5, -1}, new int[] {2, 2, 0, 0, 1, 0},
                new long[6][2], new Object[] {null, null, "plains", "forest", null, "jungle"});
        uneven.nearest(point, uneven.leaf(2), nearest);
        Witnesses.check(nearest.equals(IntArrayList.of(3, 5, 2)), "full ties follow depth-first order on an uneven tree");
        Witnesses.check(uneven.firstNearest(point, uneven.leaf(2)) == nearest.getInt(0)
                        && uneven.firstNearest(point, null) == nearest.getInt(0),
                "the first tied leaf follows depth-first order with or without a trusted bound");

        settled(tree);
    }

    private static void settled(ClimateTree tree) {
        BiomeTies ties = new BiomeTies();
        long[] point = new long[ClimateTree.DIMENSIONS];
        try {
            // At 50 the answers are forest (leaves 3 and 6) and jungle (leaf 4).
            point[0] = 50;
            ties.open(null);
            Witnesses.check(ties.settle(tree, tree.leaf(4), point) == 3, "a tie is settled as for a thread with no history");
            Witnesses.check(ties.settle(tree, tree.leaf(3), point) == -1, "the game's answer is kept where it is the settled one");
            Witnesses.check(ties.untried().equals(Set.of("jungle")), "only the answer passed over needs a preferred run");

            ties.open("jungle");
            Witnesses.check(ties.settle(tree, tree.leaf(3), point) == 4, "the preferred answer is taken where it is one of the tied");
            Witnesses.check(ties.untried().equals(Set.of("forest")), "the preferred answer displaces forest, which now needs a run");

            // Only the jungle layout gets as far as 85, where jungle ties with desert.
            point[0] = 85;
            Witnesses.check(ties.settle(tree, tree.leaf(5), point) == 4, "the jungle run prefers jungle at the new lookup");
            Witnesses.check(ties.untried().equals(Set.of("forest", "desert")), "a new tie adds desert for another run");

            ties.open("forest");
            point[0] = 50;
            Witnesses.check(ties.settle(tree, tree.leaf(4), point) == 3 && ties.untried().isEmpty(),
                    "neither the current preference nor a biome preferred earlier needs another run");

            ties.open("desert");
            Witnesses.check(ties.settle(tree, tree.leaf(3), point) == -1 && ties.untried().isEmpty(),
                    "a preference that is not an answer leaves the fixed answer in place");

            ties.open(null);
            Witnesses.check(ties.settle(tree, tree.leaf(3), point) == -1 && ties.untried().equals(Set.of("jungle")),
                    "a new chunk does not inherit the biomes preferred in the previous chunk");

            // At 20 both answers are forest; at 95 there is one.
            ties.open(null);
            point[0] = 20;
            Witnesses.check(ties.settle(tree, tree.leaf(6), point) == -1, "entries that name one biome are no tie");
            point[0] = 95;
            Witnesses.check(ties.settle(tree, tree.leaf(5), point) == -1 && ties.untried().isEmpty(), "a single answer is kept");

            ties.open();
            point[0] = 85;
            Witnesses.check(ties.settle(tree, tree.leaf(5), point) == 4 && ties.untried().isEmpty(),
                    "without alternatives a positive-distance tie takes the no-history answer without queuing another run");
        } finally {
            ties.close();
        }
    }
}
