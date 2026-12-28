package pbmap.mixin;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BlendedNoise.class)
public interface BlendedNoiseAccess {
    @Accessor("mainNoise") PerlinNoise pbmap$mainNoise();
    @Accessor("minLimitNoise") PerlinNoise pbmap$minLimitNoise();
    @Accessor("maxLimitNoise") PerlinNoise pbmap$maxLimitNoise();
    @Accessor("xzMultiplier") double pbmap$xzMultiplier();
    @Accessor("yMultiplier") double pbmap$yMultiplier();
    @Accessor("xzFactor") double pbmap$xzFactor();
    @Accessor("yFactor") double pbmap$yFactor();
    @Accessor("smearScaleMultiplier") double pbmap$smearScaleMultiplier();
}
