package contour.terrain;

import java.util.HashMap;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

/** One worker's evaluation point. Only the graph builder retains the marker interning table. */
final class DensityCache {
    private static final Class<?> MARKER = DensityFunctions.cacheOnce(DensityFunctions.zero()).getClass();
    private static final KeyDispatchDataCodec<? extends DensityFunction> FLAT =
            DensityFunctions.flatCache(DensityFunctions.zero()).codec();
    private static final KeyDispatchDataCodec<? extends DensityFunction> TWO_D =
            DensityFunctions.cache2d(DensityFunctions.zero()).codec();
    private static final KeyDispatchDataCodec<? extends DensityFunction> ONCE =
            DensityFunctions.cacheOnce(DensityFunctions.zero()).codec();
    private DensityFunction.FunctionContext active;
    private long epoch;

    void begin(DensityFunction.FunctionContext point) {
        active = point;
        epoch++;
    }

    void sample(DensityFunction.SinglePointContext point) {
        if (active != point) begin(point);
    }

    DensityFunction.Visitor visitor(boolean unwrapHolders) {
        var caches = new HashMap<DensityFunction, DensityFunction>();
        return function -> {
            if (unwrapHolders && function instanceof DensityFunctions.HolderHolder holder) return holder.function().value();
            if (function.getClass() != MARKER) return function;
            var marker = (DensityFunctions.MarkerOrMarked)function;
            var codec = marker.codec();
            if (codec != ONCE && codec != FLAT && codec != TWO_D) return marker.wrapped();
            return caches.computeIfAbsent(marker, key -> new Cached(marker.wrapped(), codec));
        };
    }

    static DensityFunction strip(DensityFunction function) {
        if (function instanceof DensityFunctions.HolderHolder holder) return holder.function().value();
        if (function.getClass() == MARKER) return ((DensityFunctions.MarkerOrMarked)function).wrapped();
        return function;
    }

    private final class Cached implements DensityFunction.SimpleFunction {
        private final DensityFunction wrapped;
        private final KeyDispatchDataCodec<? extends DensityFunction> codec;
        private long lastEpoch;
        private int x, z;
        private double value;

        Cached(DensityFunction wrapped, KeyDispatchDataCodec<? extends DensityFunction> codec) {
            this.wrapped = wrapped;
            this.codec = codec;
        }

        @Override public double compute(FunctionContext point) {
            if (point != active) return wrapped.compute(point);
            if (codec == ONCE) {
                if (lastEpoch == epoch) return value;
            } else {
                if (lastEpoch != 0 && x == point.blockX() && z == point.blockZ()) return value;
            }
            long current = epoch;
            double computed = wrapped.compute(point);
            if (current == epoch) {
                value = computed;
                lastEpoch = current;
                x = point.blockX();
                z = point.blockZ();
            }
            return computed;
        }

        @Override public double minValue() { return wrapped.minValue(); }
        @Override public double maxValue() { return wrapped.maxValue(); }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { return codec; }
    }
}
