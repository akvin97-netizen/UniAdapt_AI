package query;

import storage.Dictionary;
import storage.Index;
import storage.PPXStat;
import storage.PredStatsStore;
import storage.SFreqPIndex;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Cost-based greedy planner for your executor (index nested loops),
 * with detailed timing per step.
 *
 * Key points:
 *  - Uses PredStatsStore (precomputed once at load time) => no per-query statsBuild.
 *  - Precomputes static pattern size once per pattern using Index.count().
 *  - Correctly updates estimated R using OLD bound-set (before adding new vars).
 */
public final class QueryPlannerCostBased {

    private QueryPlannerCostBased() {}

    public static QueryParser.ParsedQuery reorderTimed(
            QueryParser.ParsedQuery q,
            Index spo,
            Index ops,
            Index pso,
            PPXStat ppx,
            PredStatsStore predStats,
            Dictionary dict,
            PrintStream timingOut
    ) {
        return reorderTimed(q, spo, ops, pso, ppx, predStats, dict, timingOut, null);
    }

    /**
     * If sfreqP is provided and ready, we will use Index.GroupBlocks + sfreqP-derived groupVal to get
     * correct static pattern sizes even after grouped sorting.
     */
    public static QueryParser.ParsedQuery reorderTimed(
            QueryParser.ParsedQuery q,
            Index spo,
            Index ops,
            Index pso,
            PPXStat ppx,
            PredStatsStore predStats,
            Dictionary dict,
            PrintStream timingOut,
            SFreqPIndex sfreqP
    ) {
        if (q == null) throw new NullPointerException("q");
        if (spo == null || ops == null || pso == null) throw new NullPointerException("indexes");

        Timing t = new Timing();
        long t0 = System.nanoTime();

        // Remaining patterns + their precomputed static sizes (parallel lists)
        ArrayList<QueryParser.TriplePattern> rem = new ArrayList<>(q.patterns);
        ArrayList<SizeInfo> remSize = new ArrayList<>(q.patterns.size());
        for (QueryParser.TriplePattern tp : rem) remSize.add(patternSizeInfo(tp, spo, ops, pso, sfreqP, t));

        ArrayList<QueryParser.TriplePattern> out = new ArrayList<>(q.patterns.size());

        boolean[] bound = new boolean[q.idToVar.size()];

        // ---- seed: smallest static size ----
        long seed0 = System.nanoTime();
        int seedIdx = 0;
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < remSize.size(); i++) {
            int sz = remSize.get(i).size;
            if (sz < best) { best = sz; seedIdx = i; }
        }
        t.seedNs = System.nanoTime() - seed0;

        QueryParser.TriplePattern seed = rem.remove(seedIdx);
        SizeInfo seedSize = remSize.remove(seedIdx);

        out.add(seed);
        addVars(bound, seed);

        long R = seedSize.size; // estimated intermediate rows after seed

        int step = 1;
        while (!rem.isEmpty()) {
            long stepStart = System.nanoTime();

            int bestIdx = 0;
            double bestR2 = Double.POSITIVE_INFINITY;
            double bestAvg = Double.POSITIVE_INFINITY;
            long bestTie = Long.MAX_VALUE;

            for (int i = 0; i < rem.size(); i++) {
                long candStart = System.nanoTime();

                QueryParser.TriplePattern cand = rem.get(i);
                SizeInfo si = remSize.get(i);

                int shared = sharedNodeVars(cand, bound);
                boolean cartesian = (shared == 0);

                long avg0 = System.nanoTime();
                double avg = estimateAvgMatches(cand, bound, predStats, si.size);
                t.avgNs += System.nanoTime() - avg0;

                double R2 = cartesian ? ((double) R * (double) si.size)
                        : ((double) R * avg);

                long tie = Long.MAX_VALUE;
                if (ppx != null) {
                    long p0 = System.nanoTime();
                    tie = estimatePPXTieCheap(cand, ppx);
                    t.ppxNs += System.nanoTime() - p0;
                }

                // pick smallest R', tie-break by avg, then PPX
                if (R2 < bestR2
                        || (R2 == bestR2 && avg < bestAvg)
                        || (R2 == bestR2 && avg == bestAvg && tie < bestTie)) {
                    bestR2 = R2;
                    bestIdx = i;
                    bestAvg = avg;
                    bestTie = tie;
                }

                t.candEvalNs += (System.nanoTime() - candStart);
                t.candEvals++;
            }

            // choose
            QueryParser.TriplePattern chosen = rem.remove(bestIdx);
            SizeInfo chosenSize = remSize.remove(bestIdx);

            // compute newR using OLD bound-set (before binding new vars)
            int sharedBefore = sharedNodeVars(chosen, bound);
            boolean cartesian = (sharedBefore == 0);

            long avg0 = System.nanoTime();
            double avg = estimateAvgMatches(chosen, bound, predStats, chosenSize.size);
            t.avgNs += System.nanoTime() - avg0;

            long newR = cartesian
                    ? safeToLong((double) R * (double) chosenSize.size)
                    : safeToLong((double) R * avg);

            out.add(chosen);
            addVars(bound, chosen);
            R = newR;

            t.stepNs.add(System.nanoTime() - stepStart);
            step++;
        }

        t.totalNs = System.nanoTime() - t0;
        if (timingOut != null) t.print(timingOut);

        return new QueryParser.ParsedQuery(
                q.prefixes, q.varToId, q.idToVar, q.selectVarIds, q.selectAll, out
        );
    }

    // ---------------- static size ----------------

    private static final class SizeInfo {
        final int size;
        final String via;
        SizeInfo(int size, String via) { this.size = size; this.via = via; }
    }

    private static SizeInfo patternSizeInfo(QueryParser.TriplePattern pat, Index spo, Index ops, Index pso, SFreqPIndex sfreqP, Timing t) {
        int s = pat.s.isVar ? 0 : pat.s.id;
        int p = pat.p.isVar ? 0 : pat.p.id;
        int o = pat.o.isVar ? 0 : pat.o.id;

        long c0 = System.nanoTime();
        int cnt;
        String via;

        boolean sfreqReady = (sfreqP != null && sfreqP != SFreqPIndex.EMPTY);

        // If grouped sorting is active, Index.count(key, second, third) is no longer correct.
        // When sfreqP is ready we can count exactly using GroupBlocks for the common case (both second & third bound).
        if (p != 0) {
            if (sfreqReady && s != 0 && o != 0) { cnt = countExactWithGroupBlocks(pso, p, s, o, sfreqP); via = "PSO+GB"; }
            else { cnt = pso.count(p, s, o); via = "PSO"; }
        }
        else if (s != 0) {
            if (sfreqReady && p != 0 && o != 0) { cnt = countExactWithGroupBlocks(spo, s, p, o, sfreqP); via = "SPO+GB"; }
            else { cnt = spo.count(s, p, o); via = "SPO"; }
        }
        else if (o != 0) {
            if (sfreqReady && p != 0 && s != 0) { cnt = countExactWithGroupBlocks(ops, o, p, s, sfreqP); via = "OPS+GB"; }
            else { cnt = ops.count(o, p, s); via = "OPS"; }
        }
        else { cnt = Integer.MAX_VALUE; via = "ALL"; }

        t.countNs += (System.nanoTime() - c0);
        t.countCalls++;
        return new SizeInfo(cnt, via);
    }

    /**
     * Count exact matches for a (key, boundSecond, boundThird) probe using the per-bucket GroupBlocks.
     * Works correctly after you sort buckets by (second, groupVal(third), third).
     */
    private static int countExactWithGroupBlocks(Index idx, int key, int boundSecond, int boundThird, SFreqPIndex sfreqP) {
        Index.TripleView v = idx.getView(key);
        if (v == Index.TripleView.EMPTY) return 0;

        Index.GroupBlocks gb = idx.getGroupBlocks(key);
        if (gb == null || gb == Index.GroupBlocks.EMPTY) {
            // fall back (might be incorrect after grouped sort, but better than crash)
            return idx.count(key, boundSecond, boundThird);
        }

        int groupVal = groupValOfNode(boundThird, sfreqP);
        int bi = gb.find(boundSecond, groupVal);
        if (bi < 0) return 0;

        int from = gb.startIntAt(bi);
        int to = gb.endIntAt(bi);
        return countThirdInRange(v.data(), from, to, idx.type(), boundThird);
    }

    private static int groupValOfNode(int nodeId, SFreqPIndex sfreqP) {
        if (nodeId <= 0) return 0;
        int sz = sfreqP.size(nodeId);
        if (sz <= 0) return 0;
        if (sz > 1) return Index.MULTI;
        return sfreqP.firstValue(nodeId);
    }

    private static int countThirdInRange(int[] data, int from, int to, Index.IndexType type, int boundThird) {
        // third values are sorted within the (second,groupVal) block.
        int lo = from, hi = to;

        // lower bound
        while (lo < hi) {
            int mid = lo + (((hi - lo) / 3) >>> 1) * 3;
            int third = thirdFromRaw(type, data[mid], data[mid + 1], data[mid + 2]);
            if (third < boundThird) lo = mid + 3;
            else hi = mid;
        }
        int start = lo;
        if (start >= to) return 0;
        int t0 = thirdFromRaw(type, data[start], data[start + 1], data[start + 2]);
        if (t0 != boundThird) return 0;

        // upper bound
        lo = start; hi = to;
        while (lo < hi) {
            int mid = lo + (((hi - lo) / 3) >>> 1) * 3;
            int third = thirdFromRaw(type, data[mid], data[mid + 1], data[mid + 2]);
            if (third <= boundThird) lo = mid + 3;
            else hi = mid;
        }
        int end = lo;
        return (end - start) / 3;
    }

    // local helper (we can't access Index.thirdOf because it's private)
    private static int thirdFromRaw(Index.IndexType type, int s, int p, int o) {
        switch (type) {
            case SPO: return o;
            case OPS: return s;
            case PSO: return o;
            default:  return o;
        }
    }

    // ---------------- estimator ----------------

    /**
     * Cheap estimator aligned with your executor:
     * - S bound => SPO probe => avg matches ~ avgOut(p)
     * - O bound => OPS probe => avg matches ~ avgIn(p)
     * - both bound => tiny
     */
    private static double estimateAvgMatches(QueryParser.TriplePattern pat,
                                             boolean[] bound,
                                             PredStatsStore predStats,
                                             int staticSize) {
        boolean sBound = (!pat.s.isVar) || (pat.s.isVar && bound[pat.s.id]);
        boolean oBound = (!pat.o.isVar) || (pat.o.isVar && bound[pat.o.id]);

        if (sBound && oBound) return 0.01;

        if (pat.p.isVar) return Math.max(1.0, staticSize / 1000.0);

        PredStatsStore.Stats st = (predStats != null) ? predStats.get(pat.p.id) : null;
        double avgOut = (st != null) ? st.avgOut : 50.0;
        double avgIn  = (st != null) ? st.avgIn  : 50.0;

        if (sBound) return clamp(avgOut, 1e-6, 1e9);
        if (oBound) return clamp(avgIn,  1e-6, 1e9);

        return Math.max(1.0, staticSize);
    }

    // ---------------- PPX tie (very cheap) ----------------

    private static long estimatePPXTieCheap(QueryParser.TriplePattern cand, PPXStat ppx) {
        if (cand.p.isVar) return Long.MAX_VALUE;
        int p = cand.p.id;
        long v = ppx.estimate(p, p, PPXStat.JoinType.SS);
        return (v == 0) ? Long.MAX_VALUE : v;
    }

    // ---------------- helpers ----------------

    private static void addVars(boolean[] bound, QueryParser.TriplePattern p) {
        if (p.s.isVar) bound[p.s.id] = true;
        if (p.o.isVar) bound[p.o.id] = true;
    }

    private static int sharedNodeVars(QueryParser.TriplePattern p, boolean[] bound) {
        int s = 0;
        if (p.s.isVar && bound[p.s.id]) s++;
        if (p.o.isVar && bound[p.o.id]) s++;
        return s;
    }

    private static double clamp(double x, double lo, double hi) {
        if (x < lo) return lo;
        if (x > hi) return hi;
        return x;
    }

    private static long safeToLong(double x) {
        if (Double.isNaN(x) || x < 0) return 0;
        if (x > Long.MAX_VALUE) return Long.MAX_VALUE;
        return (long) x;
    }

    // ---------------- timing ----------------

    private static final class Timing {
        long totalNs;
        long seedNs;

        long countNs;
        long avgNs;
        long ppxNs;
        long candEvalNs;

        long countCalls;
        long candEvals;

        final ArrayList<Long> stepNs = new ArrayList<>(16);

        void print(PrintStream out) {
            out.println("===== Planner Timings (ns) ======");
            out.printf("total:        %.3f ms%n", totalNs / 1e6);
            out.printf("seed:         %.3f ms%n", seedNs / 1e6);
            out.printf("count():      %.3f ms  (calls=%d)%n", countNs / 1e6, countCalls);
            out.printf("avgEst:       %.3f ms%n", avgNs / 1e6);
            out.printf("ppxTie:       %.3f ms%n", ppxNs / 1e6);
            out.printf("candEval:     %.3f ms  (cands=%d)%n", candEvalNs / 1e6, candEvals);
            for (int i = 0; i < stepNs.size(); i++) {
                out.printf("step[%d]:      %.3f ms%n", i + 1, stepNs.get(i) / 1e6);
            }
            out.println("==================================");
        }
    }
}
