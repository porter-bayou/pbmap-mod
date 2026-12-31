package contour.structure;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.EmptyPoolElement;
import net.minecraft.world.level.levelgen.structure.pools.LegacySinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import contour.mixin.SinglePoolElementAccess;
import contour.mixin.StructureTemplateAccess;

/**
 * How much a laid-out start is certain to put into the world, where that can be read off without building it.
 *
 * <p>A jigsaw structure can be laid out with nothing to build: its first piece is an anchor that holds only the
 * joint for the next, and the next did not fit. The game records such a start, and locates it, like any other.
 * Only the plainest case is counted: every piece is a pool piece of the game's own class, whose element is the
 * game's own single, legacy single or empty element, and the structure's type adds nothing after its pieces.
 * There the blocks placed are those of the template that survive the element's fixed rules (see {@link #placed}),
 * and a processor of the pack's can only remove or change them. Anything else is not counted, which reads as
 * "builds something". One instance serves one predicting thread.
 */
final class Contents {
    /** {@link #blocks} when it cannot tell. */
    static final int UNKNOWN = -1;
    private static final ClassValue<Boolean> ADDS_AFTER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> owner = type; owner != Structure.class; owner = owner.getSuperclass()) {
                for (var method : owner.getDeclaredMethods()) {
                    if (method.getName().equals("afterPlace")) return true;
                }
            }
            return false;
        }
    };

    private final StructureTemplateManager templates;
    private final Map<StructurePoolElement, Integer> elements = new IdentityHashMap<>();

    Contents(StructureTemplateManager templates) { this.templates = templates; }

    /** Blocks and entities the start's pieces put into the world, or {@link #UNKNOWN}. */
    int blocks(Structure structure, StructureStart start) {
        if (ADDS_AFTER.get(structure.getClass())) return UNKNOWN;
        int total = 0;
        for (StructurePiece piece : start.getPieces()) {
            if (piece.getClass() != PoolElementStructurePiece.class) return UNKNOWN;
            int count = elements.computeIfAbsent(((PoolElementStructurePiece)piece).getElement(), this::blocks);
            if (count == UNKNOWN) return UNKNOWN;
            total += count;
        }
        return total;
    }

    private int blocks(StructurePoolElement element) {
        if (element.getClass() == EmptyPoolElement.class) return 0;
        boolean legacy = element.getClass() == LegacySinglePoolElement.class;
        if (!legacy && element.getClass() != SinglePoolElement.class) return UNKNOWN;
        StructureTemplate template = ((SinglePoolElementAccess)element).contour$template(templates);
        StructureTemplateAccess parts = (StructureTemplateAccess)template;
        int most = 0;
        // The game picks one palette by position; any of them having something is enough to count.
        for (StructureTemplate.Palette palette : parts.contour$palettes()) {
            int placed = 0;
            for (StructureTemplate.StructureBlockInfo block : palette.blocks()) {
                if (placed(block, legacy)) placed++;
            }
            most = Math.max(most, placed);
        }
        List<StructureTemplate.StructureEntityInfo> entities = parts.contour$entities();
        return most + entities.size();
    }

    /**
     * Whether the element's fixed rules leave this block of its template to be set, in the game's order: a single
     * element drops structure blocks and then turns each joint into its final state, which removes it if that is
     * a structure void; a legacy element turns the joints first and drops air and structure blocks last, so a
     * joint that ends as air is dropped too.
     */
    private static boolean placed(StructureTemplate.StructureBlockInfo block, boolean legacy) {
        BlockState state = block.state();
        if (!legacy && state.is(Blocks.STRUCTURE_BLOCK)) return false;
        if (state.is(Blocks.JIGSAW) && block.nbt() != null) {
            try {
                state = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), block.nbt().getString("final_state"), true).blockState();
            } catch (CommandSyntaxException unreadable) {
                // The game fails on such a joint; it is not this count's place to say the piece is empty.
                return true;
            }
            if (state.is(Blocks.STRUCTURE_VOID)) return false;
        }
        return !legacy || !state.is(Blocks.AIR) && !state.is(Blocks.STRUCTURE_BLOCK);
    }
}
