package contour.map;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import contour.Prediction;
import contour.terrain.TerrainTile;

final class PipelineWitness {
    private static final String PROPERTY = "contour.share.workers";
    private static final Snapshot.Coverage COVERAGE = new Snapshot.Coverage(new Snapshot.Scope(-2, -3, 6, 5),
            List.of(new TilePos(-9, -7), new TilePos(20, 3), new TilePos(-4, 12)));

    private PipelineWitness() {}

    static void run() throws Exception {
        settings();
        byte[] serial = encode(1);
        if (!Arrays.equals(serial, encode(3))) throw new AssertionError("parallel PBEX changed");
        for (Exit exit : Exit.values()) teardown(exit);
        System.out.println("Snapshot pipeline witnesses passed");
    }

    private static void settings() {
        String previous = System.clearProperty(PROPERTY);
        try {
            int adaptive = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 3);
            for (String text : List.of("0", "-2", "invalid")) {
                System.setProperty(PROPERTY, text);
                if (Snapshot.workers(10) != adaptive) throw new AssertionError("invalid override");
            }
            for (int n = 1; n <= 10; n++) {
                System.setProperty(PROPERTY, Integer.toString(n));
                if (Snapshot.workers(16) != Math.min(8, n) || Snapshot.workers(2) != Math.min(2, n))
                    throw new AssertionError("worker cap");
            }
        } finally {
            if (previous == null) System.clearProperty(PROPERTY);
            else System.setProperty(PROPERTY, previous);
        }
    }

    private static byte[] encode(int workers) throws IOException {
        var writer = new Snapshot.Writer(COVERAGE);
        Thread owner = Thread.currentThread();
        var factories = new AtomicInteger();
        var waiting = new CountDownLatch(5);
        var random = new Random(35);
        var gates = new CountDownLatch[COVERAGE.count()];
        int[] next = new int[gates.length];
        Arrays.fill(next, -1);
        for (int i = 6; i < gates.length; i += 3) {
            var order = Arrays.asList(i, i + 1, i + 2);
            Collections.shuffle(order, random);
            for (int j = 0; j < 3; j++) {
                gates[order.get(j)] = new CountDownLatch(j == 0 ? 0 : 1);
                if (j > 0) next[order.get(j - 1)] = order.get(j);
            }
        }
        class Window {
            int read, written, peak;
        }
        var window = new Window();
        Snapshot.<Integer, TerrainTile>runPipeline(COVERAGE.count(), workers, () -> false, index -> {
            if (Thread.currentThread() != owner || index != window.read++) throw new AssertionError("read order");
            window.peak = Math.max(window.peak, window.read - window.written);
            if (window.peak > workers * 2) throw new AssertionError("unbounded read ahead");
            return index;
        }, () -> {
            factories.incrementAndGet();
            Thread worker = Thread.currentThread();
            if (workers == 1 ? worker != owner : !worker.isDaemon() || !worker.getName().startsWith("contour-share-worker-"))
                throw new AssertionError("wrong worker thread");
            return (index, stop) -> {
                if (worker != Thread.currentThread()) throw new AssertionError("shared predictor");
                if (workers > 1 && index == 0) await(waiting);
                var tile = ShareWitness.terrain(COVERAGE.tile(index));
                Arrays.fill(tile.floor(), index.shortValue());
                if (index > 0 && index < 6) waiting.countDown();
                if (workers > 1 && index >= 6) {
                    await(gates[index]);
                    if (next[index] >= 0) gates[next[index]].countDown();
                }
                return tile;
            };
        }, (index, tile) -> {
            if (Thread.currentThread() != owner || index != window.written++) throw new AssertionError("commit order");
            writer.tile(tile, null);
            int x = tile.x() * TilePos.BLOCKS, z = tile.z() * TilePos.BLOCKS;
            writer.pin(index, "test:pin_" + index % 7, Prediction.State.SURE, index % 2 == 0, 0,
                    new BoundingBox(x, 0, z, x, 4, z));
        });
        if (factories.get() != workers || window.written != COVERAGE.count() || window.peak != (workers == 1 ? 1 : 6))
            throw new AssertionError("workers not reused or wrong submission window");
        return writer.finish(() -> false);
    }

    private enum Exit { STOP, INTERRUPT, READ, IO, RUNTIME, ERROR, LIMIT }

    private static void teardown(Exit exit) throws Exception {
        var started = new CountDownLatch(switch (exit) {
            case STOP, INTERRUPT, READ -> 3;
            case IO, RUNTIME, ERROR, LIMIT -> 2;
        });
        var blocked = new CountDownLatch(1);
        var stopping = new AtomicBoolean();
        var running = new AtomicInteger();
        var interrupted = new AtomicInteger();
        Throwable expected = switch (exit) {
            case STOP, INTERRUPT -> new CancellationException();
            case IO, READ -> new IOException();
            case RUNTIME -> new IllegalStateException();
            case ERROR -> new AssertionError("worker");
            case LIMIT -> new Snapshot.TooLarge();
        };
        var task = new FutureTask<Void>(() -> {
            try {
                Snapshot.<Integer, Integer>runPipeline(32, 3, stopping::get, index -> {
                    if (exit == Exit.READ && index == 3) {
                        await(started);
                        throw (IOException)expected;
                    }
                    return index;
                }, () -> (index, stop) -> {
                    running.incrementAndGet();
                    try {
                        if (index == 1 && (exit == Exit.IO || exit == Exit.RUNTIME || exit == Exit.ERROR)) {
                            await(started);
                            if (exit == Exit.IO) throw (IOException)expected;
                            if (exit == Exit.RUNTIME) throw (RuntimeException)expected;
                            throw (Error)expected;
                        }
                        if (index == 0 && exit == Exit.LIMIT) {
                            await(started);
                            return index;
                        }
                        started.countDown();
                        try {
                            if (!blocked.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker not interrupted");
                        } catch (InterruptedException cancelled) {
                            if (stop.getAsBoolean()) interrupted.incrementAndGet();
                        }
                        return index;
                    } finally {
                        running.decrementAndGet();
                    }
                }, (index, value) -> {
                    if (exit == Exit.LIMIT) throw (Snapshot.TooLarge)expected;
                    throw new AssertionError("unexpected consumption");
                });
            } catch (Throwable failure) {
                if (failure != expected && !(expected instanceof CancellationException && failure instanceof CancellationException))
                    throw new AssertionError(exit.name(), failure);
                if (exit == Exit.INTERRUPT && !Thread.currentThread().isInterrupted())
                    throw new AssertionError("coordinator interrupt lost");
                if (running.get() != 0 || interrupted.get() == 0) throw new AssertionError("incomplete teardown: " + exit);
                return null;
            }
            throw new AssertionError("missing failure: " + exit);
        });
        Thread coordinator = Thread.ofPlatform().daemon().start(task);
        try {
            await(started);
            if (exit == Exit.STOP) stopping.set(true);
            if (exit == Exit.INTERRUPT) coordinator.interrupt();
            task.get(8, TimeUnit.SECONDS);
        } finally {
            blocked.countDown();
            coordinator.interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("pipeline stalled");
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }
}
