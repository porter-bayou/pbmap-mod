package contour.map;

import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import contour.structure.Candidate;

/** The namespace inventory is fed by normal tile reads and writes, never by presence or a second disk scan. */
final class MapMods {
    static final int MOST_ENTRIES = 512, MOST_NAME_CHARS = 80;
    // Names are Unicode, and JSON escapes can take even more bytes. Leave room for status and presence.
    private static final int MOST_BYTES = MapStore.MOST_STATUS_BYTES / 4;

    private final Map<TilePos, Set<String>> byTile = new HashMap<>();
    private final Set<TilePos> unread = new HashSet<>();
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<String, String> resolved = new HashMap<>();
    private Function<String, String> lookup;
    private Map<String, String> carried = Map.of(), snapshot = Map.of();
    private String stamp;
    private boolean dirty;

    void start(String worldStamp, Set<TilePos> onDisk, Status previous, Function<String, String> resolver) {
        if (previous == null || !worldStamp.equals(stamp)) {
            byTile.clear();
            counts.clear();
            resolved.clear();
            carried = snapshot = previous == null ? Map.of() : previous.mods();
            resolved.putAll(carried); // The stamp covers the loaded mod set and versions.
            stamp = worldStamp;
            dirty = false;
        }
        lookup = resolver;
        var entries = byTile.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (!onDisk.contains(entry.getKey())) {
                entry.getValue().forEach(this::subtract);
                entries.remove();
            }
        }
        unread.clear();
        for (TilePos tile : onDisk) if (!byTile.containsKey(tile)) unread.add(tile);
        dropCarryIfRead();
    }

    boolean needs(TilePos tile) { return !byTile.containsKey(tile); }

    void record(TilePos tile, List<Candidate> rows) {
        Set<String> namespaces = rows.isEmpty() ? Set.of() : new HashSet<>();
        for (Candidate row : rows) {
            String key = row.structure();
            int colon = key.indexOf(':');
            if (colon > 0) namespaces.add(key.substring(0, colon));
        }
        Set<String> previous = byTile.get(tile);
        if (namespaces.equals(previous)) return;
        byTile.put(tile, namespaces);
        if (previous != null) for (String name : previous) if (!namespaces.contains(name)) subtract(name);
        for (String name : namespaces) {
            if ((previous == null || !previous.contains(name)) && counts.merge(name, 1, Integer::sum) == 1
                    && !carried.containsKey(name)) dirty = true;
        }
        if (unread.remove(tile)) dropCarryIfRead();
    }

    void remove(TilePos tile) {
        Set<String> removed = byTile.remove(tile);
        if (removed != null) removed.forEach(this::subtract);
        if (unread.remove(tile)) dropCarryIfRead();
    }

    private void subtract(String name) {
        int remaining = counts.get(name) - 1;
        if (remaining == 0) {
            counts.remove(name);
            if (!carried.containsKey(name)) dirty = true;
        } else counts.put(name, remaining);
    }

    private void dropCarryIfRead() {
        if (!unread.isEmpty() || carried.isEmpty()) return;
        if (!counts.keySet().containsAll(carried.keySet())) dirty = true;
        carried = Map.of();
    }

    Map<String, String> names() {
        if (!dirty) return snapshot;
        Set<String> names = counts.keySet();
        if (!carried.isEmpty()) {
            names = new TreeSet<>(names);
            names.addAll(carried.keySet());
        }
        var display = new LinkedHashMap<String, String>();
        int bytes = 10; // The field name, colon, braces and leading comma.
        for (String name : names) {
            if (!resolved.containsKey(name)) resolved.put(name, displayName(name));
            String label = resolved.get(name);
            if (label == null) continue;
            bytes += name.length() + 3 + (display.isEmpty() ? 0 : 1)
                    + new JsonPrimitive(label).toString().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MOST_BYTES) break;
            display.put(name, label);
            if (display.size() == MOST_ENTRIES) break;
        }
        if (!snapshot.equals(display)) snapshot = Collections.unmodifiableMap(display);
        dirty = false;
        return snapshot;
    }

    private String displayName(String namespace) {
        if (namespace.equals("minecraft")) return "Minecraft";
        try {
            return shorten(lookup.apply(namespace));
        } catch (RuntimeException | LinkageError unavailable) {
            // A broken mod label should not stop the map; cache the miss like an unloaded namespace.
            return null;
        }
    }

    private static String shorten(String label) {
        if (label == null || label.length() <= MOST_NAME_CHARS
                || label.codePointCount(0, label.length()) <= MOST_NAME_CHARS) return label;
        return label.substring(0, label.offsetByCodePoints(0, MOST_NAME_CHARS));
    }
}
