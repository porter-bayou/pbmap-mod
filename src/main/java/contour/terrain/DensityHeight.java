package contour.terrain;

import java.util.function.IntToDoubleFunction;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseSettings;

/** The solid-to-air crossing near the previous column, using only the noise cell's corners. */
final class DensityHeight {
    private final DensityFunction density;
    private final int min, top, step, empty;
    private final Point point = new Point();
    private final DensityCache cache = new DensityCache();
    private final IntToDoubleFunction column = this::at;
    int evaluations;

    DensityHeight(DensityFunction density, NoiseSettings noise, int empty) {
        this.density = density.mapAll(cache.visitor(false));
        min = noise.minY();
        step = noise.getCellHeight();
        top = min + noise.height() / step * step;
        this.empty = empty;
    }

    int top() { return top; }

    int at(int x, int z, int guess) {
        point.x = x;
        point.z = z;
        return search(min, top, step, empty, guess, column);
    }

    static int search(int min, int top, int step, int empty, int guess, IntToDoubleFunction at) {
        if (top == min) return empty;
        int y = Math.min(top, min + (Math.max(guess - min, 0) / step + 2) * step);
        double value = at.applyAsDouble(y);
        if (value > 0) {
            while (y < top) {
                double above = at.applyAsDouble(y + step);
                if (above > 0) {
                    y += step;
                    value = above;
                } else {
                    // Outside the height limit counts as air. Within it, skip isolated air corners.
                    if (y + step == top) return crossing(y, step, value, above);
                    double higher = at.applyAsDouble(y + 2 * step);
                    if (!(higher > 0)) return crossing(y, step, value, above);
                    y += 2 * step;
                    value = higher;
                }
            }
            return top;
        }
        while (y > min) {
            y -= step;
            double below = at.applyAsDouble(y);
            if (below > 0) return crossing(y, step, below, value);
            value = below;
        }
        return empty;
    }

    private double at(int y) {
        point.y = y;
        cache.begin(point);
        evaluations++;
        return density.compute(point);
    }

    private static int crossing(int y, int step, double solid, double air) {
        return y + (int)Math.ceil(step * (solid / (solid - air)));
    }

    private static final class Point implements DensityFunction.FunctionContext {
        private int x, y, z;
        @Override public int blockX() { return x; }
        @Override public int blockY() { return y; }
        @Override public int blockZ() { return z; }
    }
}
