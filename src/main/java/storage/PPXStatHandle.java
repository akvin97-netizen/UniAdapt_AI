package storage;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public final class PPXStatHandle {

    private final CountDownLatch ready = new CountDownLatch(1);
    private final AtomicReference<PPXStat> stat = new AtomicReference<>();
    private final AtomicReference<Throwable> err = new AtomicReference<>();

    void complete(PPXStat s) {
        stat.set(s);
        ready.countDown();
    }

    void fail(Throwable t) {
        err.set(t);
        ready.countDown();
    }

    public boolean isReady() {
        return ready.getCount() == 0;
    }

    /** Blocks until built (or failed). */
    public PPXStat await() {
        try {
            ready.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for PPXStat", ie);
        }
        Throwable t = err.get();
        if (t != null) throw new RuntimeException("PPXStat build failed", t);
        return stat.get();
    }
}
