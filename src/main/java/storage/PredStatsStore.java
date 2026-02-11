package storage;

import java.util.Arrays;

public final class PredStatsStore {

    public static final class Stats {
        public final int p;
        public final int triples;
        public final int distinctS;
        public final int distinctO;
        public final double avgOut;
        public final double avgIn;

        Stats(int p, int triples, int distinctS, int distinctO) {
            this.p = p;
            this.triples = triples;
            this.distinctS = distinctS;
            this.distinctO = distinctO;
            this.avgOut = distinctS == 0 ? 0.0 : (double) triples / (double) distinctS;
            this.avgIn  = distinctO == 0 ? 0.0 : (double) triples / (double) distinctO;
        }
    }

    // very fast open-addressing map p -> Stats
    private final int[] keys;
    private final Stats[] vals;
    private final int mask;

    private PredStatsStore(int[] keys, Stats[] vals) {
        this.keys = keys;
        this.vals = vals;
        this.mask = keys.length - 1;
    }

    public Stats get(int p) {
        int i = mix(p) & mask;
        while (true) {
            int k = keys[i];
            if (k == Integer.MIN_VALUE) return null;
            if (k == p) return vals[i];
            i = (i + 1) & mask;
        }
    }

    public static PredStatsStore buildFromPSO(Index pso, int expectedPredicates) {
        int cap = 1;
        while (cap < (int)(expectedPredicates / 0.7f) + 1) cap <<= 1;

        int[] keys = new int[cap];
        Stats[] vals = new Stats[cap];
        Arrays.fill(keys, Integer.MIN_VALUE);
        int mask = cap - 1;

        pso.forEachBucket((pred, view) -> {
            int triples = view.sizeTriples();
            if (triples == 0) return;

            int[] data = view.data();
            int n = view.sizeInts();

            // PSO sorted by S then O => distinctS can be counted in one scan with no set
            int distinctS = 0;
            int lastS = Integer.MIN_VALUE;

            // distinctO needs a set, but done once per predicate (load time)
            IntHashSet oset = new IntHashSet(nextPow2(Math.max(16, triples * 2)));

            for (int i = 0; i < n; i += 3) {
                int s = data[i];
                int o = data[i + 2];
                if (s != lastS) { distinctS++; lastS = s; }
                oset.add(o);
            }

            Stats st = new Stats(pred, triples, distinctS, oset.size());

            // put into map
            int idx = mix(pred) & mask;
            while (keys[idx] != Integer.MIN_VALUE) idx = (idx + 1) & mask;
            keys[idx] = pred;
            vals[idx] = st;
        });

        return new PredStatsStore(keys, vals);
    }

    // ----- helpers -----
    private static int mix(int x) {
        x ^= (x >>> 16);
        x *= 0x7feb352d;
        x ^= (x >>> 15);
        x *= 0x846ca68b;
        x ^= (x >>> 16);
        return x;
    }
    private static int nextPow2(int x) {
        int n = 1;
        while (n < x) n <<= 1;
        return n;
    }

    private static final class IntHashSet {
        private static final int EMPTY = Integer.MIN_VALUE;
        private int[] table;
        private int size, mask, maxFill;

        IntHashSet(int capPow2) {
            int cap = nextPow2(Math.max(16, capPow2));
            table = new int[cap];
            Arrays.fill(table, EMPTY);
            mask = cap - 1;
            maxFill = (int)(cap * 0.7);
        }

        boolean add(int k) {
            if (size >= maxFill) rehash(table.length << 1);
            int i = mix(k) & mask;
            while (true) {
                int cur = table[i];
                if (cur == EMPTY) { table[i] = k; size++; return true; }
                if (cur == k) return false;
                i = (i + 1) & mask;
            }
        }

        int size() { return size; }

        private void rehash(int newCap) {
            int[] old = table;
            table = new int[newCap];
            Arrays.fill(table, EMPTY);
            mask = newCap - 1;
            maxFill = (int)(newCap * 0.7);
            size = 0;
            for (int k : old) if (k != EMPTY) add(k);
        }
    }
}
