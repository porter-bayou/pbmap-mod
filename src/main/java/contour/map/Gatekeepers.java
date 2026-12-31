package contour.map;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec3;
import contour.structure.Candidate;

/**
 * Names a saved Eternal Starlight portal after the saved Gatekeeper that its own spawner made. A Gatekeeper walks,
 * so what ties it to a portal is the origin it remembers, never where it stands.
 */
final class Gatekeepers {
    private static final Set<String> PORTALS = Set.of("eternal_starlight:portal_ruins_cold",
            "eternal_starlight:portal_ruins_common", "eternal_starlight:portal_ruins_desert",
            "eternal_starlight:portal_ruins_forest", "eternal_starlight:portal_ruins_jungle");
    /** Tiles and shares hold a name's place in this list, counted from one, so its order is part of both formats. */
    private static final List<String> NAMES = List.of("LeoMC4096", "StarOcean1266", "KuLouD", "Strantran", "Player__7",
            "jiehanlihan", "YaKeLi", "TohokuAlpha", "Prospectus_05", "LitDepus", "Cloud_meow", "shuixingshow",
            "PHVictor", "BrainCrash_Sugar", "BrainCrash_Candy", "KuLouD516", "NUTTAR_7", "BrainCrash_mgm");
    private static final String ENTITY = "eternal_starlight:the_gatekeeper", DIMENSION = "minecraft:overworld";
    /** Chunks around a portal to look in. Out of a fight, a Gatekeeper returns when 15 blocks from its origin. */
    private static final int REACH = 2;

    private Gatekeepers() {}

    /** What looking for the Gatekeepers of a tile's portals came to. */
    sealed interface Names {}

    /** Nothing was written near the portals, so the tile already has their names. */
    record Unchanged() implements Names {}

    /**
     * @param land     the tile's saved starts, with its portals named
     * @param stamps   the entity regions around those portals, taken before reading them
     * @param complete whether every entity chunk could be read; if not, the next refresh must look again
     */
    record Found(TileLand land, Map<TilePos, RegionStamps.Stamp> stamps, boolean complete) implements Names {}

    static boolean valid(String structure, int gatekeeper) {
        return gatekeeper >= 1 && gatekeeper <= NAMES.size() && PORTALS.contains(structure);
    }

    /** Names the portals of a new scan. */
    static Found find(TileLand saved, Path regions, SavedLand.Entities entities) throws IOException {
        List<Candidate> portals = portals(saved);
        return portals.isEmpty() ? new Found(saved, Map.of(), true)
                : read(saved, portals, stamps(portals, regions, entities), entities);
    }

    /** Names the portals of a tile whose chunks have not changed, unless their entity regions still have the stamps in {@code seen}. */
    static Names refresh(TileLand before, Path regions, SavedLand.Entities entities, Map<TilePos, RegionStamps.Stamp> seen)
            throws IOException {
        List<Candidate> portals = portals(before);
        if (portals.isEmpty()) return new Unchanged();
        Map<TilePos, RegionStamps.Stamp> stamps = stamps(portals, regions, entities);
        return stamps.equals(seen) ? new Unchanged() : read(before.savedOnly(), portals, stamps, entities);
    }

    private static List<Candidate> portals(TileLand land) {
        return land.candidates().stream()
                .filter(start -> start.saved() && start.blocks() != 0 && PORTALS.contains(start.structure())).toList();
    }

    private static Map<TilePos, RegionStamps.Stamp> stamps(List<Candidate> portals, Path regions, SavedLand.Entities entities)
            throws IOException {
        entities.synchronize();
        Path folder = regions.resolveSibling("entities");
        Map<TilePos, RegionStamps.Stamp> stamps = new HashMap<>();
        for (Candidate portal : portals) {
            for (ChunkPos chunk : around(portal)) {
                TilePos region = TilePos.ofChunk(chunk.x, chunk.z);
                if (!stamps.containsKey(region)) stamps.put(region, RegionStamps.Stamp.read(folder.resolve(region.regionFile())));
            }
        }
        return stamps;
    }

    private static Found read(TileLand saved, List<Candidate> portals, Map<TilePos, RegionStamps.Stamp> stamps,
                              SavedLand.Entities entities) throws IOException {
        Map<ChunkPos, BitSet> owners = new HashMap<>();
        List<List<CompoundTag>> found = new ArrayList<>(portals.size());
        for (int i = 0; i < portals.size(); i++) {
            found.add(new ArrayList<>());
            for (ChunkPos chunk : around(portals.get(i))) {
                if (stamps.get(TilePos.ofChunk(chunk.x, chunk.z)).exists()) {
                    owners.computeIfAbsent(chunk, ignored -> new BitSet()).set(i);
                }
            }
        }

        // A read fails as a batch, so group only chunks whose failure would affect the same portals.
        Map<BitSet, List<ChunkPos>> batches = new HashMap<>();
        owners.forEach((chunk, nearby) -> batches.computeIfAbsent(nearby, ignored -> new ArrayList<>()).add(chunk));
        BitSet incomplete = new BitSet();
        for (var batch : batches.entrySet()) {
            BitSet nearby = batch.getKey();
            try {
                List<CompoundTag> chunks = entities.read(batch.getValue());
                if (chunks.isEmpty()) continue;
                for (int i = nearby.nextSetBit(0); i >= 0; i = nearby.nextSetBit(i + 1)) found.get(i).addAll(chunks);
            } catch (SavedLand.Unreadable unreadable) {
                incomplete.or(nearby);
            }
        }

        List<Candidate> named = new ArrayList<>(saved.candidates());
        for (int i = 0; i < portals.size(); i++) {
            Candidate portal = portals.get(i);
            int id = incomplete.get(i) ? 0 : gatekeeper(found.get(i), portal, portals);
            named.set(named.indexOf(portal), portal.withGatekeeper(id));
        }
        return new Found(new TileLand(saved.decided(), named), stamps, incomplete.isEmpty());
    }

    private static List<ChunkPos> around(Candidate portal) {
        BoundingBox box = portal.layout().pieceBox();
        List<ChunkPos> chunks = new ArrayList<>();
        for (int z = (box.minZ() >> 4) - REACH; z <= (box.maxZ() >> 4) + REACH; z++) {
            for (int x = (box.minX() >> 4) - REACH; x <= (box.maxX() >> 4) + REACH; x++) chunks.add(new ChunkPos(x, z));
        }
        return chunks;
    }

    /** The one built-in name that every Gatekeeper of this portal has, or 0. */
    private static int gatekeeper(List<CompoundTag> chunks, Candidate portal, List<Candidate> portals) {
        int found = 0;
        for (CompoundTag chunk : chunks) {
            ListTag entities = chunk.getList("Entities", Tag.TAG_COMPOUND);
            for (int i = 0; i < entities.size(); i++) {
                CompoundTag entity = entities.getCompound(i);
                if (!entity.getString("id").equals(ENTITY)) continue;
                Vec3 origin = origin(entity);
                if (origin == null || !holds(portal, origin)) continue;
                int id = NAMES.indexOf(entity.getString("gatekeeper_name")) + 1;
                if (id == 0 || found != 0 && found != id
                        || portals.stream().filter(other -> holds(other, origin)).count() != 1) return 0;
                found = id;
            }
        }
        return found;
    }

    private static Vec3 origin(CompoundTag entity) {
        if (entity.contains("initial_pos")) {
            CompoundTag initial = entity.getCompound("initial_pos");
            ListTag pos = initial.getList("pos", Tag.TAG_DOUBLE);
            return initial.getString("dimension").equals(DIMENSION) && pos.size() == 3
                    ? new Vec3(pos.getDouble(0), pos.getDouble(1), pos.getDouble(2)) : null;
        }
        // Eternal Starlight before 0.6.0.
        return entity.contains("initial_x", Tag.TAG_DOUBLE) && entity.contains("initial_y", Tag.TAG_DOUBLE)
                && entity.contains("initial_z", Tag.TAG_DOUBLE)
                ? new Vec3(entity.getDouble("initial_x"), entity.getDouble("initial_y"), entity.getDouble("initial_z")) : null;
    }

    private static boolean holds(Candidate portal, Vec3 origin) {
        BoundingBox box = portal.layout().pieceBox();
        return origin.x >= box.minX() && origin.x < box.maxX() + 1.0 && origin.y >= box.minY() && origin.y < box.maxY() + 1.0
                && origin.z >= box.minZ() && origin.z < box.maxZ() + 1.0;
    }
}
