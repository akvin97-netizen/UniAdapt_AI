package storage;

/**
 * Predicate-Predicate statistics for join cardinality estimation.
 *
 * Stores matrices for 4 join types:
 *  SS: subject(p1) = subject(p2)
 *  OO: object(p1) = object(p2)
 *  SO: subject(p1) = object(p2)
 *  OS: object(p1) = subject(p2)
 *
 * Predicates are identified by their Dictionary int ids (pId).
 * Internally we compress predicate ids to dense indices [0..P-1].
 */
public final class PPXStat {

    public enum JoinType { SS, OO, SO, OS }

    private final int[] denseToPred;      // dense -> predicateId
    private final IntIntMap predToDense;  // predicateId -> dense
    private final long[][] ss, oo, so, os;

    PPXStat(int[] denseToPred,
            IntIntMap predToDense,
            long[][] ss,
            long[][] oo,
            long[][] so,
            long[][] os) {
        this.denseToPred = denseToPred;
        this.predToDense = predToDense;
        this.ss = ss;
        this.oo = oo;
        this.so = so;
        this.os = os;
    }

    public int predicateCount() {
        return denseToPred.length;
    }

    public long estimate(int pred1Id, int pred2Id, JoinType type) {
        int i = predToDense.getOrDefault(pred1Id, -1);
        int j = predToDense.getOrDefault(pred2Id, -1);
        if (i < 0 || j < 0) return 0L;
        switch (type) {
            case SS: return ss[i][j];
            case OO: return oo[i][j];
            case SO: return so[i][j];
            case OS: return os[i][j];
            default: return 0L;
        }
    }

    // ---------------------------
    // Primitive int->int map (open addressing)
    // ---------------------------
    static final class IntIntMap {
        private static final int EMPTY = 0x80000000;
        private int[] keys;
        private int[] vals;
        private int mask, size, threshold;

        IntIntMap(int expected) {
            int cap = tableSizeFor((int)(expected / 0.7f) + 1);
            keys = new int[cap];
            vals = new int[cap];
            java.util.Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
        }

        int getOrDefault(int key, int def) {
            int idx = findSlot(key);
            return (keys[idx] == EMPTY) ? def : vals[idx];
        }

        void put(int key, int val) {
            if (size >= threshold) rehash(keys.length << 1);
            int idx = findSlot(key);
            if (keys[idx] == EMPTY) {
                keys[idx] = key;
                vals[idx] = val;
                size++;
            } else {
                vals[idx] = val;
            }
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
            int[] oldK = keys;
            int[] oldV = vals;
            keys = new int[cap];
            vals = new int[cap];
            java.util.Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int)(cap * 0.7f);
            size = 0;
            for (int i = 0; i < oldK.length; i++) {
                int k = oldK[i];
                if (k != EMPTY) put(k, oldV[i]);
            }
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
