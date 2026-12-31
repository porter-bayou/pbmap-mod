package contour.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import contour.terrain.HeightShare;
import contour.terrain.RowWindow;
import contour.terrain.SliceCursor;

/**
 * A {@code NoiseChunk} built for a height question has no structure terrain (its beardifier is the marker, whose
 * range is exactly zero; the class is not visible from here) and no blending with old chunks, so what it computes
 * at a position is the same in every such chunk of the world. One built while predicting joins the active
 * {@link HeightShare} and takes its grid-point columns and preliminary surface levels from there. Chunks built for
 * real generation never join.
 */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkMixin implements SliceCursor {
    @Shadow @Final List<NoiseChunk.NoiseInterpolator> interpolators;
    @Shadow @Final int cellCountXZ;
    @Shadow @Final int cellNoiseMinY;
    @Shadow @Final int cellHeight;
    @Shadow private int cellStartBlockX;
    @Shadow int cellStartBlockY;
    @Shadow private int cellStartBlockZ;
    @Shadow int inCellX;
    @Shadow int inCellY;
    @Shadow int inCellZ;
    @Shadow long interpolationCounter;
    @Shadow long arrayInterpolationCounter;
    @Shadow int arrayIndex;
    @Shadow boolean interpolating;

    @Shadow public abstract int preliminarySurfaceLevel(int x, int z);

    @Unique private HeightShare contour$share;
    @Unique private long contour$counter;
    /** The grid-point column {@code fillSlice} is on: the interpolator filled next, and the column's values. */
    @Unique private int contour$next;
    @Unique private boolean contour$known;
    @Unique private double[] contour$entry;
    @Unique private int contour$from;
    @Unique private RowWindow contour$window;
    /**
     * A one-cell chunk under {@code lazy}: its four grid-point columns since {@code initializeForFirstCellX}, with
     * the first row each has in the slices, where it is, its remembered values, its slice arrays per interpolator
     * and, under audit, the game's own values for them. Rows below {@code floor} are missing from some column.
     */
    @Unique private int contour$column;
    @Unique private int contour$floor;
    @Unique private int[] contour$froms, contour$xs, contour$zs;
    @Unique private double[][] contour$entries;
    @Unique private double[][][] contour$rows, contour$truth;

    /** The constructor maps the router through wrapNew before returning. */
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/RandomState;router()Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
    private NoiseRouter contour$join(NoiseRouter router, int cells, RandomState random, int x, int z, NoiseSettings settings,
                                   DensityFunctions.BeardifierOrMarker beardifier, NoiseGeneratorSettings generator,
                                   Aquifer.FluidPicker fluids, Blender blender) {
        HeightShare share = HeightShare.active();
        if (share != null && !share.checking && cells == 1 && blender == Blender.empty()
                && beardifier instanceof Enum<?> && beardifier.minValue() == 0.0 && beardifier.maxValue() == 0.0
                && share.accepts(random, settings)) {
            contour$share = share;
        }
        return router;
    }

    /**
     * The per-cell cache holds the final density at all 128 positions of a cell. The walk of a one-cell chunk reads
     * the 8 of one column, once each, so the function is left bare. It computes the same values.
     */
    @Inject(method = "wrapNew", cancellable = true,
            at = @At(value = "NEW", target = "net/minecraft/world/level/levelgen/NoiseChunk$CacheAllInCell"))
    private void contour$bareCell(DensityFunction function, CallbackInfoReturnable<DensityFunction> info) {
        if (contour$share != null && contour$share.cells) info.setReturnValue(((DensityFunctions.MarkerOrMarked)function).wrapped());
    }

    @ModifyReturnValue(method = "wrapNew", at = @At("RETURN"))
    private DensityFunction contour$columnNoise(DensityFunction result, DensityFunction input) {
        HeightShare share = contour$share;
        return share != null && share.corners && result == input ? share.noise.wrap(result) : result;
    }

    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void contour$restart(CallbackInfo info) {
        contour$next = 0;
        contour$column = 0;
        contour$floor = 0;
        contour$counter = interpolationCounter;
    }

    /**
     * A walk starts by zeroing the interpolation counter, which {@code cache_once} functions compare with the
     * count they last computed at. A chunk walked a second time would meet its old counts at other positions, so a
     * shared chunk keeps counting where it left off.
     */
    @Inject(method = "initializeForFirstCellX", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/NoiseChunk;fillSlice(ZI)V"))
    private void contour$keepCounting(CallbackInfo info) {
        if (contour$share != null) interpolationCounter = contour$counter + 1;
    }

    @Override
    public boolean contour$idle() { return !interpolating; }

    /**
     * {@code fillSlice} fills, for each grid-point column of a slice, one array per interpolated function, in the
     * order of {@code interpolators}, which is the same for every chunk of one world. A column's arrays are kept
     * back to back. A remembered column is copied in; a new one is computed and remembered, whole or, when staged,
     * from its first row up.
     */
    @WrapOperation(method = "fillSlice", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/NoiseChunk$NoiseInterpolator;fillArray([D"
            + "Lnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V"))
    private void contour$cornerColumn(NoiseChunk.NoiseInterpolator interpolator, double[] values,
                                    DensityFunction.ContextProvider provider, Operation<Void> original) {
        HeightShare share = contour$share;
        if (share == null || !share.corners || share.checking || share != HeightShare.active()) {
            original.call(interpolator, values, provider);
            return;
        }
        share.noise.begin((DensityFunction.FunctionContext)(Object)this, cellStartBlockX, cellStartBlockZ);
        try {
            contour$fillCorner(share, interpolator, values, provider, original);
        } finally {
            share.noise.end();
        }
    }

    @Unique
    private void contour$fillCorner(HeightShare share, NoiseChunk.NoiseInterpolator interpolator, double[] values,
                                  DensityFunction.ContextProvider provider, Operation<Void> original) {
        int index = contour$next, count = interpolators.size(), length = values.length;
        boolean staged = share.lazy >= 0 && cellCountXZ == 1 && contour$column < 4;
        boolean whole = !staged || share.whole;
        if (index == 0) {
            int slot = share.corner(cellStartBlockX, cellStartBlockZ, count * length);
            contour$known = slot >= 0;
            if (contour$known) {
                contour$entry = share.values(slot);
                contour$from = share.from(slot);
            } else {
                contour$entry = new double[count * length];
                contour$from = whole ? 0 : contour$start(share.lazy, length);
                if (contour$from > 0) share.stats.lazyFills++;
            }
            if (staged) contour$track(count);
        }
        double[] entry = contour$entry, truth = null;
        int from = contour$from, offset = index * length;
        if (contour$known && share.audit) {
            original.call(interpolator, values, provider);
            share.check(entry, offset, values, from, length);
        } else if (contour$known) {
            System.arraycopy(entry, offset + from, values, from, length - from);
            if (whole && from > 0) {
                double[] rest = contour$fill(share, interpolator, 0, from);
                System.arraycopy(rest, 0, values, 0, from);
                System.arraycopy(rest, 0, entry, offset, from);
            }
        } else if (from == 0) {
            original.call(interpolator, values, provider);
            System.arraycopy(values, 0, entry, offset, length);
        } else {
            if (share.audit) {
                // The game's whole column first, to hold the staged rows against. A cache_once inside the function
                // keeps its last array per counter value, and the two fills differ in length.
                original.call(interpolator, values, provider);
                truth = values.clone();
                Arrays.fill(values, 0, from, Double.NaN);
                arrayInterpolationCounter++;
            }
            double[] top = contour$fill(share, interpolator, from, length);
            System.arraycopy(top, 0, values, from, length - from);
            System.arraycopy(top, 0, entry, offset + from, length - from);
            if (truth != null) {
                share.check(values, 0, truth, from, length);
                arrayInterpolationCounter++;
            }
        }
        if (staged) {
            contour$rows[contour$column][index] = values;
            if (truth != null) {
                if (contour$truth[contour$column] == null) contour$truth[contour$column] = new double[count][];
                contour$truth[contour$column][index] = truth;
            }
        }
        if (index + 1 < count) {
            contour$next = index + 1;
            return;
        }
        contour$next = 0;
        int have = from;
        if (!contour$known) {
            share.corner(cellStartBlockX, cellStartBlockZ, entry, from);
        } else if (share.audit) {
            have = 0;
        } else if (whole && from > 0) {
            share.completed(cellStartBlockX, cellStartBlockZ, entry);
            have = 0;
        }
        if (staged) {
            contour$froms[contour$column] = have;
            contour$floor = Math.max(contour$floor, have);
            contour$column++;
        }
    }

    @Unique
    private void contour$track(int count) {
        if (contour$froms == null) {
            contour$froms = new int[4];
            contour$xs = new int[4];
            contour$zs = new int[4];
            contour$entries = new double[4][];
            contour$rows = new double[4][][];
            contour$truth = new double[4][][];
        }
        int column = contour$column;
        contour$xs[column] = cellStartBlockX;
        contour$zs[column] = cellStartBlockZ;
        contour$entries[column] = contour$entry;
        contour$rows[column] = new double[count][];
        contour$truth[column] = null;
    }

    /** The first row a staged column computes: {@code margin} blocks below its preliminary surface. */
    @Unique
    private int contour$start(int margin, int length) {
        int surface = preliminarySurfaceLevel(cellStartBlockX, cellStartBlockZ);
        if (surface == Integer.MAX_VALUE) return 0;
        return Math.max(0, Math.min(Math.floorDiv(surface - margin, cellHeight) - cellNoiseMinY, length - 1));
    }

    /** Rows {@code from} to {@code to} of one interpolated function up the grid-point column the chunk is on. */
    @Unique
    private double[] contour$fill(HeightShare share, NoiseChunk.NoiseInterpolator interpolator, int from, int to) {
        RowWindow window = contour$window;
        if (window == null) window = contour$window = new RowWindow(this);
        window.first = from;
        double[] rows = share.scratch(to - from);
        interpolator.fillArray(rows, window);
        return rows;
    }

    @Override
    public DensityFunction.FunctionContext contour$row(int row, int index) {
        cellStartBlockY = (row + cellNoiseMinY) * cellHeight;
        interpolationCounter++;
        inCellY = 0;
        arrayIndex = index;
        return (DensityFunction.FunctionContext)(Object)this;
    }

    /** The walk reads rows {@code cellY} and {@code cellY + 1}. Below the staged rows, the rest is computed first. */
    @Inject(method = "selectCellYZ", at = @At("HEAD"))
    private void contour$reach(int cellY, int cellZ, CallbackInfo info) {
        if (cellY < contour$floor) contour$rest();
    }

    /** As {@code fillSlice} sets the chunk on a grid-point column, for each staged one, then back where it was. */
    @Unique
    private void contour$rest() {
        HeightShare share = contour$share;
        int x = cellStartBlockX, z = cellStartBlockZ, inX = inCellX, inZ = inCellZ, count = interpolators.size();
        share.stats.restFills++;
        for (int column = 0; column < contour$column; column++) {
            int from = contour$froms[column];
            if (from == 0) continue;
            cellStartBlockX = contour$xs[column];
            cellStartBlockZ = contour$zs[column];
            inCellX = 0;
            inCellZ = 0;
            arrayInterpolationCounter++;
            double[] entry = contour$entries[column];
            int length = entry.length / count;
            share.noise.begin((DensityFunction.FunctionContext)(Object)this, cellStartBlockX, cellStartBlockZ);
            try {
                for (int index = 0; index < count; index++) {
                    double[] rest = contour$fill(share, interpolators.get(index), 0, from);
                    System.arraycopy(rest, 0, contour$rows[column][index], 0, from);
                    System.arraycopy(rest, 0, entry, index * length, from);
                    if (contour$truth[column] != null) share.check(rest, 0, contour$truth[column][index], 0, from);
                }
            } finally {
                share.noise.end();
            }
            share.completed(contour$xs[column], contour$zs[column], entry);
            contour$froms[column] = 0;
        }
        arrayInterpolationCounter++;
        contour$floor = 0;
        cellStartBlockX = x;
        cellStartBlockZ = z;
        inCellX = inX;
        inCellZ = inZ;
    }

    @Inject(method = "computePreliminarySurfaceLevel", at = @At("HEAD"), cancellable = true)
    private void contour$knownSurface(long column, CallbackInfoReturnable<Integer> info) {
        HeightShare share = contour$share;
        if (share == null || !share.surface) return;
        int known = share.surface(column);
        if (!HeightShare.absent(known) && !share.audit) info.setReturnValue(known);
    }

    /** Not reached when the HEAD injection answered. */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("RETURN"))
    private void contour$learnSurface(long column, CallbackInfoReturnable<Integer> info) {
        HeightShare share = contour$share;
        if (share != null && share.surface) share.surface(column, info.getReturnValueI());
    }
}
