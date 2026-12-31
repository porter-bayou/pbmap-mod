package contour.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import contour.terrain.ClimateShare;
import contour.terrain.HeightShare;

@Mixin(Climate.Sampler.class)
abstract class ClimateSamplerMixin {
    @WrapOperation(method = "sample", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/DensityFunction;compute("
            + "Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D"))
    private double contour$input(DensityFunction input, DensityFunction.FunctionContext point, Operation<Double> original) {
        ClimateShare share = ClimateShare.active((Climate.Sampler)(Object)this);
        if (share == null) return original.call(input, point);
        DensityFunction mapped = share.mapped(input, point);
        HeightShare planes = share.planes(input);
        if (planes != null) {
            int slot = planes.plane(input, point.blockX(), point.blockZ());
            if (slot >= 0 && !share.auditing()) return planes.plane(slot);
        }
        double value = original.call(mapped == null || share.auditing() ? input : mapped, point);
        if (mapped != null && share.auditing()) share.check(mapped, point, value);
        if (planes != null) planes.plane(input, point.blockX(), point.blockZ(), value);
        return value;
    }
}
