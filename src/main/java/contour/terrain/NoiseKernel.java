package contour.terrain;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import contour.mixin.BlendedNoiseAccess;
import contour.mixin.DensityNoiseAccess;
import contour.mixin.ImprovedNoiseAccess;
import contour.mixin.NormalNoiseAccess;
import contour.mixin.PerlinNoiseAccess;

/** Minecraft 1.21.1 synthesis. Perlin and blended noise iterate the octave array in opposite directions. */
abstract class NoiseKernel {
    static final Class<?> NOISE = DensityFunctions.noise(Holder.direct(new NormalNoise.NoiseParameters(0, 1.0))).getClass();

    interface Fields {
        <T> T view(Class<T> type, Object source);
    }

    abstract void start(int x, int z);
    abstract double sample(int y);

    static NoiseKernel create(DensityFunction source, Fields fields, int[][] gradients) {
        if (source.getClass() == BlendedNoise.class) {
            var noise = fields.view(BlendedNoiseAccess.class, source);
            if (noise == null) return null;
            var main = octaves(noise.contour$mainNoise(), fields, gradients);
            var min = octaves(noise.contour$minLimitNoise(), fields, gradients);
            var max = octaves(noise.contour$maxLimitNoise(), fields, gradients);
            if (main == null || main.length != 8 || min == null || min.length != 16 || max == null || max.length != 16)
                return null;
            return new Blended(noise, main, min, max);
        }
        if (source.getClass() != NOISE) return null;
        var input = fields.view(DensityNoiseAccess.class, source);
        if (input == null) return null;
        var noise = input.contour$noise().noise();
        if (noise == null || noise.getClass() != NormalNoise.class) return null;
        var normal = fields.view(NormalNoiseAccess.class, noise);
        if (normal == null) return null;
        var first = perlin(normal.contour$first(), fields, gradients);
        var second = perlin(normal.contour$second(), fields, gradients);
        if (first == null || second == null) return null;
        return new Normal(input.contour$xzScale(), input.contour$yScale(), normal.contour$valueFactor(), first, second);
    }

    private static Perlin perlin(PerlinNoise noise, Fields fields, int[][] gradients) {
        var octaves = octaves(noise, fields, gradients);
        if (octaves == null) return null;
        var access = fields.view(PerlinNoiseAccess.class, noise);
        if (access.contour$amplitudes().size() != octaves.length) return null;
        return new Perlin(octaves, access.contour$amplitudes(), access.contour$inputFactor(), access.contour$valueFactor());
    }

    private static ImprovedColumn[] octaves(PerlinNoise noise, Fields fields, int[][] gradients) {
        if (noise.getClass() != PerlinNoise.class) return null;
        var access = fields.view(PerlinNoiseAccess.class, noise);
        if (access == null) return null;
        ImprovedNoise[] levels = access.contour$levels();
        var columns = new ImprovedColumn[levels.length];
        for (int i = 0; i < levels.length; i++) {
            if (levels[i] == null) continue;
            var level = fields.view(ImprovedNoiseAccess.class, levels[i]);
            if (level == null) return null;
            columns[i] = new ImprovedColumn(levels[i], level.contour$permutation(), gradients);
        }
        return columns;
    }

    private record Perlin(ImprovedColumn[] levels, DoubleList amplitudes, double inputFactor, double valueFactor) {
        void start(double x, double z) {
            double frequency = inputFactor;
            for (var level : levels) {
                if (level != null) level.start(x * frequency, z * frequency);
                frequency *= 2.0;
            }
        }

        double sample(double y) {
            double sum = 0.0, frequency = inputFactor, value = valueFactor;
            for (int i = 0; i < levels.length; i++) {
                if (levels[i] != null) sum += amplitudes.getDouble(i) * levels[i].sample(y * frequency, 0.0, 0.0) * value;
                frequency *= 2.0;
                value /= 2.0;
            }
            return sum;
        }
    }

    private static final class Normal extends NoiseKernel {
        private static final double SECOND = 1.0181268882175227;
        private final double horizontal, vertical, value;
        private final Perlin first, second;

        Normal(double horizontal, double vertical, double value, Perlin first, Perlin second) {
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.value = value;
            this.first = first;
            this.second = second;
        }

        @Override void start(int x, int z) {
            double u = x * horizontal, v = z * horizontal;
            first.start(u, v);
            second.start(u * SECOND, v * SECOND);
        }

        @Override double sample(int y) {
            double v = y * vertical;
            return (first.sample(v) + second.sample(v * SECOND)) * value;
        }
    }

    static final class Blended extends NoiseKernel {
        private final ImprovedColumn[] main, min, max;
        private final double horizontal, vertical, xzFactor, yFactor, smear;
        private double u, v;
        private boolean minReady, maxReady;

        Blended(BlendedNoiseAccess noise, ImprovedColumn[] main, ImprovedColumn[] min, ImprovedColumn[] max) {
            this.main = main;
            this.min = min;
            this.max = max;
            horizontal = noise.contour$xzMultiplier();
            vertical = noise.contour$yMultiplier();
            xzFactor = noise.contour$xzFactor();
            yFactor = noise.contour$yFactor();
            smear = vertical * noise.contour$smearScaleMultiplier();
        }

        @Override void start(int x, int z) {
            u = x * horizontal;
            v = z * horizontal;
            minReady = maxReady = false;
            start(main, u / xzFactor, v / xzFactor);
        }

        private static void start(ImprovedColumn[] levels, double x, double z) {
            double frequency = 1.0;
            for (int i = levels.length - 1; i >= 0; i--) {
                if (levels[i] != null) levels[i].start(x * frequency, z * frequency);
                frequency /= 2.0;
            }
        }

        private static double sum(ImprovedColumn[] levels, double y, double smear) {
            double total = 0.0, frequency = 1.0;
            for (int i = levels.length - 1; i >= 0; i--) {
                if (levels[i] != null) {
                    double raw = y * frequency;
                    total += levels[i].sample(raw, smear * frequency, raw) / frequency;
                }
                frequency /= 2.0;
            }
            return total;
        }

        double selector(int y) {
            return (sum(main, y * vertical / yFactor, smear / yFactor) / 10.0 + 1.0) / 2.0;
        }

        @Override double sample(int y) {
            double t = selector(y);
            double low = 0.0, high = 0.0;
            if (!(t >= 1.0)) {
                if (!minReady) {
                    start(min, u, v);
                    minReady = true;
                }
                low = sum(min, y * vertical, smear);
            }
            if (!(t <= 0.0)) {
                if (!maxReady) {
                    start(max, u, v);
                    maxReady = true;
                }
                high = sum(max, y * vertical, smear);
            }
            return Mth.clampedLerp(low / 512.0, high / 512.0, t) / 128.0;
        }
    }
}
