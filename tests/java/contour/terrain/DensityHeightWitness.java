package contour.terrain;

import static contour.Witnesses.check;

import java.util.function.IntToDoubleFunction;
import java.util.function.ToDoubleFunction;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseSettings;

public final class DensityHeightWitness {
    private DensityHeightWitness() {}

    public static void run() {
        IntToDoubleFunction cave = y -> y == 32 || y > 48 ? -1 : 1;
        check(DensityHeight.search(0, 64, 8, 0, 8, cave) == 52,
                "a rising search crosses a single air corner and finds the outer surface");
        check(DensityHeight.search(0, 64, 8, 0, 64, cave) == 52,
                "the falling search interpolates to the same first free block");
        check(DensityHeight.search(0, 64, 8, 0, 8, y -> y < 64 ? 1 : -1) == 60,
                "outside the noise height limit is air");
        check(DensityHeight.search(0, 64, 8, -16, 64, y -> -1) == -16,
                "an empty density column takes the world's minimum, not the noise minimum");
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        columnHeights();
        int origin = TerrainGrid.origin(0);
        int farX = TerrainGrid.block(TerrainGrid.origin(-1), TerrainGrid.HEIGHT_SIZE - 1);
        int farZ = TerrainGrid.block(origin, TerrainGrid.HEIGHT_SIZE - 1);
        var vertical = new CountedDensity(point -> point.blockZ() == farZ || point.blockY() < 48 ? 1 : -1);
        var horizontal = new CountedDensity(point -> 0);
        var once = DensityFunctions.cacheOnce(vertical);
        var flat = DensityFunctions.flatCache(horizontal);
        var twoD = DensityFunctions.cache2d(horizontal);
        var graph = DensityFunctions.add(DensityFunctions.add(once, once),
                DensityFunctions.add(DensityFunctions.add(flat, flat), DensityFunctions.add(twoD, twoD)));
        var height = new DensityHeight(graph, NoiseSettings.create(0, 64, 2, 2), 0);

        check(height.at(farX, farZ, height.top()) == 64 && height.evaluations == 1,
                "the west tile's far corner uses only its solid top sample");
        check(vertical.calls == 1 && horizontal.calls == 2,
                "each shared cache marker computes its child only once for the top sample");

        height.evaluations = 0;
        check(height.at(origin, origin, height.top()) == 44 && height.evaluations == 4,
                "the next tile starts with a fresh top sample even after resetting the evaluation count");
        check(vertical.calls == 5 && horizontal.calls == 4,
                "cache_once computes once per corner while horizontal caches compute once per column");
        System.out.println("Density cache witnesses passed");
    }

    private static void columnHeights() {
        var settings = NoiseSettings.create(-16, 32, 1, 2);
        BlockState[] blocks = new BlockState[32];
        java.util.Arrays.fill(blocks, Blocks.AIR.defaultBlockState());
        blocks[0] = Blocks.STONE.defaultBlockState();
        blocks[12] = blocks[31] = Blocks.WATER.defaultBlockState();
        var column = new NoiseColumn(-16, blocks);
        check(HeightShare.scan(column, settings, state -> !state.isAir()).orElseThrow() == 16,
                "the highest match returns the first free block");
        check(HeightShare.scan(column, settings, state -> state.is(Blocks.STONE)).orElseThrow() == -15,
                "a different predicate can reach the lowest block");
        check(HeightShare.scan(column, settings, state -> state.is(Blocks.DIRT)).isEmpty(),
                "no matching block leaves the build-height fallback to getBaseHeight");
    }

    private static final class CountedDensity implements DensityFunction.SimpleFunction {
        private final ToDoubleFunction<FunctionContext> value;
        private int calls;

        private CountedDensity(ToDoubleFunction<FunctionContext> value) {
            this.value = value;
        }

        @Override public double compute(FunctionContext point) {
            calls++;
            return value.applyAsDouble(point);
        }

        @Override public double minValue() { return -1; }
        @Override public double maxValue() { return 1; }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            throw new UnsupportedOperationException();
        }
    }
}
