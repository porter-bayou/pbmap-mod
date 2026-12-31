package contour.terrain;

import static contour.Witnesses.check;

import java.util.List;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.RandomState;

public final class ClimateShareWitness {
    private ClimateShareWitness() {}

    public static void run(RandomState world) {
        sharedRoots();
        audit();
        overworld(world);
        System.out.println("Climate DAG witnesses passed");
    }

    private static void sharedRoots() {
        var offset = new Counted(false);
        var shift = new Counted(false);
        var vertical = new Counted(true);
        var gradient = DensityFunctions.yClampedGradient(-64, 320, 1.5, -1.5);
        var depth = DensityFunctions.add(gradient, offset);
        var sampler = new Climate.Sampler(offset, shift, vertical, DensityFunctions.add(offset, shift),
                depth, DensityFunctions.add(vertical, vertical), List.of());
        var share = new ClimateShare(sampler, null, DensityFunctions.flatCache(offset), DensityFunctions.cache2d(shift),
                DensityFunctions.cacheOnce(vertical),
                DensityFunctions.add(DensityFunctions.flatCache(offset), DensityFunctions.cache2d(shift)),
                DensityFunctions.add(gradient, DensityFunctions.flatCache(offset)),
                DensityFunctions.add(DensityFunctions.cacheOnce(vertical), DensityFunctions.cacheOnce(vertical)));
        check(ClimateShare.active(sampler) == null, "inactive sampler bypasses CSE");
        share.open(null);
        try {
            var foreign = new Climate.Sampler(offset, shift, vertical, sampler.erosion(), depth, sampler.weirdness(), List.of());
            check(ClimateShare.active(foreign) == null && ClimateShare.active(sampler) == share,
                    "equal samplers do not share an evaluation scope");
            for (int y : new int[] {-64, 0, 0, 12, 320}) {
                var point = new SinglePointContext(4, y, -16);
                check(share.mapped(gradient, point) == null, "foreign root bypasses CSE");
                same(share, offset, point, 4.125);
                same(share, shift, point, 4.125);
                same(share, vertical, point, y);
                same(share, sampler.erosion(), point, 8.25);
                same(share, depth, point, gradient.compute(point) + 4.125);
                var once = share.mapped(vertical, point);
                check(once.compute(new SinglePointContext(4, 17, -16)) == 17, "foreign context bypasses cache_once");
                same(share, sampler.weirdness(), point, y + y);
            }
            check(offset.calls == 1 && shift.calls == 1, "horizontal nodes are shared across roots and Y rows");
            check(vertical.calls == 10, "one active and one foreign evaluation per point, even at repeated coordinates");
            same(share, offset, new SinglePointContext(8, 0, -16), 8.125);
            same(share, offset, new SinglePointContext(8, 0, 0), 8.125);
            check(offset.calls == 3, "either horizontal coordinate invalidates the slot");
        } finally {
            share.close();
        }
        check(ClimateShare.active(sampler) == null, "closed scope bypasses CSE");
    }

    private static void audit() {
        var vertical = new Counted(true);
        var zero = DensityFunctions.zero();
        var sampler = new Climate.Sampler(vertical, zero, zero, zero, zero, zero, List.of());
        var stats = new ReuseStats();
        var share = new ClimateShare(sampler, stats, DensityFunctions.flatCache(vertical), zero, zero, zero, zero, zero);
        for (int y : new int[] {4, 8}) {
            var point = new SinglePointContext(0, y, 0);
            share.check(share.mapped(vertical, point), point, vertical.compute(point));
        }
        check(stats.mismatches == 1, "audit catches a falsely horizontal marker on the second row");
    }

    private static void overworld(RandomState random) {
        var sampler = random.sampler();
        var share = new ClimateShare(random, null);
        var inputs = List.of(sampler.temperature(), sampler.humidity(), sampler.continentalness(), sampler.erosion(),
                sampler.depth(), sampler.weirdness());
        for (int x : new int[] {-1024, 0, 4672}) {
            for (int y = -64; y <= 320; y += 4) {
                var point = new SinglePointContext(x, y, 28);
                for (var input : inputs) same(share, input, point, input.compute(point));
            }
        }
    }

    private static void same(ClimateShare share, DensityFunction input, SinglePointContext point, double expected) {
        var mapped = share.mapped(input, point);
        check(mapped != null && Double.doubleToRawLongBits(mapped.compute(point)) == Double.doubleToRawLongBits(expected),
                "climate root must be mapped and bit-exact at " + point);
    }

    private static final class Counted implements DensityFunction.SimpleFunction {
        private final boolean vertical;
        private int calls;

        Counted(boolean vertical) { this.vertical = vertical; }

        @Override public double compute(FunctionContext point) {
            calls++;
            return vertical ? point.blockY() : point.blockX() + 0.125;
        }

        @Override public double minValue() { return -1024; }
        @Override public double maxValue() { return 1024; }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
    }
}
