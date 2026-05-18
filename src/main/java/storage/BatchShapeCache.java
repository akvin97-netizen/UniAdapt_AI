package storage;

import query.QueryExecutor;
import query.QueryParser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cache for query families that differ only by one bound subject/object constant.
 *
 * A cached family stores the result of a generalized query where that one constant
 * is replaced by a fresh variable. Rows are indexed by the value of that variable.
 */
public final class BatchShapeCache {

    public interface QueryRunner {
        QueryExecutor.Result run(QueryParser.ParsedQuery query) throws Exception;
    }

    public interface ProgressListener {
        void onAnalyzeProgress(int doneQueries, int totalQueries);
        void onBuildProgress(String stage, int completedFamilies, int totalFamilies);
    }

    public static final class Config {
        public final int maxEntries;
        public final long maxTotalCells;
        public final int maxEntryRows;
        public final int minFamilySize;
        public final int maxBuildsPerBatch;

        public Config(int maxEntries,
                      long maxTotalCells,
                      int maxEntryRows,
                      int minFamilySize,
                      int maxBuildsPerBatch) {
            if (maxEntries < 1) throw new IllegalArgumentException("maxEntries must be >= 1");
            if (maxTotalCells < 1L) throw new IllegalArgumentException("maxTotalCells must be >= 1");
            if (maxEntryRows < 1) throw new IllegalArgumentException("maxEntryRows must be >= 1");
            if (minFamilySize < 1) throw new IllegalArgumentException("minFamilySize must be >= 1");
            if (maxBuildsPerBatch < 1) throw new IllegalArgumentException("maxBuildsPerBatch must be >= 1");
            this.maxEntries = maxEntries;
            this.maxTotalCells = maxTotalCells;
            this.maxEntryRows = maxEntryRows;
            this.minFamilySize = minFamilySize;
            this.maxBuildsPerBatch = maxBuildsPerBatch;
        }
    }

    public static final class WarmStats {
        public int parsedQueries;
        public int candidateFamilies;
        public int built;
        public int fullBuilt;
        public int partialBuilt;
        public int alreadyCached;
        public int skippedTooSmall;
        public int skippedTooLarge;
        public int skippedByBudget;
        public int evicted;
        public int cacheEntries;
        public long cacheCells;
    }

    public static final class Snapshot {
        public final int entryCount;
        public final long totalCells;
        public final long hits;
        public final long misses;
        public final long builds;
        public final long evictions;

        Snapshot(int entryCount, long totalCells, long hits, long misses, long builds, long evictions) {
            this.entryCount = entryCount;
            this.totalCells = totalCells;
            this.hits = hits;
            this.misses = misses;
            this.builds = builds;
            this.evictions = evictions;
        }
    }

    public static final class ReusableFamily {
        public final QueryParser.ParsedQuery generalizedQuery;
        public final int[] parameterValues;
        public final int count;

        ReusableFamily(QueryParser.ParsedQuery generalizedQuery, int[] parameterValues, int count) {
            this.generalizedQuery = generalizedQuery;
            this.parameterValues = parameterValues;
            this.count = count;
        }
    }

    public static final class Lookup {
        private final QueryParser.ParsedQuery query;
        private final int cols;
        private final RowsBlock rows;

        Lookup(QueryParser.ParsedQuery query, int cols, RowsBlock rows) {
            this.query = query;
            this.cols = cols;
            this.rows = rows;
        }

        public int rowCount() {
            return rows.rowCount;
        }

        public QueryExecutor.Result toResult(Dictionary dict) {
            if (dict == null) throw new NullPointerException("dict");
            QueryExecutor.BindingTable table = new QueryExecutor.BindingTable(cols, Math.max(1, rows.rowCount));
            table.data = Arrays.copyOf(rows.data, rows.data.length);
            table.rowCount = rows.rowCount;
            return new QueryExecutor.Result(dict, query, selectVarIds(query), table);
        }
    }

    private static final int PARAM_MARKER = Integer.MIN_VALUE;

    private final Config cfg;
    private final LinkedHashMap<TemplateKey, CacheEntry> entries =
            new LinkedHashMap<TemplateKey, CacheEntry>(16, 0.75f, true);

    private long totalCells;
    private long hits;
    private long misses;
    private long builds;
    private long evictions;

    public BatchShapeCache(Config cfg) {
        this.cfg = (cfg == null) ? new Config(1, 4_000_000L, 250_000, 2, 1) : cfg;
    }

    public Lookup peekLookup(QueryParser.ParsedQuery query) {
        return lookupInternal(query, false);
    }

    public Lookup tryLookup(QueryParser.ParsedQuery query) {
        return lookupInternal(query, true);
    }

    public boolean hasReusableFamily(List<QueryParser.ParsedQuery> queries) {
        if (queries == null) throw new NullPointerException("queries");
        return bestFamily(queries) != null;
    }

    public QueryParser.ParsedQuery bestReusableQuery(List<QueryParser.ParsedQuery> queries) {
        if (queries == null) throw new NullPointerException("queries");
        ReusableFamily fam = bestReusableFamily(queries);
        return fam == null ? null : fam.generalizedQuery;
    }

    public ReusableFamily bestReusableFamily(List<QueryParser.ParsedQuery> queries) {
        if (queries == null) throw new NullPointerException("queries");
        FamilyPlan fam = bestFamily(queries);
        if (fam == null) return null;
        return new ReusableFamily(
                generalize(fam.sampleQuery, fam.sample),
                sortedParameterValues(fam),
                fam.count
        );
    }

    private Lookup lookupInternal(QueryParser.ParsedQuery query, boolean countStats) {
        if (query == null) throw new NullPointerException("query");

        List<Candidate> candidates = candidatesOf(query);
        for (int i = 0; i < candidates.size(); i++) {
            Candidate cand = candidates.get(i);
            CacheEntry entry = getEntry(cand.key);
            if (entry != null) {
                Lookup lookup = entry.lookup(query, cand.parameterValue);
                if (lookup != null) {
                    if (countStats) recordHit();
                    return lookup;
                }
            }
        }

        if (countStats) recordMiss();
        return null;
    }

    public WarmStats warmFromBatch(List<QueryParser.ParsedQuery> queries, QueryRunner runner) {
        return warmFromBatch(queries, runner, null);
    }

    public WarmStats warmFromBatch(List<QueryParser.ParsedQuery> queries,
                                   QueryRunner runner,
                                   ProgressListener progressListener) {
        if (queries == null) throw new NullPointerException("queries");
        if (runner == null) throw new NullPointerException("runner");

        WarmStats stats = new WarmStats();
        HashMap<TemplateKey, FamilyPlan> families = new HashMap<TemplateKey, FamilyPlan>();

        if (progressListener != null) {
            progressListener.onAnalyzeProgress(0, queries.size());
            progressListener.onBuildProgress("ANALYZING", 0, 0);
        }

        for (int i = 0; i < queries.size(); i++) {
            QueryParser.ParsedQuery q = queries.get(i);
            if (q == null) continue;
            stats.parsedQueries++;

            List<Candidate> candidates = candidatesOf(q);
            for (int j = 0; j < candidates.size(); j++) {
                Candidate cand = candidates.get(j);
                FamilyPlan fam = families.get(cand.key);
                if (fam == null) {
                    fam = new FamilyPlan(cand.key, q, cand);
                    families.put(cand.key, fam);
                }
                fam.count++;
                fam.observeParameter(cand.parameterValue, q);
            }
            if (progressListener != null) progressListener.onAnalyzeProgress(i + 1, queries.size());
        }

        ArrayList<FamilyPlan> eligible = new ArrayList<FamilyPlan>(families.size());
        for (FamilyPlan fam : families.values()) {
            if (fam.count < cfg.minFamilySize || fam.distinctParameterCount() < 2) {
                stats.skippedTooSmall++;
                continue;
            }
            eligible.add(fam);
        }

        Collections.sort(eligible, new Comparator<FamilyPlan>() {
            @Override
            public int compare(FamilyPlan a, FamilyPlan b) {
                int byCount = Integer.compare(b.count, a.count);
                if (byCount != 0) return byCount;
                return Integer.compare(b.distinctParameterCount(), a.distinctParameterCount());
            }
        });

        stats.candidateFamilies = eligible.size();

        int buildsRemaining = cfg.maxBuildsPerBatch;
        int totalFamiliesToBuild = Math.min(eligible.size(), buildsRemaining);
        if (progressListener != null) progressListener.onBuildProgress("SELECTING_FAMILY", 0, totalFamiliesToBuild);

        int completedFamilies = 0;
        for (int i = 0; i < eligible.size(); i++) {
            FamilyPlan fam = eligible.get(i);

            CacheEntry existing = getEntry(fam.key);
            if (existing != null && existing.complete) {
                stats.alreadyCached++;
                continue;
            }

            if (buildsRemaining <= 0) {
                stats.skippedByBudget++;
                continue;
            }

            QueryParser.ParsedQuery generalized = generalize(fam.sampleQuery, fam.sample);
            CacheEntry entry = null;
            boolean partial = false;
            try {
                if (progressListener != null) {
                    progressListener.onBuildProgress("EXECUTING_GENERALIZED_QUERY", completedFamilies, totalFamiliesToBuild);
                }
                QueryExecutor.Result res = runner.run(generalized);

                if (progressListener != null) {
                    progressListener.onBuildProgress("INDEXING_RESULTS", completedFamilies, totalFamiliesToBuild);
                }
                entry = buildEntry(fam.sampleQuery, generalized, res);
                if (entry == null) {
                    entry = buildPartialEntry(fam.sampleQuery, generalized, res, fam.params);
                    partial = entry != null;
                }
            } catch (Throwable t) {
                entry = null;
            }

            if (entry == null) {
                if (progressListener != null) {
                    progressListener.onBuildProgress("BUILDING_PARTIAL_CACHE", completedFamilies, totalFamiliesToBuild);
                }
                try {
                    entry = buildPartialEntryFromBoundQueries(fam, runner);
                } catch (Throwable t) {
                    entry = null;
                }
                partial = entry != null;
            }
            if (entry == null) {
                stats.skippedTooLarge++;
                continue;
            }

            PutOutcome out = putOrMerge(fam.key, entry);
            if (out.inserted) {
                stats.built++;
                if (partial) stats.partialBuilt++;
                else stats.fullBuilt++;
                stats.evicted += out.evicted;
                buildsRemaining--;
                completedFamilies++;
                if (progressListener != null) {
                    progressListener.onBuildProgress("FAMILY_BUILT", completedFamilies, totalFamiliesToBuild);
                }
            } else {
                stats.alreadyCached++;
            }
        }

        Snapshot snap = snapshot();
        stats.cacheEntries = snap.entryCount;
        stats.cacheCells = snap.totalCells;
        if (progressListener != null) {
            progressListener.onBuildProgress("DONE", completedFamilies, totalFamiliesToBuild);
        }
        return stats;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(entries.size(), totalCells, hits, misses, builds, evictions);
    }

    private FamilyPlan bestFamily(List<QueryParser.ParsedQuery> queries) {
        HashMap<TemplateKey, FamilyPlan> families = new HashMap<TemplateKey, FamilyPlan>();
        for (int i = 0; i < queries.size(); i++) {
            QueryParser.ParsedQuery q = queries.get(i);
            if (q == null) continue;
            List<Candidate> candidates = candidatesOf(q);
            for (int j = 0; j < candidates.size(); j++) {
                Candidate cand = candidates.get(j);
                FamilyPlan fam = families.get(cand.key);
                if (fam == null) {
                    fam = new FamilyPlan(cand.key, q, cand);
                    families.put(cand.key, fam);
                }
                fam.count++;
                fam.observeParameter(cand.parameterValue, q);
            }
        }

        ArrayList<FamilyPlan> eligible = new ArrayList<FamilyPlan>(families.size());
        for (FamilyPlan fam : families.values()) {
            if (fam.count >= cfg.minFamilySize && fam.distinctParameterCount() >= 2) eligible.add(fam);
        }
        if (eligible.isEmpty()) return null;

        Collections.sort(eligible, new Comparator<FamilyPlan>() {
            @Override
            public int compare(FamilyPlan a, FamilyPlan b) {
                int byCount = Integer.compare(b.count, a.count);
                if (byCount != 0) return byCount;
                return Integer.compare(b.distinctParameterCount(), a.distinctParameterCount());
            }
        });
        return eligible.get(0);
    }

    private static List<Candidate> candidatesOf(QueryParser.ParsedQuery query) {
        HashMap<Integer, SlotCollector> grouped = new HashMap<Integer, SlotCollector>();
        for (int i = 0; i < query.patterns.size(); i++) {
            QueryParser.TriplePattern tp = query.patterns.get(i);
            if (!tp.s.isVar) {
                SlotCollector c = grouped.get(tp.s.id);
                if (c == null) {
                    c = new SlotCollector();
                    grouped.put(tp.s.id, c);
                }
                c.add(i, (byte) 0);
            }
            if (!tp.o.isVar) {
                SlotCollector c = grouped.get(tp.o.id);
                if (c == null) {
                    c = new SlotCollector();
                    grouped.put(tp.o.id, c);
                }
                c.add(i, (byte) 1);
            }
        }
        ArrayList<Candidate> out = new ArrayList<Candidate>(grouped.size());
        for (Map.Entry<Integer, SlotCollector> e : grouped.entrySet()) {
            int[] slots = e.getValue().toArray();
            out.add(new Candidate(buildKey(query, slots), slots, e.getKey()));
        }
        return out;
    }

    private static TemplateKey buildKey(QueryParser.ParsedQuery query, int[] slots) {
        int[] terms = new int[query.patterns.size() * 3];
        int k = 0;
        for (int i = 0; i < query.patterns.size(); i++) {
            QueryParser.TriplePattern tp = query.patterns.get(i);
            terms[k++] = encodeTerm(tp.s, hasSlot(slots, i, (byte) 0));
            terms[k++] = encodeTerm(tp.p, false);
            terms[k++] = encodeTerm(tp.o, hasSlot(slots, i, (byte) 1));
        }
        int[] selectVars = query.selectAll ? new int[0] : Arrays.copyOf(query.selectVarIds, query.selectVarIds.length);
        return new TemplateKey(terms, selectVars, query.selectAll, query.idToVar.size());
    }

    private static int encodeTerm(QueryParser.Term term, boolean parameter) {
        if (parameter) return PARAM_MARKER;
        return term.isVar ? -(term.id + 2) : term.id;
    }

    private static QueryParser.ParsedQuery generalize(QueryParser.ParsedQuery query, Candidate candidate) {
        int paramVarId = query.idToVar.size();
        String paramName = "?__cache_param";
        while (query.varToId.containsKey(paramName)) {
            paramName = paramName + "_" + paramVarId;
        }

        HashMap<String, Integer> varToId = new HashMap<String, Integer>(query.varToId);
        varToId.put(paramName, paramVarId);

        ArrayList<String> idToVar = new ArrayList<String>(query.idToVar);
        idToVar.add(paramName);

        ArrayList<QueryParser.TriplePattern> patterns =
                new ArrayList<QueryParser.TriplePattern>(query.patterns.size());

        for (int i = 0; i < query.patterns.size(); i++) {
            QueryParser.TriplePattern tp = query.patterns.get(i);
            QueryParser.Term s = tp.s;
            QueryParser.Term o = tp.o;
            if (hasSlot(candidate.slots, i, (byte) 0)) s = QueryParser.Term.var(paramVarId);
            if (hasSlot(candidate.slots, i, (byte) 1)) o = QueryParser.Term.var(paramVarId);
            patterns.add(new QueryParser.TriplePattern(s, tp.p, o));
        }

        int[] selectVarIds = query.selectAll ? new int[0] : Arrays.copyOf(query.selectVarIds, query.selectVarIds.length);

        return new QueryParser.ParsedQuery(
                Collections.unmodifiableMap(new HashMap<String, String>(query.prefixes)),
                Collections.unmodifiableMap(varToId),
                Collections.unmodifiableList(idToVar),
                selectVarIds,
                query.selectAll,
                Collections.unmodifiableList(patterns)
        );
    }

    private CacheEntry buildEntry(QueryParser.ParsedQuery originalQuery,
                                  QueryParser.ParsedQuery generalizedQuery,
                                  QueryExecutor.Result generalizedResult) {
        int originalCols = originalQuery.idToVar.size();
        int paramVarId = generalizedQuery.idToVar.size() - 1;

        if (generalizedResult.bindings.rowCount > cfg.maxEntryRows) {
            return null;
        }
        if (generalizedResult.bindings.cols <= paramVarId) {
            return null;
        }

        HashMap<Integer, RowAccumulator> builders = new HashMap<Integer, RowAccumulator>();
        int[] data = generalizedResult.bindings.data;
        int rows = generalizedResult.bindings.rowCount;

        for (int r = 0; r < rows; r++) {
            int off = r * generalizedResult.bindings.cols;
            int parameterValue = data[off + paramVarId];
            if (parameterValue == 0) continue;

            RowAccumulator acc = builders.get(parameterValue);
            if (acc == null) {
                acc = new RowAccumulator(originalCols);
                builders.put(parameterValue, acc);
            }
            acc.addRow(data, off, originalCols);
        }

        HashMap<Integer, RowsBlock> rowsByParam = new HashMap<Integer, RowsBlock>(builders.size() * 2 + 1);
        long cellCount = 0L;
        for (Map.Entry<Integer, RowAccumulator> e : builders.entrySet()) {
            RowsBlock block = e.getValue().freeze();
            cellCount += block.data.length;
            rowsByParam.put(e.getKey(), block);
        }

        if (cellCount > cfg.maxTotalCells) {
            return null;
        }

        return new CacheEntry(originalCols, rowsByParam, cellCount, true);
    }

    private CacheEntry buildPartialEntry(QueryParser.ParsedQuery originalQuery,
                                         QueryParser.ParsedQuery generalizedQuery,
                                         QueryExecutor.Result generalizedResult,
                                         HashMap<Integer, Boolean> wantedParams) {
        int originalCols = originalQuery.idToVar.size();
        int paramVarId = generalizedQuery.idToVar.size() - 1;

        if (wantedParams == null || wantedParams.isEmpty()) {
            return null;
        }
        if (generalizedResult.bindings.cols <= paramVarId) {
            return null;
        }

        HashMap<Integer, RowAccumulator> wantedBuilders = new HashMap<Integer, RowAccumulator>();
        LinkedHashMap<Integer, RowAccumulator> extraBuilders = new LinkedHashMap<Integer, RowAccumulator>();
        int[] data = generalizedResult.bindings.data;
        int rows = generalizedResult.bindings.rowCount;

        for (int r = 0; r < rows; r++) {
            int off = r * generalizedResult.bindings.cols;
            int parameterValue = data[off + paramVarId];
            if (parameterValue == 0) continue;

            RowAccumulator acc;
            if (wantedParams.containsKey(parameterValue)) {
                acc = wantedBuilders.get(parameterValue);
                if (acc == null) {
                    acc = new RowAccumulator(originalCols);
                    wantedBuilders.put(parameterValue, acc);
                }
            } else {
                acc = extraBuilders.get(parameterValue);
                if (acc == null) {
                    acc = new RowAccumulator(originalCols);
                    extraBuilders.put(parameterValue, acc);
                }
            }
            acc.addRow(data, off, originalCols);
        }

        HashMap<Integer, RowsBlock> rowsByParam =
                new HashMap<Integer, RowsBlock>((wantedParams.size() + extraBuilders.size()) * 2 + 1);
        long cellCount = 0L;
        long storedRows = 0L;
        for (Integer parameterValue : wantedParams.keySet()) {
            RowAccumulator acc = wantedBuilders.get(parameterValue);
            RowsBlock block = (acc == null) ? RowsBlock.EMPTY : acc.freeze();
            cellCount += block.data.length;
            storedRows += block.rowCount;
            rowsByParam.put(parameterValue, block);
        }

        if (storedRows > cfg.maxEntryRows || cellCount > cfg.maxTotalCells) {
            return null;
        }

        for (Map.Entry<Integer, RowAccumulator> e : extraBuilders.entrySet()) {
            RowsBlock block = e.getValue().freeze();
            if (storedRows + block.rowCount > cfg.maxEntryRows) break;
            if (cellCount + block.data.length > cfg.maxTotalCells) break;
            storedRows += block.rowCount;
            cellCount += block.data.length;
            rowsByParam.put(e.getKey(), block);
        }

        return new CacheEntry(originalCols, rowsByParam, cellCount, false);
    }

    private CacheEntry buildPartialEntryFromBoundQueries(FamilyPlan fam, QueryRunner runner) throws Exception {
        int originalCols = fam.sampleQuery.idToVar.size();
        int[] parameterValues = sortedParameterValues(fam);
        HashMap<Integer, RowsBlock> rowsByParam = new HashMap<Integer, RowsBlock>(parameterValues.length * 2 + 1);

        long cellCount = 0L;
        long storedRows = 0L;
        for (int i = 0; i < parameterValues.length; i++) {
            int parameterValue = parameterValues[i];
            QueryParser.ParsedQuery query = fam.sampleByParam.get(parameterValue);
            if (query == null) return null;

            QueryExecutor.Result res = runner.run(query);
            RowsBlock block = rowsFromResult(res, originalCols);
            if (block == null) return null;

            cellCount += block.data.length;
            storedRows += block.rowCount;
            if (storedRows > cfg.maxEntryRows || cellCount > cfg.maxTotalCells) {
                return null;
            }
            rowsByParam.put(parameterValue, block);
        }

        return new CacheEntry(originalCols, rowsByParam, cellCount, false);
    }

    private static RowsBlock rowsFromResult(QueryExecutor.Result res, int cols) {
        if (res.bindings.cols < cols) return null;
        int rows = res.bindings.rowCount;
        if (rows == 0) return RowsBlock.EMPTY;

        int[] out = new int[rows * cols];
        if (res.bindings.cols == cols) {
            System.arraycopy(res.bindings.data, 0, out, 0, out.length);
        } else {
            for (int r = 0; r < rows; r++) {
                System.arraycopy(res.bindings.data, r * res.bindings.cols, out, r * cols, cols);
            }
        }
        return new RowsBlock(out, rows);
    }

    private synchronized CacheEntry getEntry(TemplateKey key) {
        return entries.get(key);
    }

    private synchronized void recordHit() {
        hits++;
    }

    private synchronized void recordMiss() {
        misses++;
    }

    private synchronized PutOutcome putOrMerge(TemplateKey key, CacheEntry entry) {
        CacheEntry existing = entries.get(key);
        if (existing != null && existing.complete) {
            return new PutOutcome(false, 0);
        }

        if (existing != null && !entry.complete) {
            long addedCells = 0L;
            for (Map.Entry<Integer, RowsBlock> e : entry.rowsByParam.entrySet()) {
                if (!existing.rowsByParam.containsKey(e.getKey())) {
                    addedCells += e.getValue().data.length;
                }
            }
            if (addedCells == 0L || totalCells + addedCells > cfg.maxTotalCells) {
                return new PutOutcome(false, 0);
            }
            for (Map.Entry<Integer, RowsBlock> e : entry.rowsByParam.entrySet()) {
                if (!existing.rowsByParam.containsKey(e.getKey())) {
                    existing.rowsByParam.put(e.getKey(), e.getValue());
                }
            }
            existing.cellCount += addedCells;
            totalCells += addedCells;
            builds++;
            return new PutOutcome(true, 0);
        }

        if (existing != null) {
            totalCells -= existing.cellCount;
        }

        entries.put(key, entry);
        totalCells += entry.cellCount;
        builds++;

        int evictedNow = 0;
        while (!entries.isEmpty() && (entries.size() > cfg.maxEntries || totalCells > cfg.maxTotalCells)) {
            Map.Entry<TemplateKey, CacheEntry> eldest = entries.entrySet().iterator().next();
            entries.remove(eldest.getKey());
            totalCells -= eldest.getValue().cellCount;
            evictedNow++;
        }

        evictions += evictedNow;
        return new PutOutcome(true, evictedNow);
    }

    private static int[] sortedParameterValues(FamilyPlan fam) {
        int[] out = new int[fam.params.size()];
        int i = 0;
        for (Integer value : fam.params.keySet()) {
            out[i++] = value;
        }
        Arrays.sort(out);
        return out;
    }

    private static int[] selectVarIds(QueryParser.ParsedQuery query) {
        if (!query.selectAll) return Arrays.copyOf(query.selectVarIds, query.selectVarIds.length);
        int n = query.idToVar.size();
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = i;
        return out;
    }

    private static final class Candidate {
        final TemplateKey key;
        final int[] slots;
        final int parameterValue;

        Candidate(TemplateKey key, int[] slots, int parameterValue) {
            this.key = key;
            this.slots = slots;
            this.parameterValue = parameterValue;
        }
    }

    private static final class FamilyPlan {
        final TemplateKey key;
        final QueryParser.ParsedQuery sampleQuery;
        final Candidate sample;
        final HashMap<Integer, Boolean> params = new HashMap<Integer, Boolean>();
        final HashMap<Integer, QueryParser.ParsedQuery> sampleByParam =
                new HashMap<Integer, QueryParser.ParsedQuery>();
        int count;

        FamilyPlan(TemplateKey key, QueryParser.ParsedQuery sampleQuery, Candidate sample) {
            this.key = key;
            this.sampleQuery = sampleQuery;
            this.sample = sample;
        }

        void observeParameter(int parameterValue, QueryParser.ParsedQuery query) {
            params.put(parameterValue, Boolean.TRUE);
            if (!sampleByParam.containsKey(parameterValue)) {
                sampleByParam.put(parameterValue, query);
            }
        }

        int distinctParameterCount() {
            return params.size();
        }
    }

    private static final class PutOutcome {
        final boolean inserted;
        final int evicted;

        PutOutcome(boolean inserted, int evicted) {
            this.inserted = inserted;
            this.evicted = evicted;
        }
    }

    private static final class CacheEntry {
        final int cols;
        final HashMap<Integer, RowsBlock> rowsByParam;
        long cellCount;
        final boolean complete;

        CacheEntry(int cols,
                   HashMap<Integer, RowsBlock> rowsByParam,
                   long cellCount,
                   boolean complete) {
            this.cols = cols;
            this.rowsByParam = rowsByParam;
            this.cellCount = cellCount;
            this.complete = complete;
        }

        Lookup lookup(QueryParser.ParsedQuery query, int parameterValue) {
            RowsBlock rows = rowsByParam.get(parameterValue);
            if (rows == null && !complete) return null;
            if (rows == null) rows = RowsBlock.EMPTY;
            return new Lookup(query, cols, rows);
        }
    }

    private static final class RowsBlock {
        static final RowsBlock EMPTY = new RowsBlock(new int[0], 0);

        final int[] data;
        final int rowCount;

        RowsBlock(int[] data, int rowCount) {
            this.data = data;
            this.rowCount = rowCount;
        }
    }

    private static final class RowAccumulator {
        final int cols;
        int[] data;
        int rowCount;

        RowAccumulator(int cols) {
            this.cols = cols;
            this.data = new int[Math.max(8, cols * 4)];
        }

        void addRow(int[] src, int srcOff, int len) {
            int needed = (rowCount + 1) * cols;
            if (needed > data.length) {
                int newLen = Math.max(needed, data.length << 1);
                data = Arrays.copyOf(data, newLen);
            }
            System.arraycopy(src, srcOff, data, rowCount * cols, len);
            rowCount++;
        }

        RowsBlock freeze() {
            return new RowsBlock(Arrays.copyOf(data, rowCount * cols), rowCount);
        }
    }

    private static final class SlotCollector {
        int[] slots = new int[4];
        int size;

        void add(int patternIndex, byte position) {
            if (size == slots.length) slots = Arrays.copyOf(slots, slots.length << 1);
            slots[size++] = encodeSlot(patternIndex, position);
        }

        int[] toArray() {
            return Arrays.copyOf(slots, size);
        }
    }

    private static boolean hasSlot(int[] slots, int patternIndex, byte position) {
        int wanted = encodeSlot(patternIndex, position);
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == wanted) return true;
        }
        return false;
    }

    private static int encodeSlot(int patternIndex, byte position) {
        return (patternIndex << 1) | (position & 1);
    }

    private static final class TemplateKey {
        final int[] encodedTerms;
        final int[] selectVarIds;
        final boolean selectAll;
        final int cols;
        final int hash;

        TemplateKey(int[] encodedTerms, int[] selectVarIds, boolean selectAll, int cols) {
            this.encodedTerms = encodedTerms;
            this.selectVarIds = selectVarIds;
            this.selectAll = selectAll;
            this.cols = cols;
            int h = Arrays.hashCode(encodedTerms);
            h = 31 * h + Arrays.hashCode(selectVarIds);
            h = 31 * h + (selectAll ? 1 : 0);
            h = 31 * h + cols;
            this.hash = h;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof TemplateKey)) return false;
            TemplateKey other = (TemplateKey) obj;
            return selectAll == other.selectAll
                    && cols == other.cols
                    && Arrays.equals(encodedTerms, other.encodedTerms)
                    && Arrays.equals(selectVarIds, other.selectVarIds);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
