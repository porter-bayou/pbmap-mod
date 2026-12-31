package contour.structure;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.Registry;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * The empty chunk the game's structure step is given while predicting. It never joins the world.
 * {@code ChunkGeneratorMixin} hands it each start the game was about to write.
 */
public final class StandIn extends ProtoChunk {
    private Map<Structure, StructureStart> starts = Map.of();

    StandIn(ChunkPos pos, LevelHeightAccessor level, Registry<Biome> biomes) {
        super(pos, UpgradeData.EMPTY, level, biomes, null);
    }

    public void caught(Structure structure, StructureStart start) {
        if (starts.isEmpty()) starts = new LinkedHashMap<>();
        starts.put(structure, start);
    }

    Map<Structure, StructureStart> starts() { return starts; }
}
