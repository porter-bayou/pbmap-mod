package contour.regions;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.ModList;

/** The product and lab use the same optional TerraBlender API without linking against a pack jar. */
public final class TerraBlenderBridge {
    private final Class<?> registry, type, region;
    private final Method get, getName;
    private final Map<String, Object> types = new LinkedHashMap<>();

    public static boolean loaded() { return ModList.get().isLoaded("terrablender"); }

    public TerraBlenderBridge() throws ReflectiveOperationException {
        registry = api("Regions");
        type = api("RegionType");
        region = api("Region");
        get = registry.getMethod("get", type);
        getName = region.getMethod("getName");
        for (Object value : type.getEnumConstants()) types.put(((Enum<?>)value).name(), value);
        if (types.isEmpty()) throw new IllegalStateException("no TerraBlender region types");
    }

    private static Class<?> api(String name) throws ClassNotFoundException {
        return Class.forName("terrablender.api." + name, false, TerraBlenderBridge.class.getClassLoader());
    }

    /** The names of each type in biome index order. */
    public Map<String, List<String>> order() throws ReflectiveOperationException {
        Map<String, List<String>> order = new LinkedHashMap<>();
        for (var entry : types.entrySet()) {
            List<?> regions = (List<?>)get.invoke(null, entry.getValue());
            if (regions.isEmpty()) throw new IllegalStateException("no default TerraBlender region for " + entry.getKey());
            List<String> names = new ArrayList<>(regions.size());
            for (Object value : regions) {
                ResourceLocation name = (ResourceLocation)getName.invoke(value);
                if (name.getPath().isEmpty()) throw new IllegalStateException("empty TerraBlender region name");
                names.add(name.toString());
            }
            if (new HashSet<>(names).size() != names.size()) throw new IllegalStateException("duplicate TerraBlender region names");
            order.put(entry.getKey(), List.copyOf(names));
        }
        return order;
    }

    /** Applies complete permutations, with each default fixed at zero, or leaves the starting state intact. */
    public void apply(Map<String, List<String>> wanted) throws ReflectiveOperationException {
        Map<String, List<String>> before = order();
        if (before.equals(wanted)) return;
        if (!wanted.keySet().equals(types.keySet())) throw new IllegalArgumentException("wrong TerraBlender region types");
        for (var entry : before.entrySet()) {
            List<String> names = entry.getValue(), after = wanted.get(entry.getKey());
            if (after.size() != names.size() || !after.getFirst().equals(names.getFirst())
                    || !new HashSet<>(after).equals(new HashSet<>(names))) {
                throw new IllegalArgumentException("not a TerraBlender order for " + entry.getKey());
            }
        }

        Method remove = registry.getMethod("remove", type, ResourceLocation.class);
        Method register = registry.getMethod("register", ResourceLocation.class, region);
        Method getIndex = registry.getMethod("getIndex", type, ResourceLocation.class);
        Field regions = writableMap("regions"), indices = writableMap("indices");
        Map<?, ?> oldRegions = (Map<?, ?>)regions.get(null), oldIndices = (Map<?, ?>)indices.get(null);
        for (var entry : types.entrySet()) {
            Map<?, ?> registered = (Map<?, ?>)oldRegions.get(entry.getValue());
            List<ResourceLocation> names = before.get(entry.getKey()).stream().map(ResourceLocation::parse).toList();
            if (!(registered instanceof LinkedHashMap<?, ?>) || !names.equals(new ArrayList<>(registered.keySet()))) {
                throw new IllegalStateException("TerraBlender registration keys differ from region names for " + entry.getKey());
            }
        }
        // Public mutations can throw after changing a table (including while logging). Apply them to copies
        // of both tables, so rollback restores the whole registry without invoking any failing API again.
        Map<Object, Map<Object, Object>> nextRegions = copy(oldRegions, true), nextIndices = copy(oldIndices, false);
        boolean installedRegions = false, installedIndices = false, complete = false;
        try {
            regions.set(null, nextRegions);
            installedRegions = true;
            indices.set(null, nextIndices);
            installedIndices = true;
            for (var entry : types.entrySet()) {
                List<String> names = before.get(entry.getKey()), after = wanted.get(entry.getKey());
                if (names.equals(after)) continue;
                Object key = entry.getValue();
                Map<?, ?> registered = (Map<?, ?>)oldRegions.get(key);
                for (int i = 1; i < names.size(); i++) remove.invoke(null, key, ResourceLocation.parse(names.get(i)));
                for (int i = 1; i < after.size(); i++) {
                    ResourceLocation id = ResourceLocation.parse(after.get(i));
                    register.invoke(null, id, registered.get(id));
                    if ((int)getIndex.invoke(null, key, id) != i) throw new IllegalStateException("wrong TerraBlender index for " + id);
                }
            }
            if (!wanted.equals(order())) throw new IllegalStateException("TerraBlender region order did not change as requested");
            complete = true;
        } finally {
            if (!complete) {
                try {
                    if (installedIndices) indices.set(null, oldIndices);
                } finally {
                    if (installedRegions) regions.set(null, oldRegions);
                }
            }
        }
    }

    private Field writableMap(String name) throws ReflectiveOperationException {
        Field field = registry.getDeclaredField(name);
        int modifiers = field.getModifiers();
        if (!Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers) || !field.trySetAccessible()) {
            throw new IllegalAccessException("TerraBlender cannot stage " + name);
        }
        return field;
    }

    private static Map<Object, Map<Object, Object>> copy(Map<?, ?> table, boolean ordered) {
        Map<Object, Map<Object, Object>> copy = new HashMap<>();
        table.forEach((key, values) -> copy.put(key, ordered
                ? new LinkedHashMap<>((Map<?, ?>)values) : new HashMap<>((Map<?, ?>)values)));
        return copy;
    }
}
