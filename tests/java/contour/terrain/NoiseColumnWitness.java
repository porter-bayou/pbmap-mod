package contour.terrain;

import static contour.Witnesses.check;

import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.Holder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.spongepowered.asm.mixin.gen.Accessor;
import contour.mixin.ImprovedNoiseAccess;
import contour.mixin.SimplexNoiseAccess;

public final class NoiseColumnWitness {
    private static final int[] AXIS = {0, 4, -12, 8191, -92347, 16777215, 16777216, 16777217, -16777216, -29999984};
    private static final int[] PARTIAL = {248, 256, 264, 248, 248, 0, -8, 8, -64, -56, 320, 16, -1};

    // The named SDK is not woven. Read the fields named by the same getter annotations as production.
    private static final NoiseKernel.Fields FIELDS = new NoiseKernel.Fields() {
        @Override public <T> T view(Class<T> type, Object source) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                var field = source.getClass().getDeclaredField(method.getAnnotation(Accessor.class).value());
                field.setAccessible(true);
                return field.get(source);
            }));
        }
    };

    private NoiseColumnWitness() {}

    public static void run(RandomState world) throws ReflectiveOperationException {
        var getter = SimplexNoiseAccess.class.getDeclaredMethod("contour$gradients");
        var table = SimplexNoise.class.getDeclaredField(getter.getAnnotation(Accessor.class).value());
        table.setAccessible(true);
        int[][] gradients = (int[][])table.get(null);
        var columns = new NoiseColumns(null, FIELDS, gradients);
        var parameters = new NormalNoise.NoiseParameters(-6, 0.25, 0.0, -0.75, 2.5, 0.0, 1.0);
        var unbound = DensityFunctions.noise(Holder.direct(parameters));
        check(columns.wrap(unbound) == unbound, "unbound noise keeps vanilla behavior");
        int selectors = 0;
        for (long seed : new long[] {0L, -1L, 13975268L, Long.MIN_VALUE}) {
            var random = RandomSource.create(seed);
            improved(new ImprovedNoise(random), gradients);
            var normal = NormalNoise.create(random, parameters);
            compare(columns, density(normal, 1.75, 0.0));
            compare(columns, density(normal, 64.0, 0.6666666666666666));
            for (double smear : new double[] {0.0, 8.0}) {
                var blended = new BlendedNoise(random, 0.25, 0.125, 80.0, 160.0, smear);
                compare(columns, blended);
                var kernel = (NoiseKernel.Blended)NoiseKernel.create(blended, FIELDS, gradients);
                for (int x : AXIS) {
                    kernel.start(x, -x);
                    for (int y = -64; y <= 320; y += 8) {
                        double t = kernel.selector(y);
                        if (t < 0) selectors |= 1;
                        if (t > 0 && t < 1) selectors |= 2;
                        if (t > 1) selectors |= 4;
                        same(kernel.sample(y), blended.compute(new DensityFunction.SinglePointContext(x, y, -x)));
                    }
                }
            }
        }
        check(selectors == 7, "both limit skips and the mixed selector must be covered");
        compare(columns, density(world.getOrCreateNoise(Noises.NOODLE_RIDGE_A), 2.6666666666666665, 1.0));
        var cave = density(world.getOrCreateNoise(Noises.CAVE_CHEESE), 1.0, 2.0 / 3.0);
        compare(columns, cave);
        isolation(cave);
        System.out.println("Vertical noise witnesses passed");
    }

    @SuppressWarnings("deprecation")
    private static void improved(ImprovedNoise noise, int[][] gradients) {
        var column = new ImprovedColumn(noise, FIELDS.view(ImprovedNoiseAccess.class, noise).contour$permutation(), gradients);
        for (int x : AXIS) {
            double z = -x + 0.375;
            column.start(x, z);
            for (double y : new double[] {0.75 - noise.yo, 0.5 - noise.yo, -1.25, -1.25, 16777216.0, -16777216.25}) {
                for (double scale : new double[] {0.0, 0.125, 0.37, 8.0}) {
                    for (double max : new double[] {-1.0, 0.0, 0.25, 0.75, 1.0}) {
                        double expected = noise.noise(PerlinNoise.wrap(x), PerlinNoise.wrap(y), PerlinNoise.wrap(z), scale, max);
                        same(column.sample(y, scale, max), expected);
                    }
                }
            }
        }
    }

    private static DensityFunction density(NormalNoise noise, double xz, double y) {
        var input = DensityFunctions.noise(Holder.direct(noise.parameters()), xz, y);
        return input.mapAll(new DensityFunction.Visitor() {
            @Override public DensityFunction apply(DensityFunction function) { return function; }
            @Override public DensityFunction.NoiseHolder visitNoise(DensityFunction.NoiseHolder holder) {
                return new DensityFunction.NoiseHolder(holder.noiseData(), noise);
            }
        });
    }

    private static void compare(NoiseColumns columns, DensityFunction original) {
        var leaf = columns.wrap(original);
        check(leaf != original, "a supported noise leaf must use the column kernel");
        var point = new Point();
        for (int x : AXIS) {
            point.x = x;
            point.z = 12 - x;
            columns.begin(point, point.x, point.z);
            try {
                for (int y : PARTIAL) {
                    point.y = y;
                    same(leaf.compute(point), original.compute(point));
                }
                for (int y = -64; y <= 320; y += 8) {
                    point.y = y;
                    same(leaf.compute(point), original.compute(point));
                }
            } finally {
                columns.end();
            }
        }
    }

    private static void isolation(DensityFunction original) {
        var stats = new ReuseStats();
        var columns = new NoiseColumns(stats, FIELDS, new int[16][3]);
        var leaf = columns.wrap(original);
        var point = new Point();
        var foreign = new Point();
        double truth = original.compute(point);
        check(truth != 0.0, "the deliberately zeroed gradients must disagree");
        same(leaf.compute(point), truth);
        columns.begin(point, 0, 0);
        try {
            same(leaf.compute(foreign), truth);
            same(CompletableFuture.supplyAsync(() -> leaf.compute(point)).join(), truth);
            point.x = 4;
            same(leaf.compute(point), original.compute(point));
            point.x = 0;
            point.z = -4;
            same(leaf.compute(point), original.compute(point));
            point.z = 0;
            columns.begin(foreign, 0, 0);
            try {
                same(leaf.compute(point), truth);
                same(leaf.compute(foreign), truth);
            } finally {
                columns.end();
            }
            check(stats.mismatches == 0, "inactive, nested, foreign and shifted queries bypass the kernel");
            same(leaf.compute(point), truth);
            check(stats.mismatches == 1, "audit detects altered gradients and returns vanilla bits");
        } finally {
            columns.end();
        }
        same(leaf.compute(point), truth);
        check(stats.mismatches == 1, "a closed column never evaluates the kernel");
    }

    private static void same(double actual, double expected) {
        if (Double.doubleToRawLongBits(actual) != Double.doubleToRawLongBits(expected))
            throw new AssertionError("column " + Double.toHexString(actual) + " != vanilla " + Double.toHexString(expected));
    }

    private static final class Point implements DensityFunction.FunctionContext {
        private int x, y, z;
        @Override public int blockX() { return x; }
        @Override public int blockY() { return y; }
        @Override public int blockZ() { return z; }
    }
}
