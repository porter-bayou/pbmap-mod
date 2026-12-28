package pbmap.mixin;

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
import pbmap.terrain.HeightShare;
import pbmap.terrain.RowWindow;
import pbmap.terrain.SliceCursor;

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

    @Unique private HeightShare pbmap$share;
    @Unique private long pbmap$counter;
    /** The grid-point column {@code fillSlice} is on: the interpolator filled next, and the column's values. */
    @Unique private int pbmap$next;
    @Unique private boolean pbmap$known;
    @Unique private double[] pbmap$entry;
    @Unique private int pbmap$from;
    @Unique private RowWindow pbmap$window;
    /**
     * A one-cell chunk under {@code lazy}: its four grid-point columns since {@code initializeForFirstCellX}, with
     * the first row each has in the slices, where it is, its remembered values, its slice arrays per interpolator
     * and, under audit, the game's own values for them. Rows below {@code floor} are missing from some column.
     */
    @Unique private int pbmap$column;
    @Unique private int pbmap$floor;
    @Unique private int[] pbmap$froms, pbmap$xs, pbmap$zs;
    @Unique private double[][] pbmap$entries;
    @Unique private double[][][] pbmap$rows, pbmap$truth;

    /** The constructor maps the router through wrapNew before returning. */
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/RandomState;router()Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
    private NoiseRouter pbmap$join(NoiseRouter router, int cells, RandomState random, int x, int z, NoiseSettings settings,
                                   DensityFunctions.BeardifierOrMarker beardifier, NoiseGeneratorSettings generator,
                                   Aquifer.FluidPicker fluids, Blender blender) {
        HeightShare share = HeightShare.active();
        if (share != null && !share.checking && cells == 1 && blender == Blender.empty()
                && beardifier instanceof Enum<?> && beardifier.minValue() == 0.0 && beardifier.maxValue() == 0.0
                && share.accepts(random, settings)) {
            pbmap$share = share;
        }
        return router;
    }

    /**
     * The per-cell cache holds the final density at all 128 positions of a cell. The walk of a one-cell chunk reads
     * the 8 of one column, once each, so the function is left bare. It computes the same values.
     */
    @Inject(method = "wrapNew", cancellable = true,
            at = @At(value = "NEW", target = "net/minecraft/world/level/levelgen/NoiseChunk$CacheAllInCell"))
    private void pbmap$bareCell(DensityFunction function, CallbackInfoReturnable<DensityFunction> info) {
        if (pbmap$share != null && pbmap$share.cells) info.setReturnValue(((DensityFunctions.MarkerOrMarked)function).wrapped());
    }

    @ModifyReturnValue(method = "wrapNew", at = @At("RETURN"))
    private DensityFunction pbmap$columnNoise(DensityFunction result, DensityFunction input) {
        HeightShare share = pbmap$share;
        return share != null && share.corners && result == input ? share.noise.wrap(result) : result;
    }

    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void pbmap$restart(CallbackInfo info) {
        pbmap$next = 0;
        pbmap$column = 0;
        pbmap$floor = 0;
        pbmap$counter = interpolationCounter;
    }

    /**
     * A walk starts by zeroing the interpolation counter, which {@code cache_once} functions compare with the
     * count they last computed at. A chunk walked a second time would meet its old counts at other positions, so a
     * shared chunk keeps counting where it left off.
     */
    @Inject(method = "initializeForFirstCellX", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/NoiseChunk;fillSlice(ZI)V"))
    private void pbmap$keepCounting(CallbackInfo info) {
        if (pbmap$share != null) interpolationCounter = pbmap$counter + 1;
    }

    @Override
    public boolean pbmap$idle() { return !interpolating; }

    /**
     * {@code fillSlice} fills, for each grid-point column of a slice, one array per interpolated function, in the
     * order of {@code interpolators}, which is the same for every chunk of one world. A column's arrays are kept
     * back to back. A remembered column is copied in; a new one is computed and remembered, whole or, when staged,
     * from its first row up.
     */
    @WrapOperation(method = "fillSlice", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/NoiseChunk$NoiseInterpolator;fillArray([D"
            + "Lnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V"))
    private void pbmap$cornerColumn(NoiseChunk.NoiseInterpolator interpolator, double[] values,
                                    DensityFunction.ContextProvider provider, Operation<Void> original) {
        HeightShare share = pbmap$share;
        if (share == null || !share.corners || share.checking || share != HeightShare.active()) {
            original.call(interpolator, values, provider);
            return;
        }
        share.noise.begin((DensityFunction.FunctionContext)(Object)this, cellStartBlockX, cellStartBlockZ);
        try {
            pbmap$fillCorner(share, interpolator, values, provider, original);
        } finally {
            share.noise.end();
        }
    }

    @Unique
    private void pbmap$fillCorner(HeightShare share, NoiseChunk.NoiseInterpolator interpolator, double[] values,
                                  DensityFunction.ContextProvider provider, Operation<Void> original) {
        int index = pbmap$next, count = interpolators.size(), length = values.length;
        boolean staged = share.lazy >= 0 && cellCountXZ == 1 && pbmap$column < 4;
        boolean whole = !staged || share.whole;
        if (index == 0) {
            int slot = share.corner(cellStartBlockX, cellStartBlockZ, count * length);
            pbmap$known = slot >= 0;
            if (pbmap$known) {
                pbmap$entry = share.values(slot);
                pbmap$from = share.from(slot);
            } else {
                pbmap$entry = new double[count * length];
                pbmap$from = whole ? 0 : pbmap$start(share.lazy, length);
                if (pbmap$from > 0) share.stats.lazyFills++;
            }
            if (staged) pbmap$track(count);
        }
        double[] entry = pbmap$entry, truth = null;
        int from = pbmap$from, offset = index * length;
        if (pbmap$known && share.audit) {
            original.call(interpolator, values, provider);
            share.check(entry, offset, values, from, length);
        } else if (pbmap$known) {
            System.arraycopy(entry, offset + from, values, from, length - from);
            if (whole && from > 0) {
                double[] rest = pbmap$fill(share, interpolator, 0, from);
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
            double[] top = pbmap$fill(share, interpolator, from, length);
            System.arraycopy(top, 0, values, from, length - from);
            System.arraycopy(top, 0, entry, offset + from, length - from);
            if (truth != null) {
                share.check(values, 0, truth, from, length);
                arrayInterpolationCounter++;
            }
        }
        if (staged) {
            pbmap$rows[pbmap$column][index] = values;
            if (truth != null) {
                if (pbmap$truth[pbmap$column] == null) pbmap$truth[pbmap$column] = new double[count][];
                pbmap$truth[pbmap$column][index] = truth;
            }
        }
        if (index + 1 < count) {
            pbmap$next = index + 1;
            return;
        }
        pbmap$next = 0;
        int have = from;
        if (!pbmap$known) {
            share.corner(cellStartBlockX, cellStartBlockZ, entry, from);
        } else if (share.audit) {
            have = 0;
        } else if (whole && from > 0) {
            share.completed(cellStartBlockX, cellStartBlockZ, entry);
            have = 0;
        }
        if (staged) {
            pbmap$froms[pbmap$column] = have;
            pbmap$floor = Math.max(pbmap$floor, have);
            pbmap$column++;
        }
    }

    @Unique
    private void pbmap$track(int count) {
        if (pbmap$froms == null) {
            pbmap$froms = new int[4];
            pbmap$xs = new int[4];
            pbmap$zs = new int[4];
            pbmap$entries = new double[4][];
            pbmap$rows = new double[4][][];
            pbmap$truth = new double[4][][];
        }
        int column = pbmap$column;
        pbmap$xs[column] = cellStartBlockX;
        pbmap$zs[column] = cellStartBlockZ;
        pbmap$entries[column] = pbmap$entry;
        pbmap$rows[column] = new double[count][];
        pbmap$truth[column] = null;
    }

    /** The first row a staged column computes: {@code margin} blocks below its preliminary surface. */
    @Unique
    private int pbmap$start(int margin, int length) {
        int surface = preliminarySurfaceLevel(cellStartBlockX, cellStartBlockZ);
        if (surface == Integer.MAX_VALUE) return 0;
        return Math.max(0, Math.min(Math.floorDiv(surface - margin, cellHeight) - cellNoiseMinY, length - 1));
    }

    /** Rows {@code from} to {@code to} of one interpolated function up the grid-point column the chunk is on. */
    @Unique
    private double[] pbmap$fill(HeightShare share, NoiseChunk.NoiseInterpolator interpolator, int from, int to) {
        RowWindow window = pbmap$window;
        if (window == null) window = pbmap$window = new RowWindow(this);
        window.first = from;
        double[] rows = share.scratch(to - from);
        interpolator.fillArray(rows, window);
        return rows;
    }

    @Override
    public DensityFunction.FunctionContext pbmap$row(int row, int index) {
        cellStartBlockY = (row + cellNoiseMinY) * cellHeight;
        interpolationCounter++;
        inCellY = 0;
        arrayIndex = index;
        return (DensityFunction.FunctionContext)(Object)this;
    }

    /** The walk reads rows {@code cellY} and {@code cellY + 1}. Below the staged rows, the rest is computed first. */
    @Inject(method = "selectCellYZ", at = @At("HEAD"))
    private void pbmap$reach(int cellY, int cellZ, CallbackInfo info) {
        if (cellY < pbmap$floor) pbmap$rest();
    }

    /** As {@code fillSlice} sets the chunk on a grid-point column, for each staged one, then back where it was. */
    @Unique
    private void pbmap$rest() {
        HeightShare share = pbmap$share;
        int x = cellStartBlockX, z = cellStartBlockZ, inX = inCellX, inZ = inCellZ, count = interpolators.size();
        share.stats.restFills++;
        for (int column = 0; column < pbmap$column; column++) {
            int from = pbmap$froms[column];
            if (from == 0) continue;
            cellStartBlockX = pbmap$xs[column];
            cellStartBlockZ = pbmap$zs[column];
            inCellX = 0;
            inCellZ = 0;
            arrayInterpolationCounter++;
            double[] entry = pbmap$entries[column];
            int length = entry.length / count;
            share.noise.begin((DensityFunction.FunctionContext)(Object)this, cellStartBlockX, cellStartBlockZ);
            try {
                for (int index = 0; index < count; index++) {
                    double[] rest = pbmap$fill(share, interpolators.get(index), 0, from);
                    System.arraycopy(rest, 0, pbmap$rows[column][index], 0, from);
                    System.arraycopy(rest, 0, entry, index * length, from);
                    if (pbmap$truth[column] != null) share.check(rest, 0, pbmap$truth[column][index], 0, from);
                }
            } finally {
                share.noise.end();
            }
            share.completed(pbmap$xs[column], pbmap$zs[column], entry);
            pbmap$froms[column] = 0;
        }
        arrayInterpolationCounter++;
        pbmap$floor = 0;
        cellStartBlockX = x;
        cellStartBlockZ = z;
        inCellX = inX;
        inCellZ = inZ;
    }

    @Inject(method = "computePreliminarySurfaceLevel", at = @At("HEAD"), cancellable = true)
    private void pbmap$knownSurface(long column, CallbackInfoReturnable<Integer> info) {
        HeightShare share = pbmap$share;
        if (share == null || !share.surface) return;
        int known = share.surface(column);
        if (!HeightShare.absent(known) && !share.audit) info.setReturnValue(known);
    }

    /** Not reached when the HEAD injection answered. */
    @Inject(method = "computePreliminarySurfaceLevel", at = @At("RETURN"))
    private void pbmap$learnSurface(long column, CallbackInfoReturnable<Integer> info) {
        HeightShare share = pbmap$share;
        if (share != null && share.surface) share.surface(column, info.getReturnValueI());
    }
}
