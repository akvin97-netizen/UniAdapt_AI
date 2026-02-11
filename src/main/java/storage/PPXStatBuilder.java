package storage;


import storage.Index;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Builds PPXStat from existing SPO + OPS indexes.
 *
 * Complexity:
 * - O(total triples) to scan buckets
 * - plus per-node O(k^2) where k = #distinct predicates in that node bucket (typically small)
 *
 * Memory:
 * - O(P^2) long matrices (P = #predicates)
 */
public final class PPXStatBuilder {

    private PPXStatBuilder() {}

    public static PPXStat build(Index spo, Index ops) {
        if (spo.type() != Index.IndexType.SPO) throw new IllegalArgumentException("spo must be SPO");
        if (ops.type() != Index.IndexType.OPS) throw new IllegalArgumentException("ops must be OPS");

        // 1) Collect all predicate ids (from SPO buckets is enough; predicates appear there)
        IntSet predSet = new IntSet(1024);

        spo.forEachBucket((key, view) -> {
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                predSet.add(a[i + 1]); // p
            }
        });

        int P = predSet.size();
        int[] denseToPred = predSet.toArray(); // arbitrary order
        PPXStat.IntIntMap predToDense = new PPXStat.IntIntMap(P * 2);
        for (int i = 0; i < P; i++) predToDense.put(denseToPred[i], i);

        long[][] ss = new long[P][P];
        long[][] oo = new long[P][P];
        long[][] so = new long[P][P];
        long[][] os = new long[P][P];

        // Temporary counters (reused)
        LocalCounts subj = new LocalCounts(32);
        LocalCounts obj  = new LocalCounts(32);

        // 2) Build SS using SPO buckets (per subject node)
        spo.forEachBucket((node, view) -> {
            subj.clear();
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int p = a[i + 1];
                int pi = predToDense.getOrDefault(p, -1);
                if (pi >= 0) subj.add(pi);
            }
            accumulateSquare(ss, subj);
        });

        // 3) Build OO using OPS buckets (per object node)
        ops.forEachBucket((node, view) -> {
            obj.clear();
            int[] a = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int p = a[i + 1];
                int pi = predToDense.getOrDefault(p, -1);
                if (pi >= 0) obj.add(pi);
            }
            accumulateSquare(oo, obj);
        });

        // 4) Build SO and OS:
        // Need for each node: subjCounts from SPO[node] and objCounts from OPS[node].
        //
        // We'll iterate all SPO keys and cross with OPS[node] fetched by view (no need to iterate OPS keys too).
        spo.forEachBucket((node, subjView) -> {
            subj.clear();
            int[] sa = subjView.data();
            int sn = subjView.sizeInts();
            for (int i = 0; i < sn; i += 3) {
                int pi = predToDense.getOrDefault(sa[i + 1], -1);
                if (pi >= 0) subj.add(pi);
            }

            Index.TripleView objView = ops.getView(node);
            if (objView.sizeInts() == 0) return;

            obj.clear();
            int[] oa = objView.data();
            int on = objView.sizeInts();
            for (int i = 0; i < on; i += 3) {
                int pi = predToDense.getOrDefault(oa[i + 1], -1);
                if (pi >= 0) obj.add(pi);
            }

            // subject(left) = object(right): SO (left pred from subj, right pred from obj)
            accumulateCross(so, subj, obj);

            // object(left) = subject(right): OS (left pred from obj, right pred from subj)
            accumulateCross(os, obj, subj);
        });

        return new PPXStat(denseToPred, predToDense, ss, oo, so, os);
    }

    // ---------------------------
    // Accumulation helpers
    // ---------------------------

    // Add c[i]*c[j] to M[i][j] for all i,j in counts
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

    // Add left[i]*right[j] to M[i][j]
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

    // ---------------------------
    // Small per-bucket predicate counter (dense predicate ids)
    // ---------------------------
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
            // linear search: k is small per node bucket
            for (int i = 0; i < size; i++) {
                if (ids[i] == id) {
                    counts[i]++;
                    return;
                }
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

    // ---------------------------
    // Primitive int set (open addressing) for predicate collection
    // ---------------------------
    private static final class IntSet {
        private static final int EMPTY = 0x80000000;
        private int[] keys;
        private int mask, size, threshold;

        IntSet(int expected) {
            int cap = tableSizeFor((int)(expected / 0.7f) + 1);
            keys = new int[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
        }

        void add(int key) {
            if (size >= threshold) rehash(keys.length << 1);
            int idx = findSlot(key);
            if (keys[idx] == EMPTY) {
                keys[idx] = key;
                size++;
            }
        }

        int size() { return size; }

        int[] toArray() {
            int[] out = new int[size];
            int k = 0;
            for (int x : keys) if (x != EMPTY) out[k++] = x;
            return out;
        }

        private int findSlot(int key) {
            int h = mix(key);
            int idx = h & mask;
            while (true) {
                int k = keys[idx];
                if (k == EMPTY || k == key) return idx;
                idx = (idx + 1) & mask;
            }
        }

        private void rehash(int newCap) {
            int cap = tableSizeFor(newCap);
            int[] old = keys;
            keys = new int[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
            size = 0;
            for (int k : old) if (k != EMPTY) add(k);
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

