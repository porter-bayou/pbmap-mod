package contour.terrain;

import static contour.Witnesses.check;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import contour.PredictionOptions;

public final class RandomSpreadWitness {
    private static final int SPACING = 17;

    private RandomSpreadWitness() {}

    public static void run(RandomState world) {
        var level = LevelHeightAccessor.create(-64, 384);
        var share = new HeightShare(level, world, null, PredictionOptions.parse("cells"));
        for (var type : RandomSpreadType.values()) regions(share, type);
        audit(new HeightShare(level, world, null, PredictionOptions.parse("cells+audit")));
        System.out.println("Random spread witnesses passed");
    }

    private static void regions(HeightShare share, RandomSpreadType type) {
        var placement = new RandomSpreadStructurePlacement(SPACING, 4, type, 73);
        var other = new RandomSpreadStructurePlacement(SPACING, 4, type, 73);
        var draw = new Draw();
        draw.expect(placement, 0, 0, 0, true);
        share.open();
        try {
            draw.expect(placement, 0, 0, 0, true);
            draw.expect(placement, 0, 1, 1, false);
            draw.expect(other, 0, 1, 1, true);
            draw.expect(placement, 0, SPACING - 1, SPACING - 1, false);
            draw.expect(placement, 0, SPACING, 0, true);
            draw.expect(placement, 0, 0, 0, true);
            draw.expect(placement, 0, -1, 0, true);
            draw.expect(placement, 0, -SPACING, 0, false);
            draw.expect(placement, 0, -SPACING - 1, 0, true);
            draw.expect(placement, 0, -1, -1, true);
            draw.expect(placement, 0, -SPACING, -SPACING, false);
            draw.expect(placement, 0, -1, 0, true);
            draw.expect(placement, 0, -1, SPACING, true);
            draw.expect(placement, Long.MIN_VALUE, -1, SPACING, true);
            draw.expect(placement, Long.MIN_VALUE, -2, SPACING, false);
            share.checking = true;
            try {
                draw.expect(placement, Long.MIN_VALUE, -2, SPACING, true);
                draw.expect(placement, 42, 0, 0, true);
            } finally {
                share.checking = false;
            }
            draw.expect(placement, Long.MIN_VALUE, -2, SPACING, false);
            CompletableFuture.runAsync(() -> draw.expect(placement, Long.MIN_VALUE, -2, SPACING, true)).join();
            var custom = new RandomSpreadStructurePlacement(SPACING, 4, type, 73) {
                @Override public ChunkPos getPotentialStructureChunk(long seed, int x, int z) {
                    return new ChunkPos(x, z);
                }
            };
            draw.expect(custom, 0, 0, 0, true);
            draw.expect(custom, 0, 1, 1, true);
        } finally {
            share.close();
        }
        draw.expect(placement, Long.MIN_VALUE, -2, SPACING, true);
    }

    private static void audit(HeightShare share) {
        var placement = new RandomSpreadStructurePlacement(SPACING, 4, RandomSpreadType.LINEAR, 73);
        var draw = new Draw();
        share.open();
        try {
            draw.expect(placement, 0, 0, 0, true);
            draw.expect(placement, 0, 1, 1, true);
            check(share.stats.mismatches == 0, "audit compares candidate coordinates, not object identity");
            var changed = new ChunkPos(100, -100);
            var answer = HeightShare.potential(placement, 0, 2, 2, args -> changed);
            check(answer == changed && share.stats.mismatches == 1, "audit reports a changed draw and returns the original result");
        } finally {
            share.close();
        }
    }

    private static final class Draw implements Operation<ChunkPos> {
        private int calls;

        @Override public ChunkPos call(Object... args) {
            calls++;
            return ((RandomSpreadStructurePlacement)args[0]).getPotentialStructureChunk((long)args[1], (int)args[2], (int)args[3]);
        }

        void expect(RandomSpreadStructurePlacement placement, long seed, int x, int z, boolean drawn) {
            int before = calls;
            var actual = HeightShare.potential(placement, seed, x, z, this);
            check(actual.equals(placement.getPotentialStructureChunk(seed, x, z)), "candidate differs from vanilla");
            check(calls == before + (drawn ? 1 : 0), "unexpected draw count at " + x + "," + z);
        }
    }
}
