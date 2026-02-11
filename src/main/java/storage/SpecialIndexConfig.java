package storage;

public final class SpecialIndexConfig {
    public final long maxBytes;          // hard cap
    public final boolean buildAsync;      // build in background thread
    public final int topKPredicates;      // 0 => auto based on maxBytes
    public final boolean allowSparse;     // if topK too small, can fallback sparse

    public SpecialIndexConfig(long maxBytes, boolean buildAsync, int topKPredicates, boolean allowSparse) {
        this.maxBytes = maxBytes;
        this.buildAsync = buildAsync;
        this.topKPredicates = topKPredicates;
        this.allowSparse = allowSparse;
    }

    public static SpecialIndexConfig ppxDefault64MBAsync() {
        return new SpecialIndexConfig(64L * 1024 * 1024, true, 0, true);
    }
}
