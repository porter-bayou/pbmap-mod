package contour.map;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Lets a saving server take its time without making a map job unresponsive to stop. */
record StorageWait(BooleanSupplier stopping, LongSupplier nanoTime, long sliceNanos, long maxWaitNanos) {
    private static final long STOP_CHECK_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** A closed game mailbox can leave a future unanswered; do not let it strand the map job forever. */
    private static final long MAX_WAIT_NANOS = TimeUnit.MINUTES.toNanos(10);

    StorageWait(BooleanSupplier stopping) { this(stopping, System::nanoTime, STOP_CHECK_NANOS, MAX_WAIT_NANOS); }

    /** The caller requested a stop, not a failure of the game or its storage. */
    static final class Stopped extends IOException {
        private static final long serialVersionUID = 1L;
    }

    void checkStopping() throws Stopped {
        if (stopping.getAsBoolean()) throw new Stopped();
    }

    void await(Future<?> future, String action) throws IOException {
        checkStopping();
        long begin = nanoTime.getAsLong(), remaining = maxWaitNanos;
        while (true) {
            try {
                future.get(Math.min(sliceNanos, remaining), TimeUnit.NANOSECONDS);
                checkStopping();
                return;
            } catch (TimeoutException waiting) {
                checkStopping();
                remaining = maxWaitNanos - (nanoTime.getAsLong() - begin);
                if (remaining <= 0) throw new IOException("timed out " + action, waiting);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                checkStopping();
                throw new IOException("interrupted " + action, interrupted);
            } catch (ExecutionException failed) {
                checkStopping();
                throw new IOException("failed " + action, failed);
            }
        }
    }
}
