package contour.map;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;

/** One overworld's search vocabulary. Only the published prefixes are bounded, not command lookup. */
final class MapNames {
    private static final Pattern NAME = Pattern.compile("[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,128}");
    private static final int MOST_NAMES = 8192, MOST_BYTES = 256 << 10;
    private static final String OPEN = "{\"schema\":1,\"structures\":[", JOIN = "],\"biomes\":[", CLOSE = "]}";
    private static final String MORE = ",\"more\":true";

    record Document(byte[] bytes, String sha256) {}

    private final Set<String> structures, biomes;
    private final Document document;

    MapNames(Collection<String> structures, Collection<String> biomes) {
        this.structures = eligible(structures);
        this.biomes = eligible(biomes);
        document = encode(this.structures, this.biomes);
    }

    static MapNames game(ServerLevel level) {
        var chunks = level.getChunkSource();
        var possibleBiomes = chunks.getGenerator().getBiomeSource().possibleBiomes();
        Set<String> biomes = new TreeSet<>(), structures = new TreeSet<>();
        var registries = level.registryAccess();
        var biomeRegistry = registries.registryOrThrow(Registries.BIOME);
        for (var biome : possibleBiomes) addKey(biomes, biome, biomeRegistry);
        if (level.getServer().getWorldData().worldGenOptions().generateStructures()) {
            var structureRegistry = registries.registryOrThrow(Registries.STRUCTURE);
            for (var set : chunks.getGeneratorState().possibleStructureSets()) {
                for (var entry : set.value().structures()) {
                    var structure = entry.structure();
                    // The game's set filter requires any member to match; individual entries must also match.
                    if (structure.value().biomes().stream().anyMatch(possibleBiomes::contains)) {
                        addKey(structures, structure, structureRegistry);
                    }
                }
            }
        }
        return new MapNames(structures, biomes);
    }

    private static <T> void addKey(Set<String> into, Holder<T> value, Registry<T> registry) {
        var name = registry.getKey(value.value());
        if (name != null) into.add(name.toString());
    }

    static boolean valid(String name) { return NAME.matcher(name).matches(); }

    boolean holds(MapFind.Query query) {
        return (query.kind() == MapFind.Kind.BIOME ? biomes : structures).contains(query.name());
    }

    Document document() { return document; }

    private static Set<String> eligible(Collection<String> names) {
        Set<String> sorted = new TreeSet<>();
        for (String name : names) if (valid(name)) sorted.add(name);
        return sorted;
    }

    private static Document encode(Set<String> structures, Set<String> biomes) {
        var starts = prefix(structures);
        var lands = prefix(biomes);
        int bytes = OPEN.length() + JOIN.length() + CLOSE.length() + encodedSize(starts) + encodedSize(lands);
        boolean more = starts.size() < structures.size() || lands.size() < biomes.size() || bytes > MOST_BYTES;
        if (more) bytes += MORE.length();
        while (bytes > MOST_BYTES) bytes -= trim(starts.isEmpty() ? lands : starts);
        StringBuilder json = new StringBuilder(bytes).append(OPEN);
        append(json, starts);
        json.append(JOIN);
        append(json, lands);
        json.append(']');
        if (more) json.append(MORE);
        byte[] data = json.append('}').toString().getBytes(StandardCharsets.UTF_8);
        return new Document(data, Stamp.sha256(data));
    }

    private static List<String> prefix(Set<String> names) {
        List<String> prefix = new ArrayList<>(Math.min(names.size(), MOST_NAMES));
        for (String name : names) {
            if (prefix.size() == MOST_NAMES) break;
            prefix.add(name);
        }
        return prefix;
    }

    private static int encodedSize(List<String> names) {
        int bytes = names.isEmpty() ? 0 : -1;
        for (String name : names) bytes += name.length() + 3;
        return bytes;
    }

    private static int trim(List<String> names) {
        return names.removeLast().length() + (names.isEmpty() ? 2 : 3);
    }

    private static void append(StringBuilder out, List<String> names) {
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) out.append(',');
            out.append('"').append(names.get(i)).append('"');
        }
    }
}
