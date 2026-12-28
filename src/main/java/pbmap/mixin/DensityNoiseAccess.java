package pbmap.mixin;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Noise")
public interface DensityNoiseAccess {
    @Accessor("noise") DensityFunction.NoiseHolder pbmap$noise();
    @Accessor("xzScale") double pbmap$xzScale();
    @Accessor("yScale") double pbmap$yScale();
}
