package contour.mixin;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Noise")
public interface DensityNoiseAccess {
    @Accessor("noise") DensityFunction.NoiseHolder contour$noise();
    @Accessor("xzScale") double contour$xzScale();
    @Accessor("yScale") double contour$yScale();
}
