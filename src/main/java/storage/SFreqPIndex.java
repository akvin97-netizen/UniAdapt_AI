package storage;

import java.util.Arrays;

public final class SFreqPIndex {
    public final int freqPredId;
    private final int[] offsets; // length = maxNode+2
    private final int[] lens;    // length = maxNode+1
    private final int[] values;  // flat values

    public SFreqPIndex(int freqPredId, int[] offsets, int[] lens, int[] values) {
        this.freqPredId = freqPredId;
        this.offsets = offsets;
        this.lens = lens;
        this.values = values;
    }


    public static final SFreqPIndex EMPTY = new SFreqPIndex(0, new int[0], new int[0], new int[0]);




    /** True iff (s, freqPredId, v) exists. */
    public boolean hasValue(int s, int v) {
        if (s <= 0 || s >= lens.length) return false;
        int len = lens[s];
        if (len == 0) return false;

        int from = offsets[s];
        int to = from + len;

        // binary search in sorted slice
        int lo = from, hi = to - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int mv = values[mid];
            if (mv < v) lo = mid + 1;
            else if (mv > v) hi = mid - 1;
            else return true;
        }
        return false;
    }

    /** Number of values for node s (after dedupe). */
    public int size(int s) {
        if (s <= 0 || s >= lens.length) return 0;
        return lens[s];
    }

    /** Build from SPO using the chosen frequent predicate. */
    public static SFreqPIndex build(Index spo, int freqPredId, int maxNode) {
        int[] counts = new int[maxNode + 1];

        // pass 1: count
        spo.forEachBucket((sKey, view) -> {
            int[] d = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int s = d[i];
                int p = d[i + 1];
                if (p != freqPredId) continue;
                if (s > 0 && s <= maxNode) counts[s]++;
            }
        });

        // prefix sums
        int[] offsets = new int[maxNode + 2];
        for (int s = 1; s <= maxNode; s++) {
            offsets[s + 1] = offsets[s] + counts[s];
        }
        int total = offsets[maxNode + 1];

        int[] values = new int[total];
        int[] pos = Arrays.copyOf(offsets, offsets.length);

        // pass 2: fill
        spo.forEachBucket((sKey, view) -> {
            int[] d = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int s = d[i];
                int p = d[i + 1];
                int o = d[i + 2];
                if (p != freqPredId) continue;
                if (s > 0 && s <= maxNode) {
                    values[pos[s]++] = o;
                }
            }
        });

        // sort + dedupe each node slice; store final lengths
        int[] lens = new int[maxNode + 1];
        for (int s = 1; s <= maxNode; s++) {
            int from = offsets[s];
            int to = offsets[s + 1];
            int len = to - from;
            if (len == 0) continue;

            Arrays.sort(values, from, to);

            // dedupe in-place
            int w = from + 1;
            int last = values[from];
            for (int i = from + 1; i < to; i++) {
                int v = values[i];
                if (v != last) {
                    values[w++] = v;
                    last = v;
                }
            }
            lens[s] = w - from;
        }

        return new SFreqPIndex(freqPredId, offsets, lens, values);
    }




    public int firstValue(int s) {
        if (s <= 0 || s >= lens.length) return 0;
        int len = lens[s];
        if (len == 0) return 0;
        return values[offsets[s]]; // values are sorted; first is smallest
    }

}
