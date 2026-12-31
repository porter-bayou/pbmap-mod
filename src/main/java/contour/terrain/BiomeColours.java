package contour.terrain;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.Optional;
import java.util.function.IntUnaryOperator;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSpecialEffects.GrassColorModifier;

/** Stand-in colours for predicted ground until a pack's colours are measured from real land. */
public final class BiomeColours {
    private static final int LUSH = 0x47CD33, DRY = 0xBFB755, COLD = 0x80B497, SNOW = 0xF0F4F7;

    public record Entry(String name, int land, int water) {}

    enum Tint implements IntUnaryOperator {
        NONE(colour -> colour),
        SWAMP(colour -> 0x6A7039),
        DARK_FOREST(colour -> ((colour & 0xFEFEFE) + 0x28340A) >> 1);

        private final IntUnaryOperator tint;

        Tint(IntUnaryOperator tint) { this.tint = tint; }

        @Override public int applyAsInt(int colour) { return tint.applyAsInt(colour); }
    }

    private final Registry<Biome> registry;
    private final Reference2ObjectOpenHashMap<Biome, Entry> entries = new Reference2ObjectOpenHashMap<>();

    BiomeColours(Registry<Biome> registry) { this.registry = registry; }

    Entry entry(Biome biome) {
        Entry known = entries.get(biome);
        if (known != null) return known;
        var climate = biome.modifiableBiomeInfo().getOriginalBiomeInfo().climateSettings();
        var effects = biome.getSpecialEffects();
        var modifier = effects.getGrassColorModifier();
        IntUnaryOperator tint = modifier == GrassColorModifier.SWAMP ? Tint.SWAMP
                : modifier == GrassColorModifier.DARK_FOREST ? Tint.DARK_FOREST
                : modifier == GrassColorModifier.NONE ? Tint.NONE : colour -> modifier.modifyColor(0, 0, colour);
        int land = land(biome.getBaseTemperature(), climate.downfall(), effects.getGrassColorOverride(), tint);
        Entry made = new Entry(registry.getKey(biome).toString(), land, biome.getWaterColor() & 0xFFFFFF);
        entries.put(biome, made);
        return made;
    }

    static int land(float temperature, float downfall, Optional<Integer> override, IntUnaryOperator tint) {
        int grass = override.isPresent() ? override.get() : grass(temperature, downfall);
        grass = tint.applyAsInt(grass);
        if (temperature < 0.15f) grass = mix(grass, 0.35, SNOW, 0.65, 0, 0);
        return grass & 0xFFFFFF;
    }

    private static int grass(double temperature, double downfall) {
        double t = Math.clamp(temperature, 0, 1), h = Math.clamp(downfall, 0, 1) * t;
        return mix(LUSH, h, DRY, t - h, COLD, 1 - t);
    }

    private static int mix(int a, double wa, int b, double wb, int c, double wc) {
        int rgb = 0;
        for (int shift = 16; shift >= 0; shift -= 8) {
            rgb |= (int)Math.round((a >> shift & 255) * wa + (b >> shift & 255) * wb + (c >> shift & 255) * wc) << shift;
        }
        return rgb;
    }
}
