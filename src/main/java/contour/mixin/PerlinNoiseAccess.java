package contour.mixin;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PerlinNoise.class)
public interface PerlinNoiseAccess {
    @Accessor("noiseLevels") ImprovedNoise[] contour$levels();
    @Accessor("amplitudes") DoubleList contour$amplitudes();
    @Accessor("lowestFreqInputFactor") double contour$inputFactor();
    @Accessor("lowestFreqValueFactor") double contour$valueFactor();
}
