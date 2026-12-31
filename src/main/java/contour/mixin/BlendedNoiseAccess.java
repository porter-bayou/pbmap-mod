package contour.mixin;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BlendedNoise.class)
public interface BlendedNoiseAccess {
    @Accessor("mainNoise") PerlinNoise contour$mainNoise();
    @Accessor("minLimitNoise") PerlinNoise contour$minLimitNoise();
    @Accessor("maxLimitNoise") PerlinNoise contour$maxLimitNoise();
    @Accessor("xzMultiplier") double contour$xzMultiplier();
    @Accessor("yMultiplier") double contour$yMultiplier();
    @Accessor("xzFactor") double contour$xzFactor();
    @Accessor("yFactor") double contour$yFactor();
    @Accessor("smearScaleMultiplier") double contour$smearScaleMultiplier();
}
