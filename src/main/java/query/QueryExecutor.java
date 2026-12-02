package query;

import java.util.Arrays;

import storage.Dictionary;
import storage.Index;
import storage.SFreqPIndex;

/**
 * Executes compiled queries from QueryParser using 3 indexes (SPO/OPS/PSO),
 * leveraging Index.get(key, boundSecond, boundThird) when filters exist.
 *
 * Assumptions:
 * - Dictionary IDs start at 1, so 0 can be used as UNBOUND sentinel for bindings.
 * - Index.get(key, boundSecond, boundThird) expects bounds in INDEX ORDER:
 *     SPO: key=S, second=P, third=O
 *     OPS: key=O, second=P, third=S
 *     PSO: key=P, second=S, third=O
 *
 * Thread-safety: NOT thread-safe.
 */
public final class QueryExecutor {

    private static final int UNBOUND = 0;
    private static final JoinAlgorithm DEFAULT_JOIN = JoinAlgorithm.NESTED_LOOP; //To Change the Joins
    // DEFAULT_JOIN = JoinAlgorithm.LTJ; or DEFAULT_JOIN = JoinAlgorithm.NESTED_LOOP;

    public QueryExecutor() {}

    public static final class ExecutionStats {
        public long spoProbes;
        public long opsProbes;
        public long psoProbes;

        public void record(Index.IndexType type) {
            switch (type) {
                case SPO: spoProbes++; break;
                case OPS: opsProbes++; break;
                case PSO: psoProbes++; break;
                default: break;
            }
        }

        public boolean usedSpo() { return spoProbes > 0; }
        public boolean usedOps() { return opsProbes > 0; }
        public boolean usedPso() { return psoProbes > 0; }

        public void addFrom(ExecutionStats other) {
            if (other == null) return;
            spoProbes += other.spoProbes;
            opsProbes += other.opsProbes;
            psoProbes += other.psoProbes;
        }
    }

    public static Result execute(QueryParser.ParsedQuery q,
                                 Dictionary dict,
                                 Index spo,
                                 Index ops,
                                 Index pso) {

        return execute(q, dict, spo, ops, pso, null, null, DEFAULT_JOIN);
    }

    /**
     * Execute using optional s_freq_p index. If provided and the Index has been grouped-sorted
     * (second, groupVal(third), third) and group blocks were built, we avoid Index.get(...)
     * because its (second,third) binary-search assumptions no longer hold.
     */
    public static Result execute(QueryParser.ParsedQuery q,
                                 Dictionary dict,
                                 Index spo,
                                 Index ops,
                                 Index pso,
                                 SFreqPIndex sFreqP) {
        return execute(q, dict, spo, ops, pso, sFreqP, null, DEFAULT_JOIN);
    }

    public static Result execute(QueryParser.ParsedQuery q,
                                 Dictionary dict,
                                 Index spo,
                                 Index ops,
                                 Index pso,
                                 SFreqPIndex sFreqP,
                                 ExecutionStats execStats,JoinAlgorithm joinAlgorithm) {

        if (q == null) throw new NullPointerException("query is null");
        if (dict == null) throw new NullPointerException("dict is null");
        if (spo == null || ops == null || pso == null) throw new NullPointerException("indexes are null");

        if (spo.type() != Index.IndexType.SPO) throw new IllegalArgumentException("spo must be SPO");
        if (ops.type() != Index.IndexType.OPS) throw new IllegalArgumentException("ops must be OPS");
        if (pso.type() != Index.IndexType.PSO) throw new IllegalArgumentException("pso must be PSO");

        final int varCount = q.idToVar.size();

        BindingTable table = new BindingTable(varCount, 64);
        table.addEmptyRow();

        for (QueryParser.TriplePattern pat : q.patterns) { //Choosing LTJ or Default
            if (joinAlgorithm == JoinAlgorithm.LTJ) {
                table = LTJJoin.join(q, spo, ops, pso, sFreqP, execStats);
                break;
            } else {
                table = joinOnePattern(table, pat, spo, ops, pso, sFreqP, execStats);
            }

            if (table.rowCount == 0) break;
        }

        final int[] selectVarIds;
        if (q.selectAll) {
            selectVarIds = new int[varCount];
            for (int i = 0; i < varCount; i++) selectVarIds[i] = i;
        } else {
            selectVarIds = q.selectVarIds;
        }

        return new Result(dict, q, selectVarIds, table);
    }

    // ----------------------------
    // Join one triple pattern
    // ----------------------------
    private static BindingTable joinOnePattern(BindingTable in,
                                               QueryParser.TriplePattern pat,
                                               Index spo,
                                               Index ops,
                                               Index pso,
                                               SFreqPIndex sFreqP,
                                               ExecutionStats execStats) {

        BindingTable out = new BindingTable(in.cols, Math.max(64, in.rowCount));

        // Cache term metadata
        final boolean sVar = pat.s.isVar;
        final boolean pVar = pat.p.isVar;
        final boolean oVar = pat.o.isVar;

        final int sId = pat.s.id; // if var: varId, else dictId
        final int pId = pat.p.id;
        final int oId = pat.o.id;

        for (int r = 0; r < in.rowCount; r++) {
            int baseOff = r * in.cols;

            // Resolve (s,p,o) to CONST / bound VAR / UNBOUND
            int sBound = sVar ? in.data[baseOff + sId] : sId;
            int pBound = pVar ? in.data[baseOff + pId] : pId;
            int oBound = oVar ? in.data[baseOff + oId] : oId;

            // Choose index by available KEY (first priority).
            // (Still simple; planner can improve join order later.)
            CandidateTriples cands;
            if (sBound != UNBOUND) {
                // SPO: key=S, second=P, third=O
                if (execStats != null) execStats.record(Index.IndexType.SPO);
                cands = fetchCandidates(spo, sBound, pBound, oBound, Index.IndexType.SPO, sFreqP);
            } else if (oBound != UNBOUND) {
                // OPS: key=O, second=P, third=S
                if (execStats != null) execStats.record(Index.IndexType.OPS);
                cands = fetchCandidates(ops, oBound, pBound, sBound, Index.IndexType.OPS, sFreqP);
            } else if (pBound != UNBOUND) {
                // PSO: key=P, second=S, third=O
                if (execStats != null) execStats.record(Index.IndexType.PSO);
                cands = fetchCandidates(pso, pBound, sBound, oBound, Index.IndexType.PSO, sFreqP);
            } else {
                throw new IllegalStateException(
                        "Cannot evaluate pattern with no bound term (s,p,o all unbound). " +
                                "Reorder patterns or add full-scan support."
                );
            }

            int[] triples = cands.data;
            int start = cands.startInt;
            int n = cands.sizeInts;

            // Iterate candidates (already filtered by index.get when possible)
            for (int i = start; i < start + n; i += 3) {
                int s = triples[i];
                int p = triples[i + 1];
                int o = triples[i + 2];

                // Safety filter (should already be filtered, but cheap & keeps correctness
                // in case the index selection didn't include all bounds)
                if (sBound != UNBOUND && s != sBound) continue;
                if (pBound != UNBOUND && p != pBound) continue;
                if (oBound != UNBOUND && o != oBound) continue;

                // Check var consistency and append row
                if (!compatibleAndAppend(out, in, baseOff, pat, s, p, o)) {
                    // incompatible, skip
                }
            }
        }

        return out;
    }

    /**
     * Returns candidate triples for a given index type, using:
     * - getView(key) if no filter on 2nd/3rd
     * - get(key, second, third) otherwise
     *
     * For SPO: key=S, second=P, third=O
     * For OPS: key=O, second=P, third=S
     * For PSO: key=P, second=S, third=O
     */
    private static CandidateTriples fetchCandidates(Index index,
                                                    int key,
                                                    int boundSecond,
                                                    int boundThird,
                                                    Index.IndexType type,
                                                    SFreqPIndex sFreqP) {

        // boundSecond/boundThird already provided in *index order* by caller.
        Index.TripleView v = index.getView(key);
        int[] base = v.data();
        int size = v.sizeInts();

        // No filters: full bucket
        if (boundSecond == UNBOUND && boundThird == UNBOUND) {
            return new CandidateTriples(base, 0, size);
        }

        // If we have grouped blocks + s_freq_p and both bounds, do an exact probe without allocating.
        if (sFreqP != null && sFreqP != SFreqPIndex.EMPTY
                && boundSecond != UNBOUND && boundThird != UNBOUND) {

            Index.GroupBlocks gb = index.getGroupBlocks(key);
            if (gb != null && gb != Index.GroupBlocks.EMPTY) {
                int g = groupVal(boundThird, sFreqP);
                int bi = gb.find(boundSecond, g);
                if (bi < 0) return CandidateTriples.EMPTY;

                int from = gb.startIntAt(bi);
                int to = gb.endIntAt(bi);

                // within [from,to) third is sorted; binary search exact third
                int lo = from / 3;
                int hi = (to / 3) - 1;

                int first = lowerBoundThird(base, lo, hi, boundThird, type);
                if (first < 0) return CandidateTriples.EMPTY;
                int lastExclusive = upperBoundThird(base, first, hi, boundThird, type);

                int startInt = first * 3;
                int lenInts = (lastExclusive - first) * 3;
                return new CandidateTriples(base, startInt, lenInts);
            }
        }

        // Fallback: correctness-first. We cannot call index.get(...) after grouped sorting.
        // Return whole bucket and let the cheap filters in the join loop reduce it.
        return new CandidateTriples(base, 0, size);
    }

    private static int groupVal(int nodeId, SFreqPIndex sFreqP) {
        int len = sFreqP.size(nodeId);
        if (len <= 0) return 0;
        if (len == 1) return sFreqP.firstValue(nodeId);
        return Index.MULTI;
    }

    // third access in index order, fast
    private static int thirdAt(Index.IndexType type, int[] a, int tripleIndex) {
        int base = tripleIndex * 3;
        switch (type) {
            case SPO: return a[base + 2]; // O
            case OPS: return a[base];     // S
            case PSO: return a[base + 2]; // O
            default:  return a[base + 2];
        }
    }

    // returns triple index of first occurrence of wantedThird in [lo,hi], or -1
    private static int lowerBoundThird(int[] a, int lo, int hi, int wantedThird, Index.IndexType type) {
        int l = lo, r = hi;
        while (l <= r) {
            int m = (l + r) >>> 1;
            int v = thirdAt(type, a, m);
            if (v < wantedThird) l = m + 1;
            else r = m - 1;
        }
        if (l > hi) return -1;
        return (thirdAt(type, a, l) == wantedThird) ? l : -1;
    }

    // returns triple index of first element > wantedThird in [lo,hi]
    private static int upperBoundThird(int[] a, int lo, int hi, int wantedThird, Index.IndexType type) {
        int l = lo, r = hi;
        while (l <= r) {
            int m = (l + r) >>> 1;
            int v = thirdAt(type, a, m);
            if (v <= wantedThird) l = m + 1;
            else r = m - 1;
        }
        return l;
    }

    private static boolean compatibleAndAppend(BindingTable out,
                                               BindingTable in,
                                               int baseOff,
                                               QueryParser.TriplePattern pat,
                                               int sVal, int pVal, int oVal) {

        final int cols = in.cols;
        final int[] base = in.data;

        // Subject
        if (pat.s.isVar) {
            int varId = pat.s.id;
            int existing = base[baseOff + varId];
            if (existing != UNBOUND && existing != sVal) return false;
        }
        // Predicate
        if (pat.p.isVar) {
            int varId = pat.p.id;
            int existing = base[baseOff + varId];
            if (existing != UNBOUND && existing != pVal) return false;
        }
        // Object
        if (pat.o.isVar) {
            int varId = pat.o.id;
            int existing = base[baseOff + varId];
            if (existing != UNBOUND && existing != oVal) return false;
        }

        // Compatible: copy base row then bind newly-set vars
        int outOff = out.addRowFrom(base, baseOff, cols);

        if (pat.s.isVar) {
            int varId = pat.s.id;
            if (out.data[outOff + varId] == UNBOUND) out.data[outOff + varId] = sVal;
        }
        if (pat.p.isVar) {
            int varId = pat.p.id;
            if (out.data[outOff + varId] == UNBOUND) out.data[outOff + varId] = pVal;
        }
        if (pat.o.isVar) {
            int varId = pat.o.id;
            if (out.data[outOff + varId] == UNBOUND) out.data[outOff + varId] = oVal;
        }

        return true;
    }

    // ----------------------------
    // Small carrier for candidates
    // ----------------------------
    private static final class CandidateTriples {
        static final CandidateTriples EMPTY = new CandidateTriples(new int[0], 0, 0);
        final int[] data;
        final int startInt;
        final int sizeInts;

        CandidateTriples(int[] data, int startInt, int sizeInts) {
            this.data = data;
            this.startInt = startInt;
            this.sizeInts = sizeInts;
        }
    }

    // ----------------------------
    // Result + Binding table
    // ----------------------------
    public static final class Result {
        public final Dictionary dict;
        public final QueryParser.ParsedQuery query;
        public final int[] selectVarIds;
        public final BindingTable bindings;

        public Result(Dictionary dict, QueryParser.ParsedQuery query, int[] selectVarIds, BindingTable bindings) {
            this.dict = dict;
            this.query = query;
            this.selectVarIds = selectVarIds;
            this.bindings = bindings;
        }

        public int rowCount() {
            return bindings.rowCount;
        }

        public void printDecoded(int maxRows) {
            int rows = Math.min(maxRows, bindings.rowCount);
            for (int r = 0; r < rows; r++) {
                int off = r * bindings.cols;
                StringBuilder sb = new StringBuilder(256);
                sb.append(r).append(": ");
                for (int i = 0; i < selectVarIds.length; i++) {
                    int varId = selectVarIds[i];
                    int val = bindings.data[off + varId];
                    String varName = query.idToVar.get(varId);

                    sb.append(varName).append("=")
                            .append(val == UNBOUND ? "UNBOUND" : dict.decode(val));

                    if (i + 1 < selectVarIds.length) sb.append("  ");
                }
                System.out.println(sb);
            }
        }
    }

    /**
     * Flat binding table: rowCount x cols (cols = varCount)
     * data layout: row0[var0..varN-1], row1[...], ...
     */
    public static final class BindingTable {
        public final int cols;
        public int[] data;
        public int rowCount;

        public BindingTable(int cols, int expectedRows) {
            this.cols = cols;
            int capRows = Math.max(1, expectedRows);
            this.data = new int[capRows * cols];
            this.rowCount = 0;
        }

        void addEmptyRow() {
            ensureCapacity(rowCount + 1);
            // array is zeroed => UNBOUND already
            rowCount++;
        }

        int addRowFrom(int[] src, int srcOff, int len) {
            ensureCapacity(rowCount + 1);
            int dstOff = rowCount * cols;
            System.arraycopy(src, srcOff, data, dstOff, len);
            rowCount++;
            return dstOff;
        }

        private void ensureCapacity(int neededRows) {
            int needed = neededRows * cols;
            if (needed <= data.length) return;
            int newLen = Math.max(needed, data.length << 1);
            data = Arrays.copyOf(data, newLen);
        }
    }
    
}
