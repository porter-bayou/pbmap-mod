package contour.regions;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Keeps the live default at index zero and restores only regions available in this start. */
record RegionOrder(List<String> names, String action, boolean reorder, boolean write) {
    static RegionOrder plan(List<String> live, List<String> saved) {
        if (saved == null) return new RegionOrder(live, "adopted", false, true);
        if (live.equals(saved)) return new RegionOrder(live, "kept", false, false);
        Set<String> registered = new HashSet<>(live);
        Set<String> ordered = new LinkedHashSet<>();
        ordered.add(live.getFirst());
        for (String name : saved) if (registered.contains(name)) ordered.add(name);
        ordered.addAll(live);
        List<String> names = List.copyOf(ordered);
        boolean reorder = !names.equals(live);
        return new RegionOrder(names, reorder ? "restored" : "kept", reorder, !names.equals(saved));
    }
}
