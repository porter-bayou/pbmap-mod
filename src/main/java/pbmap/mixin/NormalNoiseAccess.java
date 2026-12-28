package pbmap.mixin;

import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NormalNoise.class)
public interface NormalNoiseAccess {
    @Accessor("first") PerlinNoise pbmap$first();
    @Accessor("second") PerlinNoise pbmap$second();
    @Accessor("valueFactor") double pbmap$valueFactor();
}
