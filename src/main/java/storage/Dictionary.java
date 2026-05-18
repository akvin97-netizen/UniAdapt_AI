package storage;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * Backward-compatible Dictionary API with URI prefix compaction.
 *
 * Public API is kept identical to the old Dictionary:
 *  - encode(String) -> int
 *  - tryEncode(String) -> int
 *  - decode(int) -> String
 *  - size(), reserve(), getStartId(), nextId()
 *
 * Internals:
 *  - If value is a URI (either "<http...>" or "http(s)://..."), store it as (prefixId, localId)
 *    where split point is last of '/' or '#'.
 *  - Otherwise (literals, _:blank nodes, etc.) store raw string as before.
 *
 * Decode reconstructs the original textual form:
 *  - URIs encoded with '<...>' decode back to '<...>'
 *  - URIs encoded without angle brackets decode back without them
 *  - Raw values decode exactly as stored
 *
 * Thread-safety: NOT thread-safe.
 */
public final class Dictionary {

    // --------- config ---------
    private final int startId;
    private int nextId;

    // --------- prefix/local dictionaries ---------
    private final HashMap<String, Integer> prefixToId;
    private final ArrayList<String> idToPrefix;

    private final HashMap<String, Integer> localToId;
    private final ArrayList<String> idToLocal;

    // --------- term storage ---------
    // termId -> prefixId/localId for URI terms; for RAW terms prefixId = -1 and localId = rawIndex (in idToRaw)
    private final ArrayList<Integer> idToPrefixId;
    private final ArrayList<Integer> idToLocalId;

    // RAW terms (literals, blank nodes, etc.)
    private final HashMap<String, Integer> rawToTermId;
    private final ArrayList<String> idToRaw; // indexed by rawIndex, not by termId

    // URI key -> termId (no boxing)
    // key packs: prefixId (<= 2^31-1), localId (<= 2^31-1), angleFlag (bit)
    private final LongIntOpenHashMap uriKeyToTermId;

    // For decode formatting: termId -> boolean angleWrapped for URI terms; false for raw terms
    private final ArrayList<Boolean> idToAngleWrapped;

    /**
     * Default: ids start at 1 (0 can be reserved).
     */
    public Dictionary() {
        this(1, 1 << 20, 1 << 16, 1 << 20);
    }

    /**
     * Kept signature-compatible with your old Dictionary(startId, expectedSize).
     * We use expectedSize as expected number of unique TERMS.
     */
    public Dictionary(int startId, int expectedSize) {
        this(startId, expectedSize, Math.max(16, expectedSize / 64), Math.max(16, expectedSize));
    }

    /**
     * Extended constructor if you want to tune expected sizes.
     *
     * @param startId          0 or 1 typically
     * @param expectedTerms    expected unique strings (terms)
     * @param expectedPrefixes expected unique URI prefixes
     * @param expectedLocals   expected unique local parts
     */
    public Dictionary(int startId, int expectedTerms, int expectedPrefixes, int expectedLocals) {
        if (startId < 0) throw new IllegalArgumentException("startId must be >= 0");
        if (expectedTerms < 0) throw new IllegalArgumentException("expectedTerms must be >= 0");
        if (expectedPrefixes < 0) throw new IllegalArgumentException("expectedPrefixes must be >= 0");
        if (expectedLocals < 0) throw new IllegalArgumentException("expectedLocals must be >= 0");

        this.startId = startId;
        this.nextId = startId;

        // Prefix dict
        this.prefixToId = new HashMap<>(capacityFor(expectedPrefixes), 0.75f);
        this.idToPrefix = new ArrayList<>(Math.max(16, expectedPrefixes));
        this.idToPrefix.add(null); // prefixId starts at 1; 0 reserved = "no prefix"

        // Local dict
        this.localToId = new HashMap<>(capacityFor(expectedLocals), 0.75f);
        this.idToLocal = new ArrayList<>(Math.max(16, expectedLocals));
        this.idToLocal.add(null); // localId starts at 1

        // Term tables (indexed by termId like before)
        this.idToPrefixId = new ArrayList<>(Math.max(16, expectedTerms));
        this.idToLocalId = new ArrayList<>(Math.max(16, expectedTerms));
        this.idToAngleWrapped = new ArrayList<>(Math.max(16, expectedTerms));

        // Raw terms
        this.rawToTermId = new HashMap<>(capacityFor(Math.max(16, expectedTerms / 4)), 0.75f);
        this.idToRaw = new ArrayList<>(Math.max(16, expectedTerms / 4));
        this.idToRaw.add(null); // rawIndex starts at 1 for convenience

        // URI key map
        this.uriKeyToTermId = new LongIntOpenHashMap(expectedTerms);

        // Align term arrays if startId == 1 (keep index aligned like your old impl)
        if (startId == 1) {
            idToPrefixId.add(null);
            idToLocalId.add(null);
            idToAngleWrapped.add(null);
        }
    }

    /**
     * Encode string to id. Creates a new id if not present.
     */
    public int encode(String value) {
        if (value == null) throw new NullPointerException("value is null");
        value = value.trim();
        if (value.isEmpty()) throw new IllegalArgumentException("value is empty");

        // Detect and normalize URI
        UriParts parts = tryParseUri(value);
        if (parts != null) {
            return encodeUri(parts);
        }

        // Otherwise store raw (literals, _:bnode, etc.)
        return encodeRaw(value);
    }

    /**
     * Try encode without creating. Returns -1 if missing.
     */
    public int tryEncode(String value) {
        if (value == null) return -1;
        value = value.trim();
        if (value.isEmpty()) return -1;

        UriParts parts = tryParseUri(value);
        if (parts != null) {
            int prefixId = parts.prefix.isEmpty() ? 0 : getIdOrMinusOne(prefixToId, parts.prefix);
            if (!parts.prefix.isEmpty() && prefixId == -1) return -1;

            int localId = getIdOrMinusOne(localToId, parts.local);
            if (localId == -1) return -1;

            long key = packUriKey(prefixId, localId, parts.angleWrapped);
            return uriKeyToTermId.getOrDefault(key, -1);
        }

        Integer id = rawToTermId.get(value);
        return (id == null) ? -1 : id;
    }

    /**
     * Decode id back to string. Returns null if id not present.
     */
    public String decode(int id) {
        if (id < startId) return null;
        if (id >= idToLocalId.size()) return null;

        Integer p = idToPrefixId.get(id);
        Integer l = idToLocalId.get(id);
        if (p == null || l == null) return null;

        // RAW term: prefixId == -1 and localId = rawIndex
        if (p == -1) {
            if (l <= 0 || l >= idToRaw.size()) return null;
            return idToRaw.get(l);
        }

        // URI term
        String local = (l <= 0 || l >= idToLocal.size()) ? null : idToLocal.get(l);
        if (local == null) return null;

        String prefix = "";
        if (p != 0) {
            prefix = (p >= 0 && p < idToPrefix.size()) ? idToPrefix.get(p) : null;
            if (prefix == null) return null;
        }

        boolean angle = Boolean.TRUE.equals(idToAngleWrapped.get(id));
        String uri = prefix + local;
        return angle ? "<" + uri + ">" : uri;
    }

    public int size() {
        // number of terms
        return nextId - startId;
    }

    public int getStartId() {
        return startId;
    }

    public int nextId() {
        return nextId;
    }

    /**
     * Optional: if you know you'll add N more entries, pre-grow to reduce reallocations.
     */
    public void reserve(int additional) {
        if (additional <= 0) return;

        int target = idToLocalId.size() + additional;
        idToPrefixId.ensureCapacity(target);
        idToLocalId.ensureCapacity(target);
        idToAngleWrapped.ensureCapacity(target);

        // raw strings will grow as needed; no strict way to predict ratio
    }

    // -------------------- internals --------------------

    private int encodeRaw(String raw) {
        Integer existing = rawToTermId.get(raw);
        if (existing != null) return existing;

        int termId = nextId++;

        // store raw string in separate list and keep index
        int rawIndex = idToRaw.size();
        idToRaw.add(raw);

        rawToTermId.put(raw, termId);

        ensureTermSize(termId);
        idToPrefixId.set(termId, -1);
        idToLocalId.set(termId, rawIndex);
        idToAngleWrapped.set(termId, false);

        return termId;
    }

    private int encodeUri(UriParts parts) {
        // encode prefix
        int prefixId = 0;
        if (!parts.prefix.isEmpty()) {
            Integer pid = prefixToId.get(parts.prefix);
            if (pid == null) {
                pid = idToPrefix.size(); // next prefix id (starts at 1)
                prefixToId.put(parts.prefix, pid);
                idToPrefix.add(parts.prefix);
            }
            prefixId = pid;
        }

        // encode local
        Integer localId = localToId.get(parts.local);
        if (localId == null) {
            localId = idToLocal.size(); // next local id (starts at 1)
            localToId.put(parts.local, localId);
            idToLocal.add(parts.local);
        }

        long key = packUriKey(prefixId, localId, parts.angleWrapped);
        int existing = uriKeyToTermId.getOrDefault(key, -1);
        if (existing != -1) return existing;

        int termId = nextId++;
        uriKeyToTermId.put(key, termId);

        ensureTermSize(termId);
        idToPrefixId.set(termId, prefixId);
        idToLocalId.set(termId, localId);
        idToAngleWrapped.set(termId, parts.angleWrapped);

        return termId;
    }

    private void ensureTermSize(int index) {
        while (idToPrefixId.size() <= index) idToPrefixId.add(null);
        while (idToLocalId.size() <= index) idToLocalId.add(null);
        while (idToAngleWrapped.size() <= index) idToAngleWrapped.add(null);
    }

    private static int capacityFor(int expectedSize) {
        if (expectedSize <= 0) return 16;
        return (int) (expectedSize / 0.75f) + 1;
    }

    private static int getIdOrMinusOne(HashMap<String, Integer> map, String key) {
        Integer v = map.get(key);
        return v == null ? -1 : v;
    }

    /**
     * Try parsing as URI:
     * - "<http://...>" or "<https://...>"
     * - "http://..." or "https://..."
     *
     * If not a URI, returns null.
     *
     * Split point is last of '/' or '#'.
     * prefix includes the delimiter (ending with '/' or '#').
     */
    private static UriParts tryParseUri(String s) {
        boolean angle = false;
        String uri = s;

        if (s.length() >= 2 && s.charAt(0) == '<' && s.charAt(s.length() - 1) == '>') {
            angle = true;
            uri = s.substring(1, s.length() - 1);
        }

        // quick scheme check
        if (!(uri.startsWith("http://") || uri.startsWith("https://"))) {
            return null;
        }

        int cut = lastSplitPos(uri);
        String prefix;
        String local;

        if (cut >= 0) {
            prefix = uri.substring(0, cut + 1);
            local = uri.substring(cut + 1);
        } else {
            prefix = "";
            local = uri;
        }

        // If local is empty (URI ends with '/' or '#'), keep whole as local to avoid weird empty local keys
        if (local.isEmpty()) {
            prefix = "";
            local = uri;
        }

        return new UriParts(prefix, local, angle);
    }

    private static int lastSplitPos(String uri) {
        int a = uri.lastIndexOf('/');
        int b = uri.lastIndexOf('#');
        return Math.max(a, b);
    }

    /**
     * Pack prefixId/localId/angleFlag into one long key.
     *
     * Layout:
     *   high 31 bits: prefixId (0..2^31-1)
     *   next 32 bits: localId  (0..2^32-1 but we keep in int range)
     *   low 1 bit    : angleFlag
     */
    private static long packUriKey(int prefixId, int localId, boolean angleWrapped) {
        long p = ((long) prefixId) & 0x7fffffffL;
        long l = ((long) localId) & 0xffffffffL;
        long a = angleWrapped ? 1L : 0L;
        return (p << 33) | (l << 1) | a;
    }

    private static final class UriParts {
        final String prefix;
        final String local;
        final boolean angleWrapped;

        UriParts(String prefix, String local, boolean angleWrapped) {
            this.prefix = prefix;
            this.local = local;
            this.angleWrapped = angleWrapped;
        }
    }

    // ----------------------------------------------------------------------
    // Minimal long->int open-addressing map (no boxing), for speed + low GC.
    // ----------------------------------------------------------------------
    static final class LongIntOpenHashMap {
        private static final float LOAD = 0.70f;

        private long[] keys;
        private int[] values;
        private byte[] states; // 0 empty, 1 filled
        private int size;
        private int mask;
        private int maxFill;

        LongIntOpenHashMap(int expected) {
            int cap = arraySize(Math.max(16, expected), LOAD);
            keys = new long[cap];
            values = new int[cap];
            states = new byte[cap];
            mask = cap - 1;
            maxFill = (int) (cap * LOAD);
        }

        int getOrDefault(long key, int def) {
            int pos = mix(key) & mask;
            while (states[pos] != 0) {
                if (keys[pos] == key) return values[pos];
                pos = (pos + 1) & mask;
            }
            return def;
        }

        void put(long key, int value) {
            if (size >= maxFill) rehash(keys.length << 1);

            int pos = mix(key) & mask;
            while (states[pos] != 0) {
                if (keys[pos] == key) {
                    values[pos] = value;
                    return;
                }
                pos = (pos + 1) & mask;
            }
            states[pos] = 1;
            keys[pos] = key;
            values[pos] = value;
            size++;
        }

        private void rehash(int newCap) {
            long[] oldK = keys;
            int[] oldV = values;
            byte[] oldS = states;

            keys = new long[newCap];
            values = new int[newCap];
            states = new byte[newCap];
            mask = newCap - 1;
            maxFill = (int) (newCap * LOAD);
            size = 0;

            for (int i = 0; i < oldK.length; i++) {
                if (oldS[i] == 1) put(oldK[i], oldV[i]);
            }
        }

        private static int arraySize(int expected, float f) {
            int s = 1;
            int target = (int) Math.ceil(expected / f);
            while (s < target) s <<= 1;
            return s;
        }

        private static int mix(long x) {
            x ^= (x >>> 33);
            x *= 0xff51afd7ed558ccdL;
            x ^= (x >>> 33);
            x *= 0xc4ceb9fe1a85ec53L;
            x ^= (x >>> 33);
            return (int) x;
        }
    }
}
