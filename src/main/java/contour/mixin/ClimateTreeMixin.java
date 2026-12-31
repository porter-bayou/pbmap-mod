package contour.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import contour.structure.BiomeTies;
import contour.structure.ClimateTree;

/**
 * The game's biome search tree. Its class is nested as protected, so it is named by string, and the search's
 * second argument, of a type that cannot be named either, is left out of the handler.
 */
@Mixin(targets = "net.minecraft.world.level.biome.Climate$RTree")
abstract class ClimateTreeMixin {
    @Shadow @Final private ThreadLocal<Object> lastResult;
    @Unique private volatile ClimateTree contour$copy;

    @ModifyReturnValue(method = "search", at = @At("RETURN"))
    private Object contour$ties(Object answer, @Local(argsOnly = true) Climate.TargetPoint point) {
        BiomeTies ties = BiomeTies.active();
        return ties == null ? answer : contour$settle(ties, answer, point);
    }

    @Unique
    private Object contour$settle(BiomeTies ties, Object answer, Climate.TargetPoint point) {
        ClimateTree copy = contour$copy;
        // Two threads may each build a copy; they are equal, and either may be kept.
        if (copy == null) contour$copy = copy = ClimateTree.of(this);
        int take = ties.after(copy, lastResult.get(), point);
        if (take < 0) return answer;
        lastResult.set(copy.leaf(take));
        return copy.value(take);
    }
}
