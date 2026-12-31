package contour.terrain;

import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * A context provider for part of a grid-point column: index {@code i} of the array being filled is row
 * {@code first + i} of the column. With {@code first} 0 and a full-length array it is the chunk's own provider.
 */
public final class RowWindow implements DensityFunction.ContextProvider {
    private final SliceCursor chunk;
    public int first;

    public RowWindow(SliceCursor chunk) { this.chunk = chunk; }

    @Override
    public DensityFunction.FunctionContext forIndex(int index) { return chunk.contour$row(first + index, index); }

    @Override
    public void fillAllDirectly(double[] values, DensityFunction function) {
        for (int i = 0; i < values.length; i++) values[i] = function.compute(chunk.contour$row(first + i, i));
    }
}
