package pbmap.mixin;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PerlinNoise.class)
public interface PerlinNoiseAccess {
    @Accessor("noiseLevels") ImprovedNoise[] pbmap$levels();
    @Accessor("amplitudes") DoubleList pbmap$amplitudes();
    @Accessor("lowestFreqInputFactor") double pbmap$inputFactor();
    @Accessor("lowestFreqValueFactor") double pbmap$valueFactor();
}
