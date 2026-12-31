package contour.regions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.resources.ResourceLocation;

/** World-owned order as plain UTF-8 text, also the canonical input to the map's stamp. */
final class RegionOrderFile {
    private RegionOrderFile() {}

    /** An absent file supplies no saved types; invalid or unreadable files must not be replaced. */
    static Map<String, List<String>> read(Path file, Set<String> types) throws IOException {
        try {
            Map<String, List<String>> order = parse(Files.readString(file), types);
            if (order == null) throw new IOException("invalid region order");
            return order;
        } catch (NoSuchFileException absent) {
            // A dangling symbolic link is still an existing file, not a first start.
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return Map.of();
            throw absent;
        }
    }

    static Map<String, List<String>> parse(String text, Set<String> types) {
        Map<String, Set<String>> parsed = new LinkedHashMap<>();
        Iterator<String> lines = text.lines().iterator();
        while (lines.hasNext()) {
            String line = lines.next();
            int tab = line.indexOf('\t');
            if (tab < 0) return null;
            String type = line.substring(0, tab), name = line.substring(tab + 1);
            if (!types.contains(type)) return null;
            ResourceLocation id = ResourceLocation.tryParse(name);
            if (id == null || id.getPath().isEmpty() || !id.toString().equals(name)) return null;
            if (!parsed.computeIfAbsent(type, unused -> new LinkedHashSet<>()).add(name)) return null;
        }
        Map<String, List<String>> order = new LinkedHashMap<>();
        parsed.forEach((type, names) -> order.put(type, List.copyOf(names)));
        return order;
    }

    /** Sort types, not their lists: only the relative order within each type affects generation. */
    static String text(Map<String, List<String>> order) {
        StringBuilder text = new StringBuilder();
        new TreeMap<>(order).forEach((type, names) -> {
            for (String name : names) text.append(type).append('\t').append(name).append('\n');
        });
        return text.toString();
    }

    static void write(Path file, Map<String, List<String>> order) throws IOException {
        Path partial = file.resolveSibling(file.getFileName() + ".partial");
        Files.deleteIfExists(partial);
        Files.writeString(partial, text(order), StandardOpenOption.CREATE_NEW);
        Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
