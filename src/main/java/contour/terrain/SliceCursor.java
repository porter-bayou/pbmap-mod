package contour.terrain;

import net.minecraft.world.level.levelgen.DensityFunction;

/** What the mixin adds to {@code NoiseChunk} for the predictor. */
public interface SliceCursor {
    /** Whether the chunk is between walks, so that another can start. */
    boolean contour$idle();
    /**
     * What the chunk's own slice-filling context provider does for an index, with the row and the array index
     * given apart: the chunk becomes the context for that row, and {@code index} is where the value lands.
     */
    DensityFunction.FunctionContext contour$row(int row, int index);
}
