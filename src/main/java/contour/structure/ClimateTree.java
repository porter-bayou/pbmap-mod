package contour.structure;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.biome.Climate;

/**
 * A copy of one of the game's biome search trees ({@code Climate.RTree}) that answers what the game's own search
 * does not say: every entry that is as near a climate point as the nearest. The game returns one of them, the
 * one the asking thread got last if that is among them, else the first it finds.
 *
 * <p>The tree's node classes are not visible outside the game's package, so the copy is read once per tree by
 * reflection. Nodes are numbered breadth first: a node's children are consecutive, in the game's order.
 */
public final class ClimateTree {
    /** Six climate parameters and the offset, as in {@code Climate.RTree.Node.distance}. */
    public static final int DIMENSIONS = 7;

    private final long[] low, high;
    private final int[] first;
    /** The next node in depth-first order after skipping a node's entire subtree. */
    private final int[] next;
    private final Object[] leaves, values;
    private final Reference2IntOpenHashMap<Object> nodes = new Reference2IntOpenHashMap<>();

    /**
     * @param low    for node n and dimension d, the low end of its box at {@code n * DIMENSIONS + d}
     * @param first  a node's first child, or -1 for a leaf
     * @param leaves the game's leaf object of each leaf node
     */
    ClimateTree(long[] low, long[] high, int[] first, int[] count, Object[] leaves, Object[] values) {
        this.low = low;
        this.high = high;
        this.first = first;
        this.leaves = leaves;
        this.values = values;
        next = new int[first.length];
        next[0] = -1;
        nodes.defaultReturnValue(-1);
        for (int node = 0; node < first.length; node++) {
            int child = first[node];
            if (child < 0) {
                if (leaves[node] != null) nodes.put(leaves[node], node);
            } else {
                int last = child + count[node] - 1;
                for (; child < last; child++) next[child] = child + 1;
                next[last] = next[node];
            }
        }
    }

    private static Field open(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** @param tree a {@code Climate.RTree} */
    public static ClimateTree of(Object tree) {
        try {
            List<Object> nodes = new ArrayList<>();
            nodes.add(open(tree.getClass(), "root").get(tree));
            Field space = open(nodes.get(0).getClass().getSuperclass(), "parameterSpace");
            Class<?> branch = null, leaf = null;
            Field children = null, value = null;
            IntArrayList first = new IntArrayList(), count = new IntArrayList();
            for (int i = 0; i < nodes.size(); i++) {
                Object node = nodes.get(i);
                Class<?> type = node.getClass();
                if (type != branch && type != leaf) {
                    try {
                        children = open(type, "children");
                        branch = type;
                    } catch (NoSuchFieldException none) {
                        value = open(type, "value");
                        leaf = type;
                    }
                }
                if (type == leaf) {
                    first.add(-1);
                    count.add(0);
                } else {
                    Object[] under = (Object[])children.get(node);
                    first.add(nodes.size());
                    count.add(under.length);
                    nodes.addAll(List.of(under));
                }
            }
            int size = nodes.size();
            long[] low = new long[size * DIMENSIONS], high = new long[size * DIMENSIONS];
            Object[] leaves = new Object[size], values = new Object[size];
            for (int i = 0; i < size; i++) {
                Climate.Parameter[] box = (Climate.Parameter[])space.get(nodes.get(i));
                for (int d = 0; d < DIMENSIONS; d++) {
                    low[i * DIMENSIONS + d] = box[d].min();
                    high[i * DIMENSIONS + d] = box[d].max();
                }
                if (first.getInt(i) < 0) {
                    leaves[i] = nodes.get(i);
                    values[i] = value.get(nodes.get(i));
                }
            }
            return new ClimateTree(low, high, first.toIntArray(), count.toIntArray(), leaves, values);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("cannot read the game's biome search tree", failure);
        }
    }

    /** The squared distance from the point to the box, or a partial sum already over the limit. */
    private long distance(int node, long[] target, long limit) {
        long sum = 0;
        for (int d = 0, at = node * DIMENSIONS; d < DIMENSIONS; d++, at++) {
            long over = target[d] - high[at], under = low[at] - target[d];
            long off = over > 0 ? over : Math.max(under, 0);
            sum += off * off;
            if (sum > limit) break;
        }
        return sum;
    }

    /**
     * Fills {@code out} with every leaf as near the point as the nearest, in the order the game's search meets
     * them: the first is what the game returns to a thread that has asked nothing before.
     *
     * @param known a leaf of the game's, or null. It only bounds the search: nothing farther than it needs a look.
     *              The leaf the game's own search ended on is one of the nearest, so it bounds this one tightly
     */
    public void nearest(long[] target, Object known, IntArrayList out) {
        out.clear();
        if (first[0] < 0) {
            out.add(0);
            return;
        }
        int knownNode = nodes.getInt(known);
        long best = knownNode < 0 ? Long.MAX_VALUE : distance(knownNode, target, Long.MAX_VALUE);
        for (int node = first[0]; node >= 0;) {
            long distance = distance(node, target, best);
            if (distance <= best) {
                if (first[node] >= 0) {
                    node = first[node];
                    continue;
                }
                if (distance < best) out.clear();
                best = distance;
                out.add(node);
            }
            node = next[node];
        }
    }

    /**
     * Returns the first nearest leaf in search order.
     *
     * @param known a leaf already known to be nearest, or null if unknown; leaves from another tree are ignored
     */
    int firstNearest(long[] target, Object known) {
        if (first[0] < 0) return 0;
        int knownNode = nodes.getInt(known);
        long limit = knownNode < 0 ? Long.MAX_VALUE : distance(knownNode, target, Long.MAX_VALUE);
        long stop = knownNode < 0 ? 0 : limit;
        int nearest = -1;
        for (int node = first[0]; node >= 0;) {
            long distance = distance(node, target, limit);
            if (distance <= limit) {
                if (first[node] >= 0) {
                    node = first[node];
                    continue;
                }
                if (distance == stop) return node;
                nearest = node;
                limit = distance - 1;
            }
            node = next[node];
        }
        return nearest;
    }

    /** The game's leaf object, which is what its search takes as the thread's last answer. */
    public Object leaf(int node) { return leaves[node]; }

    public Object value(int node) { return values[node]; }
}
