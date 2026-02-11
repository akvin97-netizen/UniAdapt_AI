package storage;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * High-performance Dictionary for mapping triple items (String) <-> int codes.
 *
 * Optimized for performance:
 * - HashMap for String -> int
 * - ArrayList for int -> String (dense ids)
 *
 * Thread-safety: NOT thread-safe. If you need concurrency, wrap externally or use a different impl.
 */
public final class Dictionary {

    private final HashMap<String, Integer> strToId;
    private final ArrayList<String> idToStr; // index = id (if startId == 0) OR index = id - startId (if startId > 0)
    private final int startId;               // 0 or 1 are typical
    private int nextId;

    /**
     * Default: ids start at 1 (0 can be reserved).
     */
    public Dictionary() {
        this(1, 1 << 20); // default expected size ~ 1M; change if needed
    }

    /**
     * @param startId 0 or 1 typically
     * @param expectedSize expected number of unique strings (pre-sizes structures for speed)
     */
    public Dictionary(int startId, int expectedSize) {
        if (startId < 0) throw new IllegalArgumentException("startId must be >= 0");
        if (expectedSize < 0) throw new IllegalArgumentException("expectedSize must be >= 0");

        this.startId = startId;
        this.nextId = startId;

        // Pre-size HashMap to reduce rehashing: capacity ~= expectedSize / loadFactor + 1
        // Default loadFactor is 0.75f.
        int capacity = (expectedSize == 0) ? 16 : (int) (expectedSize / 0.75f) + 1;
        this.strToId = new HashMap<>(capacity, 0.75f);

        // Pre-size reverse list
        this.idToStr = new ArrayList<>(Math.max(16, expectedSize));

        // If startId is 1, keep index aligned by placing a dummy at index 0.
        if (startId == 1) {
            idToStr.add(null); // id 0 unused; id 1 stored at index 1
        }
    }

    /**
     * Encode string to id. Creates a new id if not present.
     */
    public int encode(String value) {
        // For performance: no Objects.requireNonNull (extra call), do direct check
        if (value == null) throw new NullPointerException("value is null");

        Integer existing = strToId.get(value);
        if (existing != null) return existing;

        int id = nextId++;
        strToId.put(value, id);

        // Ensure reverse list can store at index 'id'
        if (startId == 0) {
            // id is 0..N-1, append is enough
            if (id == idToStr.size()) {
                idToStr.add(value);
            } else {
                // should never happen with dense ids, but safe
                ensureSize(id);
                idToStr.set(id, value);
            }
        } else {
            // startId==1 typically: id==size => append works
            if (id == idToStr.size()) {
                idToStr.add(value);
            } else {
                ensureSize(id);
                idToStr.set(id, value);
            }
        }

        return id;
    }

    /**
     * Try encode without creating. Returns -1 if missing.
     */
    public int tryEncode(String value) {
        if (value == null) return -1;
        Integer id = strToId.get(value);
        return (id == null) ? -1 : id;
    }

    /**
     * Decode id back to string. Returns null if id not present.
     */
    public String decode(int id) {
        if (id < startId) return null;
        if (id >= idToStr.size()) return null;
        return idToStr.get(id);
    }

    public int size() {
        return strToId.size();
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
        int target = idToStr.size() + additional;
        idToStr.ensureCapacity(target);

        // HashMap has no ensureCapacity method; rehash happens automatically.
        // Pre-sizing is handled via constructor expectedSize.
    }

    private void ensureSize(int index) {
        // grow list with nulls until index exists
        while (idToStr.size() <= index) idToStr.add(null);
    }
}
