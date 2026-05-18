package storage;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Runs heavy index maintenance work (s_freq_p build + grouped sort + groupBlocks build)
 * on a single background thread and reports status.
 *
 * IMPORTANT: uses the SAME rw lock as the API server so queries are blocked only
 * during the mutation phase (sorting/building blocks).
 */
public final class IndexMaintenanceManager implements AutoCloseable {

    public static final class Snapshot {
        public final int freqPredId;
        public final int maxNode;
        public final int[] primaryVal;
        public final byte[] multiFlag;
        public final SFreqPIndex sFreqP;

        public static final Snapshot EMPTY =
                new Snapshot(0, 0, new int[0], new byte[0], SFreqPIndex.EMPTY);

        public Snapshot(int freqPredId, int maxNode, int[] primaryVal, byte[] multiFlag, SFreqPIndex sFreqP) {
            this.freqPredId = freqPredId;
            this.maxNode = maxNode;
            this.primaryVal = primaryVal;
            this.multiFlag = multiFlag;
            this.sFreqP = sFreqP;
        }
    }

    public static final class Status {
        public final String state;      // IDLE | RUNNING | DONE | ERROR
        public final String phase;      // choosePred | buildSfreqP | sortAndBlocks | ...
        public final boolean pending;   // a rebuild was requested and queued
        public final int requestedPred; // 0=auto or explicit id
        public final int activePred;    // currently active snapshot predicate
        public final long startedAtMs;
        public final long finishedAtMs;
        public final String error;

        Status(String state, String phase, boolean pending, int requestedPred, int activePred,
               long startedAtMs, long finishedAtMs, String error) {
            this.state = state;
            this.phase = phase;
            this.pending = pending;
            this.requestedPred = requestedPred;
            this.activePred = activePred;
            this.startedAtMs = startedAtMs;
            this.finishedAtMs = finishedAtMs;
            this.error = error;
        }

        static Status idle(int activePred) {
            return new Status("IDLE", "idle", false, 0, activePred, 0, 0, null);
        }
    }

    private final Index spo, ops, pso;
    private final ReentrantReadWriteLock rw;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "index-maintenance");
        t.setDaemon(true);
        return t;
    });

    private final AtomicReference<Future<?>> pendingJob = new AtomicReference<>();
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(Snapshot.EMPTY);
    private final AtomicReference<Status> status = new AtomicReference<>(Status.idle(0));

    public IndexMaintenanceManager(Index spo, Index ops, Index pso, ReentrantReadWriteLock sharedRw) {
        this.spo = spo;
        this.ops = ops;
        this.pso = pso;
        this.rw = sharedRw;
    }

    public Snapshot getSnapshot() { return snapshot.get(); }
    public Status getStatus() { return status.get(); }

    /**
     * Request rebuild. overridePredId <= 0 means "auto choose by most common predicate".
     * Cancels queued (not-running) rebuilds to avoid piling up.
     */
    public void requestRebuild(int overridePredId) {
        // cancel queued job if not started
        Future<?> old = pendingJob.getAndSet(null);
        if (old != null && !old.isDone()) old.cancel(false);

        // mark pending in status
        Status s = status.get();
        status.set(new Status(
                (s.state.equals("RUNNING") ? "RUNNING" : "IDLE"),
                s.phase,
                true,
                overridePredId,
                snapshot.get().freqPredId,
                s.startedAtMs,
                s.finishedAtMs,
                s.error
        ));

        Future<?> f = worker.submit(() -> rebuildInternal(overridePredId));
        pendingJob.set(f);
    }

    private void rebuildInternal(int overridePredId) {
        long started = System.currentTimeMillis();
        status.set(new Status("RUNNING", "choosePred", false, overridePredId, snapshot.get().freqPredId,
                started, 0, null));

        try {
            // -------- Phase 1: choose predicate & build s_freq_p (READ lock only) --------
            rw.readLock().lock();
            int freqPred;
            int maxNode;
            SFreqPIndex sfreq;
            try {
                freqPred = (overridePredId > 0)
                        ? overridePredId
                        : IndexOptimizer.findMostCommonPredicateFromPSO(pso);

                if (freqPred == 0) {
                    // nothing to do
                    sfreq = SFreqPIndex.EMPTY;
                    maxNode = 0;
                } else {
                    status.set(new Status("RUNNING", "buildSfreqP", false, overridePredId,
                            snapshot.get().freqPredId, started, 0, null));

                    maxNode = IndexOptimizer.findMaxNodeIdFromSPO(spo);
                    sfreq = SFreqPIndex.build(spo, freqPred, maxNode);
                }
            } finally {
                rw.readLock().unlock();
            }

            if (freqPred == 0) {
                // keep the old snapshot but mark done
                long fin = System.currentTimeMillis();
                status.set(new Status("DONE", "idle", false, overridePredId, snapshot.get().freqPredId,
                        started, fin, null));
                return;
            }

            // build primaryVal + multiFlag from s_freq_p (no mutation; can be done outside lock)
            int[] primary = new int[maxNode + 1];
            byte[] multi  = new byte[maxNode + 1];
            for (int s = 1; s <= maxNode; s++) {
                int len = sfreq.size(s);
                if (len <= 0) continue;
                primary[s] = sfreq.firstValue(s);
                if (len > 1) multi[s] = 1;
            }

            // -------- Phase 2: mutate indexes (WRITE lock) --------
            status.set(new Status("RUNNING", "sortAndBlocks", false, overridePredId,
                    snapshot.get().freqPredId, started, 0, null));

            rw.writeLock().lock();
            try {
                spo.sortWithFreqGroup(primary, multi);
                ops.sortWithFreqGroup(primary, multi);
                pso.sortWithFreqGroup(primary, multi);

                spo.buildGroupBlocks(primary, multi);
                ops.buildGroupBlocks(primary, multi);
                pso.buildGroupBlocks(primary, multi);

                snapshot.set(new Snapshot(freqPred, maxNode, primary, multi, sfreq));
            } finally {
                rw.writeLock().unlock();
            }

            long fin = System.currentTimeMillis();
            status.set(new Status("DONE", "idle", false, overridePredId, freqPred,
                    started, fin, null));

        } catch (Throwable t) {
            long fin = System.currentTimeMillis();
            status.set(new Status("ERROR", "error", false, overridePredId, snapshot.get().freqPredId,
                    started, fin, t.toString()));
        }
    }




    @Override
    public void close() {
        Future<?> f = pendingJob.getAndSet(null);
        if (f != null) f.cancel(false);
        worker.shutdownNow();
    }
}
