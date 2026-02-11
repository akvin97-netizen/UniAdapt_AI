package storage;


import storage.Index;

import java.util.Arrays;

public final class PPXStatService {

    private PPXStatService() {}

    public static PPXStatHandle build(Index spo, Index ops, SpecialIndexConfig cfg) {
        if (cfg == null) throw new NullPointerException("cfg");

        PPXStatHandle handle = new PPXStatHandle();

        Runnable job = () -> {
            try {
                PPXStat stat = buildBudgeted(spo, ops, cfg);
                handle.complete(stat);
            } catch (Throwable t) {
                handle.fail(t);
            }
        };

        if (cfg.buildAsync) {
            Thread th = new Thread(job, "ppx-stat-builder");
            th.setDaemon(true);
            th.start();
        } else {
            job.run();
        }
        return handle;
    }

    private static PPXStat buildBudgeted(Index spo, Index ops, SpecialIndexConfig cfg) {
        // --- 1) collect predicate frequencies (dense by predicateId not possible, use hash map)
        IntLongMap predFreq = new IntLongMap(2048);

        // Scan PSO (best) would be ideal, but we only have spo/ops here.
        // SPO scan still counts all predicates fine.
        spo.forEachBucket((key, view) -> {
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int p = a[i + 1];
                predFreq.addTo(p, 1L);
            }
        });

        int totalPreds = predFreq.size;
        if (totalPreds == 0) {
            return new PPXStat(new int[0], new PPXStat.IntIntMap(4),
                    new long[0][0], new long[0][0], new long[0][0], new long[0][0]);
        }

        // --- 2) compute K from memory cap (dense)
        int Kcap = (cfg.topKPredicates > 0)
                ? cfg.topKPredicates
                : maxDensePredicates(cfg.maxBytes);

        Kcap = Math.max(1, Kcap);

        // If totalPreds <= Kcap => include all
        int K = Math.min(totalPreds, Kcap);

        // --- 3) pick top-K predicates by frequency
        int[] topPreds = predFreq.topKKeysByValue(K);

        // --- 4) build dense ppx for only these predicates
        PPXStat.IntIntMap predToDense = new PPXStat.IntIntMap(K * 2);
        for (int i = 0; i < K; i++) predToDense.put(topPreds[i], i);

        long[][] ss = new long[K][K];
        long[][] oo = new long[K][K];
        long[][] so = new long[K][K];
        long[][] os = new long[K][K];

        // Reusable local counters (dense indices)
        LocalCounts subj = new LocalCounts(32);
        LocalCounts obj  = new LocalCounts(32);

        // SS from SPO buckets
        spo.forEachBucket((node, view) -> {
            subj.clear();
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int pi = predToDense.getOrDefault(a[i + 1], -1);
                if (pi >= 0) subj.add(pi);
            }
            accumulateSquare(ss, subj);
        });

        // OO from OPS buckets
        ops.forEachBucket((node, view) -> {
            obj.clear();
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int pi = predToDense.getOrDefault(a[i + 1], -1);
                if (pi >= 0) obj.add(pi);
            }
            accumulateSquare(oo, obj);
        });

        // SO + OS using shared node between SPO(node) and OPS(node)
        spo.forEachBucket((node, sView) -> {
            subj.clear();
            int[] sa = sView.data();
            int sn = sView.sizeInts();
            for (int i = 0; i < sn; i += 3) {
                int pi = predToDense.getOrDefault(sa[i + 1], -1);
                if (pi >= 0) subj.add(pi);
            }

            Index.TripleView oView = ops.getView(node);
            if (oView.sizeInts() == 0) return;

            obj.clear();
            int[] oa = oView.data();
            int on = oView.sizeInts();
            for (int i = 0; i < on; i += 3) {
                int pi = predToDense.getOrDefault(oa[i + 1], -1);
                if (pi >= 0) obj.add(pi);
            }

            accumulateCross(so, subj, obj); // S(left)=O(right)
            accumulateCross(os, obj, subj); // O(left)=S(right)
        });

        return new PPXStat(topPreds, predToDense, ss, oo, so, os);
    }

    private static int maxDensePredicates(long maxBytes) {
        // 4 matrices * P^2 * 8 bytes = 32 P^2
        if (maxBytes < 32L) return 1;
        long v = maxBytes / 32L;
        // floor(sqrt(v)) with doubles is fine here
        int k = (int) Math.floor(Math.sqrt((double) v));
        return Math.max(1, k);
    }

    // -------------------- helpers (same math as before) --------------------
    private static void accumulateSquare(long[][] M, LocalCounts c) {
        int k = c.size;
        for (int i = 0; i < k; i++) {
            int pi = c.ids[i];
            int ci = c.counts[i];
            for (int j = 0; j < k; j++) {
                int pj = c.ids[j];
                int cj = c.counts[j];
                M[pi][pj] += (long) ci * (long) cj;
            }
        }
    }

    private static void accumulateCross(long[][] M, LocalCounts left, LocalCounts right) {
        int kl = left.size;
        int kr = right.size;
        for (int i = 0; i < kl; i++) {
            int pi = left.ids[i];
            int ci = left.counts[i];
            for (int j = 0; j < kr; j++) {
                int pj = right.ids[j];
                int cj = right.counts[j];
                M[pi][pj] += (long) ci * (long) cj;
            }
        }
    }

    private static final class LocalCounts {
        int[] ids;
        int[] counts;
        int size;

        LocalCounts(int cap) {
            ids = new int[Math.max(8, cap)];
            counts = new int[ids.length];
        }

        void clear() { size = 0; }

        void add(int id) {
            for (int i = 0; i < size; i++) {
                if (ids[i] == id) { counts[i]++; return; }
            }
            if (size == ids.length) {
                int n = ids.length << 1;
                ids = Arrays.copyOf(ids, n);
                counts = Arrays.copyOf(counts, n);
            }
            ids[size] = id;
            counts[size] = 1;
            size++;
        }
    }

    // Primitive int->long map + topK
    private static final class IntLongMap {
        private static final int EMPTY = 0x80000000;

        int[] keys;
        long[] vals;
        int mask, size, threshold;

        IntLongMap(int expected) {
            int cap = tableSizeFor((int)(expected / 0.7f) + 1);
            keys = new int[cap];
            vals = new long[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
        }

        void addTo(int key, long delta) {
            if (size >= threshold) rehash(keys.length << 1);
            int idx = findSlot(key);
            if (keys[idx] == EMPTY) {
                keys[idx] = key;
                vals[idx] = delta;
                size++;
            } else {
                vals[idx] += delta;
            }
        }

        int getKeyAt(int i) { return keys[i]; }
        long getValAt(int i) { return vals[i]; }

        int findSlot(int key) {
            int h = mix(key);
            int idx = h & mask;
            while (true) {
                int k = keys[idx];
                if (k == EMPTY || k == key) return idx;
                idx = (idx + 1) & mask;
            }
        }

        void rehash(int newCap) {
            int cap = tableSizeFor(newCap);
            int[] oldK = keys;
            long[] oldV = vals;
            keys = new int[cap];
            vals = new long[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
            size = 0;
            for (int i = 0; i < oldK.length; i++) {
                int k = oldK[i];
                if (k != EMPTY) addTo(k, oldV[i]);
            }
        }

        int[] topKKeysByValue(int K) {
            // Gather pairs into arrays
            int n = size;
            int[] ks = new int[n];
            long[] vs = new long[n];
            int j = 0;
            for (int i = 0; i < keys.length; i++) {
                int k = keys[i];
                if (k != EMPTY) {
                    ks[j] = k;
                    vs[j] = vals[i];
                    j++;
                }
            }
            // partial select: sort by value desc (n is usually small for predicates)
            sortByValueDesc(ks, vs, 0, n - 1);

            if (K >= n) return ks;
            return Arrays.copyOf(ks, K);
        }

        private static void sortByValueDesc(int[] ks, long[] vs, int lo, int hi) {
            // quicksort
            int i = lo, j = hi;
            long pivot = vs[lo + ((hi - lo) >>> 1)];
            while (i <= j) {
                while (vs[i] > pivot) i++;
                while (vs[j] < pivot) j--;
                if (i <= j) {
                    long tv = vs[i]; vs[i] = vs[j]; vs[j] = tv;
                    int tk = ks[i];  ks[i] = ks[j];  ks[j] = tk;
                    i++; j--;
                }
            }
            if (lo < j) sortByValueDesc(ks, vs, lo, j);
            if (i < hi) sortByValueDesc(ks, vs, i, hi);
        }

        private static int mix(int x) {
            x ^= (x >>> 16);
            x *= 0x7feb352d;
            x ^= (x >>> 15);
            x *= 0x846ca68b;
            x ^= (x >>> 16);
            return x;
        }

        private static int tableSizeFor(int c) {
            int n = 1;
            while (n < c) n <<= 1;
            return n;
        }
    }
}
