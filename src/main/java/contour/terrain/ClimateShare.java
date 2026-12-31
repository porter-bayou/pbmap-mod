package contour.terrain;

import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.RandomState;

/** Prediction-only counterpart of RandomState's marker-stripped climate sampler. */
public final class ClimateShare {
    private static final ThreadLocal<ClimateShare> ACTIVE = new ThreadLocal<>();
    private final DensityCache cache = new DensityCache();
    private final Climate.Sampler sampler;
    private final DensityFunction[] inputs, mapped;
    private final ReuseStats audit;
    private HeightShare planes;

    ClimateShare(RandomState random, ReuseStats audit) {
        this(random.sampler(), audit, random.router().temperature(), random.router().vegetation(),
                random.router().continents(), random.router().erosion(), random.router().depth(), random.router().ridges());
    }

    ClimateShare(Climate.Sampler sampler, ReuseStats audit, DensityFunction... roots) {
        this.sampler = sampler;
        this.audit = audit;
        inputs = new DensityFunction[] {sampler.temperature(), sampler.humidity(), sampler.continentalness(),
                sampler.erosion(), sampler.depth(), sampler.weirdness()};
        mapped = new DensityFunction[inputs.length];
        var visitor = cache.visitor(true);
        for (int i = 0; i < inputs.length; i++) {
            if (inputs[i].equals(roots[i].mapAll(DensityCache::strip))) mapped[i] = roots[i].mapAll(visitor);
            for (int j = 0; j < i; j++) {
                if (inputs[i] == inputs[j] && !roots[i].equals(roots[j])) mapped[i] = mapped[j] = null;
            }
        }
    }

    void open(HeightShare planes) {
        this.planes = planes;
        ACTIVE.set(this);
    }

    void close() {
        ACTIVE.remove();
        planes = null;
    }

    public static ClimateShare active(Climate.Sampler sampler) {
        ClimateShare share = ACTIVE.get();
        if (share == null || share.sampler != sampler || share.planes != null && share.planes.checking) return null;
        return share;
    }

    public HeightShare planes(DensityFunction input) {
        if (planes == null || input == sampler.depth()) return null;
        for (var root : inputs) if (input == root) return planes;
        return null;
    }

    /** Vanilla creates one immutable context per sample and passes it to all six inputs. */
    public DensityFunction mapped(DensityFunction input, DensityFunction.FunctionContext point) {
        if (!(point instanceof DensityFunction.SinglePointContext sample)) return null;
        for (int i = 0; i < inputs.length; i++) {
            if (input == inputs[i]) {
                cache.sample(sample);
                return mapped[i];
            }
        }
        return null;
    }

    public boolean auditing() { return audit != null; }

    public void check(DensityFunction mapped, DensityFunction.FunctionContext point, double truth) {
        if (Double.doubleToRawLongBits(mapped.compute(point)) != Double.doubleToRawLongBits(truth)) audit.mismatches++;
    }
}
