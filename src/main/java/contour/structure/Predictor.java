package contour.structure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import contour.terrain.HeightShare;

/**
 * Asks the game which structures would start in a chunk, without creating the chunk. One instance serves one
 * thread.
 */
public final class Predictor {
    /** Biomes a chunk's tied lookups may name before every start of the chunk is simply called tied. */
    private static final int MOST_ALTERNATIVES = 4;

    private final ServerLevel level;
    private final RegistryAccess access;
    private final ChunkGenerator generator;
    private final ChunkGeneratorStructureState state;
    private final StructureManager manager;
    private final StructureTemplateManager templates;
    private final Registry<Biome> biomes;
    private final Registry<Structure> names;
    private final HeightShare share;
    private final BiomeTies ties = new BiomeTies();
    private final CandidateFactory factory;
    private long tiedChunks, repeats;

    /** @param share terrain answers to reuse between this predictor's chunks, or null to compute each one */
    public Predictor(ServerLevel level, HeightShare share) {
        this.level = level;
        this.share = share;
        access = level.registryAccess();
        generator = level.getChunkSource().getGenerator();
        state = level.getChunkSource().getGeneratorState();
        manager = level.structureManager();
        templates = level.getServer().getStructureManager();
        biomes = access.registryOrThrow(Registries.BIOME);
        names = access.registryOrThrow(Registries.STRUCTURE);
        factory = new CandidateFactory(templates);
    }

    /**
     * Every start the game could lay out for the chunk. The game's own step runs, with the arguments
     * {@code ChunkStatusTasks} gives it for a new chunk, so every mod's hook on the way applies; only the write at
     * its end is caught. Mods that veto at that write (Overlapless's first-come rule) are not consulted, so a
     * candidate may be one the world never keeps.
     *
     * <p>Where a biome lookup has several answers, the first run takes a fixed one (see {@link BiomeTies}).
     * Each rerun prefers one biome wherever it ties. It can reach new lookups, whose tied biomes are also
     * queued. A start is marked tied unless every run lays it out the same way; if too many biomes tie,
     * every start found is marked tied. The runs do not test each lookup independently, so a mixture of
     * answers can lay out a start that none of the runs found.
     */
    public List<Candidate> candidates(int x, int z) {
        Map<Structure, StructureStart> first = layOut(x, z, null);
        if (ties.untried().isEmpty()) {
            if (first.isEmpty()) return List.of();
            List<Candidate> plain = new ArrayList<>(first.size());
            first.forEach((structure, start) -> plain.add(candidate(x, z, structure, start, false)));
            return plain;
        }
        tiedChunks++;
        LinkedHashSet<Object> pending = new LinkedHashSet<>(ties.untried());
        List<Map<Structure, StructureStart>> outcomes = new ArrayList<>();
        outcomes.add(first);
        for (int alternatives = 0; alternatives < MOST_ALTERNATIVES && !pending.isEmpty(); alternatives++) {
            Object biome = pending.removeFirst();
            repeats++;
            outcomes.add(layOut(x, z, biome));
            pending.addAll(ties.untried());
        }
        boolean all = !pending.isEmpty();
        // One entry per distinct layout, in the order first laid out, with the number of runs that produced it.
        Map<Candidate, Integer> runs = new LinkedHashMap<>();
        for (Map<Structure, StructureStart> outcome : outcomes) {
            outcome.forEach((structure, start) -> runs.merge(candidate(x, z, structure, start, true), 1, Integer::sum));
        }
        List<Candidate> merged = new ArrayList<>(runs.size());
        for (var entry : runs.entrySet()) {
            Candidate found = entry.getKey();
            boolean tied = all || entry.getValue() < outcomes.size();
            merged.add(tied ? found : new Candidate(x, z, found.structure(), found.layout(), false, false, found.blocks()));
        }
        return merged;
    }

    /** How many chunks this predictor found a lookup with several answers in. */
    public long tiedChunks() { return tiedChunks; }

    /** How many times this predictor laid such a chunk out again. */
    public long repeats() { return repeats; }

    private Candidate candidate(int x, int z, Structure structure, StructureStart start, boolean tied) {
        return factory.predicted(x, z, names.getKey(structure), structure, start, tied);
    }

    /** @param prefer the biome to take wherever a lookup is tied and it is among the answers, or null */
    private Map<Structure, StructureStart> layOut(int x, int z, Object prefer) {
        StandIn chunk = new StandIn(new ChunkPos(x, z), level, biomes);
        ties.open(prefer);
        if (share != null) share.open();
        try {
            generator.createStructures(access, state, manager, chunk, templates);
        } finally {
            if (share != null) share.close();
            ties.close();
        }
        return chunk.starts();
    }
}
