package contour.structure;

import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/** Measures a start the same way whether it came from the save or from a prediction. One per thread. */
public final class CandidateFactory {
    private final Contents contents;

    public CandidateFactory(StructureTemplateManager templates) { contents = new Contents(templates); }

    public Candidate predicted(int x, int z, ResourceLocation name, Structure structure, StructureStart start,
                               boolean tied) {
        return make(x, z, name, structure, start, Layout.of(start), tied, false);
    }

    public Candidate saved(int x, int z, ResourceLocation name, Structure structure, StructureStart start,
                           CompoundTag tag) throws IOException {
        return make(x, z, name, structure, start, Layout.saved(tag, structure::adjustBoundingBox), false, true);
    }

    private Candidate make(int x, int z, ResourceLocation name, Structure structure, StructureStart start,
                           Layout layout, boolean tied, boolean saved) {
        return new Candidate(x, z, name.toString(), layout, tied, saved, contents.blocks(structure, start));
    }
}
