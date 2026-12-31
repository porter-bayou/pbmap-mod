package contour.mixin;

import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(NormalNoise.class)
public interface NormalNoiseAccess {
    @Accessor("first") PerlinNoise contour$first();
    @Accessor("second") PerlinNoise contour$second();
    @Accessor("valueFactor") double contour$valueFactor();
}
