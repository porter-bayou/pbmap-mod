package contour.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import contour.terrain.HeightShare;

@Mixin(RandomSpreadStructurePlacement.class)
abstract class RandomSpreadMixin {
    @WrapOperation(method = "isPlacementChunk", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/structure/placement/RandomSpreadStructurePlacement;"
            + "getPotentialStructureChunk(JII)Lnet/minecraft/world/level/ChunkPos;"))
    private ChunkPos contour$candidate(RandomSpreadStructurePlacement placement, long seed, int x, int z,
                                     Operation<ChunkPos> original) {
        return HeightShare.potential(placement, seed, x, z, original);
    }
}
