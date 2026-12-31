package contour.terrain;

import java.util.HashMap;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunction.FunctionContext;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import contour.mixin.SimplexNoiseAccess;

/** Worker-owned kernels shared by the equivalent noise leaves rebuilt for each one-cell chunk. */
public final class NoiseColumns {
    private final HashMap<DensityFunction, DensityFunction> leaves = new HashMap<>();
    private final ReuseStats audit;
    private final NoiseKernel.Fields fields;
    private final int[][] gradients;
    private Thread worker;
    private FunctionContext owner;
    private int x, z, depth;
    private long epoch;

    NoiseColumns(ReuseStats audit) {
        this(audit, new NoiseKernel.Fields() {
            @Override public <T> T view(Class<T> type, Object source) {
                return type.isInstance(source) ? type.cast(source) : null;
            }
        }, SimplexNoiseAccess.contour$gradients());
    }

    NoiseColumns(ReuseStats audit, NoiseKernel.Fields fields, int[][] gradients) {
        this.audit = audit;
        this.fields = fields;
        this.gradients = gradients;
    }

    public DensityFunction wrap(DensityFunction source) {
        if (source.getClass() != BlendedNoise.class && source.getClass() != NoiseKernel.NOISE) return source;
        var known = leaves.get(source);
        if (known != null) return known;
        var kernel = NoiseKernel.create(source, fields, gradients);
        DensityFunction leaf = kernel == null ? source : new Leaf(source, kernel);
        leaves.put(source, leaf);
        return leaf;
    }

    public void begin(FunctionContext chunk, int x, int z) {
        if (++depth != 1) return;
        worker = Thread.currentThread();
        owner = chunk;
        this.x = x;
        this.z = z;
        epoch++;
    }

    public void end() {
        if (--depth == 0) {
            owner = null;
            worker = null;
        }
    }

    private final class Leaf implements DensityFunction.SimpleFunction {
        private final DensityFunction source;
        private final NoiseKernel kernel;
        private long prepared;

        Leaf(DensityFunction source, NoiseKernel kernel) {
            this.source = source;
            this.kernel = kernel;
        }

        @Override public double compute(FunctionContext point) {
            if (depth != 1 || point != owner || worker != Thread.currentThread() || point.blockX() != x || point.blockZ() != z)
                return source.compute(point);
            if (prepared != epoch) {
                kernel.start(x, z);
                prepared = epoch;
            }
            double value = kernel.sample(point.blockY());
            if (audit == null) return value;
            double truth = source.compute(point);
            if (Double.doubleToRawLongBits(value) != Double.doubleToRawLongBits(truth)) audit.mismatches++;
            return truth;
        }

        @Override public double minValue() { return source.minValue(); }
        @Override public double maxValue() { return source.maxValue(); }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { return source.codec(); }
    }
}
