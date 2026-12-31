package contour.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.OptionalInt;
import java.util.function.Predicate;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import contour.terrain.HeightShare;
import contour.terrain.SliceCursor;

/**
 * {@code iterateNoiseColumn} answers two questions, both functions of the column, the build limits and the world's
 * noise: the height of the first block passing a stop test ({@code getBaseHeight}: no column to fill), and the
 * whole block column ({@code getBaseColumn}: no stop test, returns empty). While predicting, an answer already
 * given is returned instead of recomputed.
 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseBasedChunkGeneratorMixin {
    @Shadow
    private OptionalInt iterateNoiseColumn(LevelHeightAccessor level, RandomState random, int x, int z,
                                           MutableObject<NoiseColumn> column, Predicate<BlockState> stop) {
        throw new AssertionError();
    }

    /**
     * The one-cell chunk an ask builds is origin-bound, so it can serve only its own cell. Under {@code reuse} the
     * next ask in that cell gets the same chunk, with its wrapped functions and aquifer caches. Its slices are
     * filled again, from the remembered grid-point columns.
     */
    @WrapOperation(method = "iterateNoiseColumn", at = @At(value = "NEW", target =
            "(ILnet/minecraft/world/level/levelgen/RandomState;IILnet/minecraft/world/level/levelgen/NoiseSettings;"
            + "Lnet/minecraft/world/level/levelgen/DensityFunctions$BeardifierOrMarker;"
            + "Lnet/minecraft/world/level/levelgen/NoiseGeneratorSettings;"
            + "Lnet/minecraft/world/level/levelgen/Aquifer$FluidPicker;"
            + "Lnet/minecraft/world/level/levelgen/blending/Blender;)Lnet/minecraft/world/level/levelgen/NoiseChunk;"))
    private NoiseChunk contour$sameCell(int cells, RandomState random, int x, int z, NoiseSettings settings,
                                      DensityFunctions.BeardifierOrMarker beardifier, NoiseGeneratorSettings generator,
                                      Aquifer.FluidPicker fluids, Blender blender, Operation<NoiseChunk> original) {
        HeightShare share = HeightShare.active();
        if (share == null || !share.reuse || share.checking || !share.accepts(random, settings)) {
            return original.call(cells, random, x, z, settings, beardifier, generator, fluids, blender);
        }
        NoiseChunk known = share.chunk(x, z);
        if (known != null && ((SliceCursor)(Object)known).contour$idle()) return known;
        NoiseChunk built = original.call(cells, random, x, z, settings, beardifier, generator, fluids, blender);
        share.chunk(x, z, built);
        return built;
    }

    @Inject(method = "iterateNoiseColumn", at = @At("HEAD"), cancellable = true)
    private void contour$known(LevelHeightAccessor level, RandomState random, int x, int z,
                             MutableObject<NoiseColumn> column, Predicate<BlockState> stop,
                             CallbackInfoReturnable<OptionalInt> info) {
        HeightShare share = HeightShare.active();
        if (share == null) return;
        share.whole = column != null;
        if (share.checking || !share.owns((NoiseBasedChunkGenerator)(Object)this)) return;
        if (column == null && stop != null && share.exact) {
            OptionalInt known = share.height(level, random, x, z, stop);
            if (share.audit) return;
            if (known == null && share.columns) known = share.columnHeight(level, random, x, z, stop);
            if (known != null) info.setReturnValue(known);
        } else if (column != null && stop == null && share.columns) {
            NoiseColumn known = share.blocks(level, random, x, z);
            if (known != null && !share.audit) {
                column.setValue(known);
                info.setReturnValue(OptionalInt.empty());
            }
        }
    }

    /** Not reached when the HEAD injection answered. */
    @Inject(method = "iterateNoiseColumn", at = @At("RETURN"))
    private void contour$learn(LevelHeightAccessor level, RandomState random, int x, int z,
                             MutableObject<NoiseColumn> column, Predicate<BlockState> stop,
                             CallbackInfoReturnable<OptionalInt> info) {
        HeightShare share = HeightShare.active();
        if (share == null || share.checking || !share.owns((NoiseBasedChunkGenerator)(Object)this)) return;
        if (column == null && stop != null && share.exact) {
            share.height(level, random, x, z, stop, info.getReturnValue());
        } else if (column != null && stop == null && share.columns && column.getValue() != null) {
            share.blocks(level, random, x, z, column.getValue());
        }
        if (share.audit && share.reuse) contour$audit(share, level, random, x, z, column, stop, info.getReturnValue());
    }

    @Unique
    private void contour$audit(HeightShare share, LevelHeightAccessor level, RandomState random, int x, int z,
                             MutableObject<NoiseColumn> column, Predicate<BlockState> stop, OptionalInt expected) {
        share.checking = true;
        try {
            MutableObject<NoiseColumn> again = column == null ? null : new MutableObject<>();
            // A fresh predicate identity bypasses Tributary's stop-test cache.
            OptionalInt height = iterateNoiseColumn(level, random, x, z, again, stop == null ? null : stop::test);
            if (!height.equals(expected)) share.stats.mismatches++;
            else if (again != null) share.check(column.getValue(), again.getValue());
        } finally {
            share.checking = false;
        }
    }
}
