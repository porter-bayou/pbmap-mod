package contour;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import net.minecraft.server.level.ServerLevel;
import contour.placement.Overlapless;
import contour.placement.Placement;
import contour.structure.Candidate;
import contour.structure.Predictor;
import contour.terrain.HeightShare;
import contour.terrain.ReuseStats;
import contour.terrain.TerrainSampler;
import contour.terrain.TerrainTile;

/**
 * Predicts the structures of an area without generating it or consulting saved or live chunks. The map uses a
 * worker only for chunks the save has not decided. The predictor writes nothing to the world. The only change
 * {@code contour} makes to normal generation is holding the TerraBlender region order a world started with.
 */
public final class AreaPredictor {
    private static final String THREAD = "contour-predict";

    private final ServerLevel level;
    private final Overlapless rule;

    public AreaPredictor(ServerLevel level) {
        this.level = level;
        rule = Overlapless.installed();
    }

    /** The first-come rule this server's predictions are held against, or null when it has none. */
    public Overlapless rule() { return rule; }

    /**
     * One thread's means of laying chunks out, with the terrain answers it has kept. Whoever predicts area after
     * area on one thread keeps one, so that the answers carry over. Not for sharing between threads.
     */
    public final class Worker {
        private final HeightShare share;
        private final Predictor predictor;
        private TerrainSampler terrain;

        private Worker(PredictionOptions options) {
            share = options.sharing() ? new HeightShare(level, options) : null;
            predictor = new Predictor(level, share);
        }

        /** Lays out a single chunk without consulting storage; the caller decides when to use it. */
        public List<Candidate> candidates(int x, int z) { return predictor.candidates(x, z); }

        /** Samples one unexplored terrain tile without consulting storage, or returns null when stopped. */
        public TerrainTile terrain(int x, int z, BooleanSupplier stop) {
            if (terrain == null) terrain = new TerrainSampler(level, share);
            return terrain.sample(x, z, stop);
        }

        /** Appends the candidates of every chunk of the area, row by row. They are not yet judged. */
        private void candidates(Area area, List<Candidate> into) {
            for (int z = area.z1(); z <= area.z2(); z++) {
                for (int x = area.x1(); x <= area.x2(); x++) into.addAll(candidates(x, z));
            }
        }

        private void count(AtomicLong tied, AtomicLong repeats, ReuseStats reuse) {
            tied.addAndGet(predictor.tiedChunks());
            repeats.addAndGet(predictor.repeats());
            if (share != null) synchronized (reuse) { reuse.add(share.stats); }
        }
    }

    public Worker worker(PredictionOptions options) { return new Worker(options); }

    /** Splits a continuous zigzag through the tile rows, but returns the original row-major tile indices. */
    static final class TileStrips {
        private final int columns;
        private final Strip[] strips;

        TileStrips(Area area, int tiles, int threads) {
            columns = 1 + (int)(((long)area.x2() - area.x1()) / Area.TILE);
            strips = new Strip[Math.min(tiles, Math.max(1, threads))];
            for (int i = 0, start = 0; i < strips.length; i++) {
                int end = start + tiles / strips.length + (i < tiles % strips.length ? 1 : 0);
                strips[i] = new Strip(start, end);
                start = end;
            }
        }

        int workers() { return strips.length; }

        int claim(int worker) {
            int step = strips[worker].takeFirst();
            int victim = worker;
            while (step < 0) {
                if (++victim == strips.length) victim = 0;
                if (victim == worker) return -1;
                step = strips[victim].takeLast();
            }
            int column = step % columns;
            return ((step / columns) & 1) == 0 ? step : step - column + (columns - 1 - column);
        }

        private static final class Strip {
            private int first, end;

            private Strip(int first, int end) {
                this.first = first;
                this.end = end;
            }

            synchronized int takeFirst() { return first < end ? first++ : -1; }
            synchronized int takeLast() { return first < end ? --end : -1; }
        }
    }

    static List<Candidate> candidatesInTileOrder(List<List<Candidate>> byTile) {
        List<Candidate> all = new ArrayList<>();
        byTile.forEach(all::addAll);
        return all;
    }

    /**
     * @param threads how many threads may predict, the caller's among them. Each starts with a contiguous
     *                strip of tiles and can take work from the far end of another strip
     * @param cap     how long it may take; when that runs out the result is not complete
     */
    public AreaPrediction predict(Area area, PredictionOptions options, int threads, Duration cap) {
        List<Area> tiles = area.tiles();
        TileStrips strips = new TileStrips(area, tiles.size(), threads);
        List<List<Candidate>> byTile = new ArrayList<>(tiles.size());
        for (int i = 0; i < tiles.size(); i++) byTile.add(null);
        List<String> errors = new ArrayList<>();
        ReuseStats reuse = new ReuseStats();
        AtomicLong done = new AtomicLong(), cpu = new AtomicLong(), tied = new AtomicLong(), repeats = new AtomicLong();
        long begin = System.nanoTime(), deadline = begin + cap.toNanos();
        IntConsumer work = lane -> {
            Worker worker = new Worker(options);
            var bean = ManagementFactory.getThreadMXBean();
            long cpuBefore = bean.getCurrentThreadCpuTime();
            try {
                for (int i; (i = strips.claim(lane)) >= 0 && System.nanoTime() <= deadline; ) {
                    Area tile = tiles.get(i);
                    List<Candidate> found = new ArrayList<>();
                    worker.candidates(tile, found);
                    // Only one worker writes this slot; the caller reads it after joining.
                    byTile.set(i, found);
                    done.addAndGet(tile.chunks());
                }
            } catch (RuntimeException | Error failure) {
                synchronized (errors) { errors.add(Thread.currentThread().getName() + ": " + failure); }
                if (failure instanceof Error fatal && !(fatal instanceof StackOverflowError)) throw fatal;
            } finally {
                cpu.addAndGet(bean.getCurrentThreadCpuTime() - cpuBefore);
                worker.count(tied, repeats, reuse);
            }
        };
        List<Thread> workers = new ArrayList<>(strips.workers() - 1);
        for (int i = 1; i < strips.workers(); i++) {
            int lane = i;
            Thread worker = new Thread(() -> work.accept(lane), THREAD + "-" + lane);
            worker.setDaemon(true);
            worker.start();
            workers.add(worker);
        }
        work.accept(0);
        for (Thread worker : workers) {
            try {
                worker.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                errors.add("interrupted while predicting");
            }
        }
        if (errors.isEmpty() && done.get() < area.chunks()) errors.add("ran out of time after " + cap.toSeconds() + " s");
        boolean complete = errors.isEmpty();
        List<Candidate> all = complete ? candidatesInTileOrder(byTile) : List.of();
        // The area is all that is known, and the longest reach in it stands for the reach of what lies outside.
        List<Prediction> predictions = Placement.judge(all, all.size(), rule, Placement.reach(all), area::covers);
        return new AreaPrediction(area, complete, done.get(), List.copyOf(errors), predictions,
                (System.nanoTime() - begin) / 1e9, cpu.get() / 1e9, tied.get(), repeats.get(), reuse);
    }
}
