package storage;

import java.util.Arrays;

/**
 * Index over int-coded triples stored as flat int[]: [s,p,o, s,p,o, ...]
 *
 * IndexType defines the hashed key (first element in index order):
 *  - SPO: key = s, index order = (S, P, O)  => sort by P then O
 *  - OPS: key = o, index order = (O, P, S)  => sort by P then S
 *  - PSO: key = p, index order = (P, S, O)  => sort by S then O
 *
 * Thread-safety: NOT thread-safe.
 */
public final class Index {






    public enum IndexType { SPO, OPS, PSO }

    private final IndexType type;
    private final IntObjectMap<TripleBuffer> map;

    public static final int MULTI = Integer.MAX_VALUE;

    // sidecar directory: bucketKey -> group blocks
    private IntObjectMap<GroupBlocks> groupBlocks;


    public Index(IndexType type, int expectedDistinctKeys) {
        this.type = type;
        this.map = new IntObjectMap<>(Math.max(16, expectedDistinctKeys));
    }

    public IndexType type() {
        return type;
    }


    public void add(int s, int p, int o) {
        int key = keyOf(s, p, o);
        TripleBuffer buf = map.get(key);
        if (buf == null) {
            buf = new TripleBuffer(12); // 4 triples
            map.put(key, buf);
        }
        buf.add(s, p, o);
    }

    /**
     * Old behavior: return all triples for key (copy trimmed).
     */
    public int[] get(int key) {
        TripleBuffer buf = map.get(key);
        return (buf == null) ? new int[0] : buf.toTrimmedArray();
    }


    // In storage.Index

    /**
     * Count triples for key filtered by boundSecond/boundThird in INDEX ORDER.
     * 0 means unbound.
     * No allocations.
     *
     * SPO: key=S, second=P, third=O
     * OPS: key=O, second=P, third=S
     * PSO: key=P, second=S, third=O
     */
    public int count(int key, int boundSecond, int boundThird) {
        TripleBuffer buf = map.get(key);
        if (buf == null || buf.size == 0) return 0;

        if (boundSecond == 0 && boundThird == 0) {
            return buf.size / 3;
        }

        int[] data = buf.data;
        int n = buf.size;

        int cnt = 0;
        for (int i = 0; i < n; i += 3) {
            int s = data[i];
            int p = data[i + 1];
            int o = data[i + 2];

            int second = secondOf(type, s, p, o);
            int third  = thirdOf(type, s, p, o);

            if (boundSecond != 0 && second != boundSecond) continue;
            if (boundThird  != 0 && third  != boundThird)  continue;

            cnt++;
        }
        return cnt;
    }


    /**
     * New behavior: return triples for key filtered by the OTHER bounded elements in index-order.
     *
     * boundSecond / boundThird are the 2nd/3rd elements in the INDEX order (not storage order).
     *  - SPO: second=P, third=O
     *  - OPS: second=P, third=S
     *  - PSO: second=S, third=O
     *
     * Use 0 for "unbound" (no filter).
     *
     * Returns flat array in storage order: [s,p,o, s,p,o, ...]
     */
    public int[] get(int key, int boundSecond, int boundThird) {
        TripleBuffer buf = map.get(key);
        if (buf == null || buf.size == 0) return new int[0];

        // Fast path: no filters -> return copy trimmed
        if (boundSecond == 0 && boundThird == 0) {
            return buf.toTrimmedArray();
        }

        int[] data = buf.data;
        int n = buf.size;

        // Allocate worst-case (same size), then trim.
        int[] out = new int[n];
        int outSize = 0;

        for (int i = 0; i < n; i += 3) {
            int s = data[i];
            int p = data[i + 1];
            int o = data[i + 2];

            int second = secondOf(type, s, p, o);
            int third  = thirdOf(type, s, p, o);

            if (boundSecond != 0 && second != boundSecond) continue;
            if (boundThird  != 0 && third  != boundThird)  continue;

            out[outSize]     = s;
            out[outSize + 1] = p;
            out[outSize + 2] = o;
            outSize += 3;
        }

        return (outSize == out.length) ? out : Arrays.copyOf(out, outSize);
    }

    /**
     * No-allocation view of the entire bucket for key (unfiltered).
     */
    public TripleView getView(int key) {
        TripleBuffer buf = map.get(key);
        if (buf == null) return TripleView.EMPTY;
        return new TripleView(buf.data, buf.size);
    }

    /**
    * Returns the smallest key stored in this index.
    * Used to initialize traversal for LTJ. (NEW)
    */ 
    public int firstKey() { 

        final int[] first = { Integer.MAX_VALUE };

        map.forEachEntry((key, value) -> {
            if (key < first[0]) {
            first[0] = key;
            }
        });

        return first[0];
    }


    public GroupBlocks getGroupBlocks(int key) {
        if (groupBlocks == null) return GroupBlocks.EMPTY;
        GroupBlocks gb = groupBlocks.get(key);
        return (gb == null) ? GroupBlocks.EMPTY : gb;
    }

    public void buildGroupBlocks(final int[] primaryVal, final byte[] multiFlag) {
        groupBlocks = new IntObjectMap<>(16);

        map.forEachEntry((k, buf) -> {
            if (buf == null || buf.size == 0) return;
            groupBlocks.put(k, buildBlocksForBucket(buf.data, buf.size, type, primaryVal, multiFlag));
        });
    }


    /**
     * Sort all buckets in-place by (second, then third) element of the INDEX order:
     *  - SPO: P then O
     *  - OPS: P then S
     *  - PSO: S then O
     *
     * Call this after loading to speed up future filtered scans (better cache locality, optional binary search later).
     */
    public void sort() {
        map.forEachValue(new ValueConsumer<TripleBuffer>() {
            @Override public void accept(TripleBuffer buf) {
                if (buf != null && buf.size > 3) {
                    sortTriplesInPlace(buf.data, buf.size, type);
                }
            }
        });
    }

    public void sortWithFreqGroup(final int[] primaryVal, final byte[] multiFlag) {
        map.forEachValue(new ValueConsumer<TripleBuffer>() {
            @Override public void accept(TripleBuffer buf) {
                if (buf != null && buf.size > 3) {
                    sortTriplesInPlaceWithGroup(buf.data, buf.size, type, primaryVal, multiFlag);
                }
            }
        });
    }






    private static int groupValOfNode(int nodeId, int[] primaryVal, byte[] multiFlag) {
        if (nodeId <= 0 || nodeId >= primaryVal.length) return 0; // unknown
        return (multiFlag[nodeId] != 0) ? MULTI : primaryVal[nodeId]; // MULTI or primary or 0
    }

    private static void sortTriplesInPlaceWithGroup(int[] a, int sizeInts, IndexType type,
                                                    int[] primaryVal, byte[] multiFlag) {
        int nTriples = sizeInts / 3;
        if (nTriples <= 1) return;

        int[] stack = new int[64];
        int sp = 0;

        int lo = 0, hi = nTriples - 1;
        while (true) {
            while (lo < hi) {
                int i = lo, j = hi;
                int mid = lo + ((hi - lo) >>> 1);

                int ps = a[mid * 3];
                int pp = a[mid * 3 + 1];
                int po = a[mid * 3 + 2];

                int pivot2 = secondOf(type, ps, pp, po);
                int pivot3 = thirdOf(type, ps, pp, po);
                int pivotG = groupValOfNode(pivot3, primaryVal, multiFlag);

                while (i <= j) {
                    while (lessWithGroup(a, i, pivot2, pivotG, pivot3, type, primaryVal, multiFlag)) i++;
                    while (greaterWithGroup(a, j, pivot2, pivotG, pivot3, type, primaryVal, multiFlag)) j--;
                    if (i <= j) {
                        swapTriple(a, i, j);
                        i++; j--;
                    }
                }

                if (j - lo < hi - i) {
                    if (i < hi) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = i; stack[sp++] = hi;
                    }
                    hi = j;
                } else {
                    if (lo < j) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = lo; stack[sp++] = j;
                    }
                    lo = i;
                }
            }

            if (sp == 0) break;
            hi = stack[--sp];
            lo = stack[--sp];
        }
    }

    private static boolean lessWithGroup(int[] a, int tripleIndex,
                                         int pivot2, int pivotG, int pivot3,
                                         IndexType type, int[] primaryVal, byte[] multiFlag) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];

        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 < pivot2;

        int s3 = thirdOf(type, s, p, o);
        int g  = groupValOfNode(s3, primaryVal, multiFlag);
        if (g != pivotG) return g < pivotG;

        return s3 < pivot3;
    }

    private static boolean greaterWithGroup(int[] a, int tripleIndex,
                                            int pivot2, int pivotG, int pivot3,
                                            IndexType type, int[] primaryVal, byte[] multiFlag) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];

        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 > pivot2;

        int s3 = thirdOf(type, s, p, o);
        int g  = groupValOfNode(s3, primaryVal, multiFlag);
        if (g != pivotG) return g > pivotG;

        return s3 > pivot3;
    }

    private static GroupBlocks buildBlocksForBucket(int[] data, int sizeInts, IndexType type,
                                                    int[] primaryVal, byte[] multiFlag) {
        long[] keys = new long[8];
        int[] starts = new int[8];
        int blocks = 0;

        int prevSecond = Integer.MIN_VALUE;
        int prevGroup  = Integer.MIN_VALUE;

        for (int i = 0; i < sizeInts; i += 3) {
            int s = data[i], p = data[i + 1], o = data[i + 2];
            int second = secondOf(type, s, p, o);
            int third  = thirdOf(type, s, p, o);
            int g      = groupValOfNode(third, primaryVal, multiFlag);

            if (second != prevSecond || g != prevGroup) {
                if (blocks == keys.length) {
                    keys = Arrays.copyOf(keys, keys.length << 1);
                    starts = Arrays.copyOf(starts, starts.length << 1);
                }
                keys[blocks] = (((long) second) << 32) | (g & 0xffffffffL);
                starts[blocks] = i;
                blocks++;

                prevSecond = second;
                prevGroup = g;
            }
        }

        if (blocks == 0) return GroupBlocks.EMPTY;
        keys = Arrays.copyOf(keys, blocks);
        starts = Arrays.copyOf(starts, blocks);
        return new GroupBlocks(keys, starts, blocks, sizeInts);
    }








    private int keyOf(int s, int p, int o) {
        switch (type) {
            case SPO: return s;
            case OPS: return o;
            case PSO: return p;
            default:  throw new IllegalStateException("Unknown type: " + type);
        }
    }

    // ---------------------------
    // TripleView (no copy)
    // ---------------------------
    public static final class TripleView {
        public static final TripleView EMPTY = new TripleView(new int[0], 0);
        private final int[] data;
        private final int sizeInts;

        private TripleView(int[] data, int sizeInts) {
            this.data = data;
            this.sizeInts = sizeInts;
        }

        public int[] data() { return data; }
        public int sizeInts() { return sizeInts; }
        public int sizeTriples() { return sizeInts / 3; }
    }



    public static final class GroupBlocks {
        public static final GroupBlocks EMPTY = new GroupBlocks(new long[0], new int[0], 0, 0);

        // packedKey = (second << 32) | (groupVal & 0xffffffff)
        private final long[] packedKeys;
        private final int[] starts;        // start offsets in int[] (multiple of 3)
        private final int size;            // number of blocks
        private final int bucketSizeInts;  // needed for end of last block

        private GroupBlocks(long[] packedKeys, int[] starts, int size, int bucketSizeInts) {
            this.packedKeys = packedKeys;
            this.starts = starts;
            this.size = size;
            this.bucketSizeInts = bucketSizeInts;
        }

        public int find(int second, int groupVal) {
            long key = pack(second, groupVal);
            int lo = 0, hi = size - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long v = packedKeys[mid];
                if (v < key) lo = mid + 1;
                else if (v > key) hi = mid - 1;
                else return mid;
            }
            return -1;
        }

        public int startIntAt(int i) { return starts[i]; }
        public int endIntAt(int i) { return (i + 1 < size) ? starts[i + 1] : bucketSizeInts; }

        private static long pack(int second, int groupVal) {
            return (((long) second) << 32) | (groupVal & 0xffffffffL);
        }
    }


    // ---------------------------
    // TripleBuffer
    // ---------------------------
    private static final class TripleBuffer {
        private int[] data;
        private int size; // ints used (multiple of 3)

        TripleBuffer(int initialCapacityInts) {
            int cap = Math.max(3, initialCapacityInts);
            cap = cap + ((3 - (cap % 3)) % 3);
            this.data = new int[cap];
        }

        void add(int s, int p, int o) {
            int n = size + 3;
            if (n > data.length) {
                int newCap = Math.max(n, data.length << 1);
                newCap = newCap + ((3 - (newCap % 3)) % 3);
                data = Arrays.copyOf(data, newCap);
            }
            data[size] = s;
            data[size + 1] = p;
            data[size + 2] = o;
            size = n;
        }

        int[] toTrimmedArray() {
            return (size == data.length) ? data.clone() : Arrays.copyOf(data, size);
        }
    }

    // ---------------------------
    // Sorting (in-place on flat triples)
    // ---------------------------
    private static int secondOf(IndexType t, int s, int p, int o) {
        switch (t) {
            case SPO: return p; // S-P-O => sort by P
            case OPS: return p; // O-P-S => sort by P
            case PSO: return s; // P-S-O => sort by S
            default:  return 0;
        }
    }

    private static int thirdOf(IndexType t, int s, int p, int o) {
        switch (t) {
            case SPO: return o; // then O
            case OPS: return s; // then S
            case PSO: return o; // then O
            default:  return 0;
        }
    }

    private static void sortTriplesInPlace(int[] a, int sizeInts, IndexType type) {
        // iterative quicksort on triple indices [0..nTriples-1]
        int nTriples = sizeInts / 3;
        if (nTriples <= 1) return;

        int[] stack = new int[64]; // grows if needed
        int sp = 0;

        int lo = 0, hi = nTriples - 1;
        while (true) {
            while (lo < hi) {
                int i = lo, j = hi;
                int mid = lo + ((hi - lo) >>> 1);

                // pivot triple at mid
                int ps = a[mid * 3];
                int pp = a[mid * 3 + 1];
                int po = a[mid * 3 + 2];
                int pivot2 = secondOf(type, ps, pp, po);
                int pivot3 = thirdOf(type, ps, pp, po);

                while (i <= j) {
                    while (less(a, i, pivot2, pivot3, type)) i++;
                    while (greater(a, j, pivot2, pivot3, type)) j--;
                    if (i <= j) {
                        swapTriple(a, i, j);
                        i++;
                        j--;
                    }
                }

                // Recurse on smaller part first (stack the larger) to limit stack depth
                if (j - lo < hi - i) {
                    if (i < hi) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = i;
                        stack[sp++] = hi;
                    }
                    hi = j;
                } else {
                    if (lo < j) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = lo;
                        stack[sp++] = j;
                    }
                    lo = i;
                }
            }

            if (sp == 0) break;
            hi = stack[--sp];
            lo = stack[--sp];
        }
    }

    private static boolean less(int[] a, int tripleIndex, int pivot2, int pivot3, IndexType type) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];
        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 < pivot2;
        int s3 = thirdOf(type, s, p, o);
        return s3 < pivot3;
    }

    private static boolean greater(int[] a, int tripleIndex, int pivot2, int pivot3, IndexType type) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];
        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 > pivot2;
        int s3 = thirdOf(type, s, p, o);
        return s3 > pivot3;
    }

    private static void swapTriple(int[] a, int ti, int tj) {
        if (ti == tj) return;
        int i = ti * 3;
        int j = tj * 3;

        int t0 = a[i];     int t1 = a[i + 1]; int t2 = a[i + 2];
        a[i]     = a[j];   a[i + 1] = a[j + 1]; a[i + 2] = a[j + 2];
        a[j]     = t0;     a[j + 1] = t1;       a[j + 2] = t2;
    }

    // ---------------------------
    // Fast int -> object map
    // ---------------------------
    private interface ValueConsumer<V> {
        void accept(V v);
    }

    private static final class IntObjectMap<V> {
        private static final int EMPTY = 0x80000000; // Integer.MIN_VALUE

        private int[] keys;
        private Object[] values;
        private int mask;
        private int size;
        private int threshold;

        IntObjectMap(int expectedSize) {
            int cap = tableSizeFor((int) (expectedSize / 0.7f) + 1);
            keys = new int[cap];
            values = new Object[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int) (cap * 0.7f);
        }

        @SuppressWarnings("unchecked")
        V get(int key) {
            int idx = findSlot(key);
            if (keys[idx] == EMPTY) return null;
            return (V) values[idx];
        }

        void put(int key, V value) {
            if (size >= threshold) rehash(keys.length << 1);
            int idx = findSlot(key);
            if (keys[idx] == EMPTY) {
                keys[idx] = key;
                values[idx] = value;
                size++;
            } else {
                values[idx] = value;
            }
        }

        void forEachValue(ValueConsumer<V> consumer) {
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] != EMPTY) {
                    @SuppressWarnings("unchecked")
                    V v = (V) values[i];
                    consumer.accept(v);
                }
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
            Object[] oldV = values;

            keys = new int[cap];
            values = new Object[cap];
            Arrays.fill(keys, EMPTY);
            mask = cap - 1;
            threshold = (int) (cap * 0.7f);
            size = 0;

            for (int i = 0; i < oldK.length; i++) {
                int k = oldK[i];
                if (k != EMPTY) {
                    @SuppressWarnings("unchecked")
                    V v = (V) oldV[i];
                    put(k, v);
                }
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

        // inside Index.IntObjectMap (private)
        private interface EntryConsumer<V> {
            void accept(int key, V value);
        }

        private void forEachEntry(EntryConsumer<V> consumer) {
            for (int i = 0; i < keys.length; i++) {
                int k = keys[i];
                if (k != EMPTY) {
                    @SuppressWarnings("unchecked")
                    V v = (V) values[i];
                    consumer.accept(k, v);
                }
            }
        }



    }

    // inside storage.Index (public)
    public interface BucketConsumer {
        void accept(int key, TripleView view);
    }

    public void forEachBucket(BucketConsumer consumer) {
        map.forEachEntry((k, buf) -> {
            if (buf != null && buf.size > 0) {
                consumer.accept(k, new TripleView(buf.data, buf.size));
            }
        });
    }




    public void sortWithType(final int[] nodeType) {
        map.forEachValue(buf -> {
            if (buf != null && buf.size > 3) {
                sortTriplesInPlaceWithType(buf.data, buf.size, type, nodeType);
            }
        });
    }

    private static int typeOfNode(int nodeId, int[] nodeType) {
        return (nodeId > 0 && nodeId < nodeType.length) ? nodeType[nodeId] : 0;
    }

    private static void sortTriplesInPlaceWithType(int[] a, int sizeInts, IndexType type, int[] nodeType) {
        int nTriples = sizeInts / 3;
        if (nTriples <= 1) return;

        int[] stack = new int[64];
        int sp = 0;

        int lo = 0, hi = nTriples - 1;
        while (true) {
            while (lo < hi) {
                int i = lo, j = hi;
                int mid = lo + ((hi - lo) >>> 1);

                int ps = a[mid * 3];
                int pp = a[mid * 3 + 1];
                int po = a[mid * 3 + 2];

                int pivot2 = secondOf(type, ps, pp, po);
                int pivot3 = thirdOf(type, ps, pp, po);
                int pivotT = typeOfNode(pivot3, nodeType);

                while (i <= j) {
                    while (lessWithType(a, i, pivot2, pivotT, pivot3, type, nodeType)) i++;
                    while (greaterWithType(a, j, pivot2, pivotT, pivot3, type, nodeType)) j--;
                    if (i <= j) {
                        swapTriple(a, i, j);
                        i++; j--;
                    }
                }

                if (j - lo < hi - i) {
                    if (i < hi) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = i; stack[sp++] = hi;
                    }
                    hi = j;
                } else {
                    if (lo < j) {
                        if (sp + 2 > stack.length) stack = Arrays.copyOf(stack, stack.length << 1);
                        stack[sp++] = lo; stack[sp++] = j;
                    }
                    lo = i;
                }
            }

            if (sp == 0) break;
            hi = stack[--sp];
            lo = stack[--sp];
        }
    }

    private static boolean lessWithType(int[] a, int tripleIndex,
                                        int pivot2, int pivotT, int pivot3,
                                        IndexType type, int[] nodeType) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];

        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 < pivot2;

        int s3 = thirdOf(type, s, p, o);
        int t  = typeOfNode(s3, nodeType);
        if (t != pivotT) return t < pivotT;

        return s3 < pivot3;
    }

    private static boolean greaterWithType(int[] a, int tripleIndex,
                                           int pivot2, int pivotT, int pivot3,
                                           IndexType type, int[] nodeType) {
        int base = tripleIndex * 3;
        int s = a[base], p = a[base + 1], o = a[base + 2];

        int s2 = secondOf(type, s, p, o);
        if (s2 != pivot2) return s2 > pivot2;

        int s3 = thirdOf(type, s, p, o);
        int t  = typeOfNode(s3, nodeType);
        if (t != pivotT) return t > pivotT;

        return s3 > pivot3;
    }





    public void buildTypeBlocks(final int[] nodeType) {
        if (typeBlocks == null) {
            // same expected size as main map is fine
            typeBlocks = new IntObjectMap<>(16);
        } else {
            // rebuild (simple way)
            typeBlocks = new IntObjectMap<>(16);
        }

        map.forEachEntry((k, buf) -> {
            if (buf == null || buf.size == 0) return;
            TypeBlocks tb = buildBlocksForBucket(buf.data, buf.size, type, nodeType);
            typeBlocks.put(k, tb);
        });
    }



    private static TypeBlocks buildBlocksForBucket(int[] data, int sizeInts, IndexType type, int[] nodeType) {
        // dynamic grow
        long[] keys = new long[8];
        int[] starts = new int[8];
        int blocks = 0;

        int prevSecond = Integer.MIN_VALUE;
        int prevType   = Integer.MIN_VALUE;

        for (int i = 0; i < sizeInts; i += 3) {
            int s = data[i];
            int p = data[i + 1];
            int o = data[i + 2];

            int second = secondOf(type, s, p, o);
            int third  = thirdOf(type, s, p, o);
            int t      = typeOfNode(third, nodeType); // type(third) depends on index

            if (second != prevSecond || t != prevType) {
                if (blocks == keys.length) {
                    keys = Arrays.copyOf(keys, keys.length << 1);
                    starts = Arrays.copyOf(starts, starts.length << 1);
                }
                keys[blocks] = (((long) second) << 32) | (t & 0xffffffffL);
                starts[blocks] = i;
                blocks++;

                prevSecond = second;
                prevType = t;
            }
        }

        if (blocks == 0) return TypeBlocks.EMPTY;
        if (blocks != keys.length) {
            keys = Arrays.copyOf(keys, blocks);
            starts = Arrays.copyOf(starts, blocks);
        }
        return new TypeBlocks(keys, starts, blocks, sizeInts);
    }



    // Side-car directory: for each bucket-key => blocks of (second,type) -> range
    private IntObjectMap<TypeBlocks> typeBlocks; // built after sortWithType()

    public TypeBlocks getTypeBlocks(int key) {
        if (typeBlocks == null) return TypeBlocks.EMPTY;
        TypeBlocks tb = typeBlocks.get(key);
        return (tb == null) ? TypeBlocks.EMPTY : tb;
    }




    public static final class TypeBlocks {
        public static final TypeBlocks EMPTY = new TypeBlocks(new long[0], new int[0], 0, 0);

        // packedKey = (second<<32) | (type & 0xffffffff)
        private final long[] packedKeys;  // sorted by construction
        private final int[]  starts;      // int-offsets into bucket data (multiple of 3)
        private final int    size;        // number of blocks
        private final int    bucketSizeInts;

        private TypeBlocks(long[] packedKeys, int[] starts, int size, int bucketSizeInts) {
            this.packedKeys = packedKeys;
            this.starts = starts;
            this.size = size;
            this.bucketSizeInts = bucketSizeInts;
        }

        public int blocks() { return size; }

        public long packedKeyAt(int i) { return packedKeys[i]; }
        public int startIntAt(int i) { return starts[i]; }
        public int endIntAt(int i) { return (i + 1 < size) ? starts[i + 1] : bucketSizeInts; }

        /** Find block index for exact (second,type). Returns -1 if missing. */
        public int find(int second, int type) {
            long key = pack(second, type);
            int lo = 0, hi = size - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long v = packedKeys[mid];
                if (v < key) lo = mid + 1;
                else if (v > key) hi = mid - 1;
                else return mid;
            }
            return -1;
        }

        /** Range of blocks that share the same second. Returns [lo, hi) as two ints packed in a long. */
        public long rangeForSecond(int second) {
            if (size == 0) return 0L;
            long loKey = pack(second, 0);
            long hiKey = pack(second, Integer.MAX_VALUE);

            int lo = lowerBound(packedKeys, size, loKey);
            int hi = upperBound(packedKeys, size, hiKey);
            return (((long) lo) << 32) | (hi & 0xffffffffL);
        }

        private static int lowerBound(long[] a, int n, long key) {
            int lo = 0, hi = n;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (a[mid] < key) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }

        private static int upperBound(long[] a, int n, long key) {
            int lo = 0, hi = n;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (a[mid] <= key) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }

        private static long pack(int second, int type) {
            return (((long) second) << 32) | (type & 0xffffffffL);
        }
    }




}
