package contour.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import contour.structure.StandIn;

@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorMixin {
    /**
     * The one place the game writes a structure start it has laid out. A start laid out for a stand-in chunk is
     * handed to it and goes no further: nothing is written, and what other mods hang on this write (Overlapless
     * redirects it to apply its first-come rule) does not run. Every other chunk passes through untouched.
     */
    @WrapOperation(method = "tryGenerateStructure", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/StructureManager;setStartForStructure(Lnet/minecraft/core/SectionPos;"
            + "Lnet/minecraft/world/level/levelgen/structure/Structure;"
            + "Lnet/minecraft/world/level/levelgen/structure/StructureStart;"
            + "Lnet/minecraft/world/level/chunk/StructureAccess;)V"))
    private void contour$catchStart(StructureManager manager, SectionPos section, Structure structure, StructureStart start,
                                  StructureAccess chunk, Operation<Void> original) {
        if (chunk instanceof StandIn standIn) standIn.caught(structure, start);
        else original.call(manager, section, structure, start, chunk);
    }
}
