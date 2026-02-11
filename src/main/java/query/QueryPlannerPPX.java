package query;

import storage.Dictionary;
import storage.Index;
import storage.PPXStat;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * PPX-based greedy planner with optional logging.
 *
 * If log != null:
 *  - prints patterns decoded via Dictionary
 *  - prints estimated static size of each pattern using indexes (PSO preferred)
 *  - prints PPX join estimate details
 *
 * NOTE:
 *  - Pattern size here is STATIC (based on constants only), not "given current bindings".
 *  - Uses Index.count(key, boundSecond, boundThird) if available; otherwise falls back to Index.get(...)
 *    (fallback allocates arrays, but only used when logging).
 */
public final class QueryPlannerPPX {

    private QueryPlannerPPX() {}

    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q, PPXStat ppx) {
        return reorder(q, ppx, null, null, null, null, null);
    }

    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q, PPXStat ppx, PrintStream log) {
        return reorder(q, ppx, null, log, null, null, null);
    }

    /** Planner with logging that uses Dictionary to decode constants. */
    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q, PPXStat ppx, Dictionary dict, PrintStream log) {
        return reorder(q, ppx, dict, log, null, null, null);
    }

    /**
     * Full planner:
     * - dict: for decoding constants in logs
     * - log:  enable logs if not null
     * - spo/ops/pso: if provided and log enabled -> print pattern sizes
     */
    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q,
                                                  PPXStat ppx,
                                                  Dictionary dict,
                                                  PrintStream log,
                                                  Index spo,
                                                  Index ops,
                                                  Index pso) {
        if (q == null) throw new NullPointerException("q");
        if (ppx == null) {
            if (log != null) log.println("[PPX] ppx==null => keep original order");
            return q;
        }

        final List<QueryParser.TriplePattern> rem = new ArrayList<>(q.patterns);
        final List<QueryParser.TriplePattern> out = new ArrayList<>(q.patterns.size());

        final int varCount = q.idToVar.size();

        // Representative predicate + position per variable (used for PPX join estimation)
        final int[] repPred = new int[varCount];       // dictId, 0=none
        final byte[] repPos = new byte[varCount];      // 0=S, 1=O, -1=none
        Arrays.fill(repPos, (byte) -1);

        final boolean[] bound = new boolean[varCount];

        if (log != null) {
            log.println("====== PPX Planner ======");
            log.println("[PPX] Input patterns:");
            for (int i = 0; i < rem.size(); i++) {
                QueryParser.TriplePattern tp = rem.get(i);
                log.printf("  [%d] %s%n", i, patToString(tp, q, dict));
                if (spo != null && ops != null && pso != null) {
                    SizeInfo si = patternSizeInfo(tp, spo, ops, pso);
                    log.printf("       size=%d via=%s%n", si.size, si.via);
                }
            }
        }

        // ---- seed ----
        int seedIdx = pickSeed(rem, q, dict, log, spo, ops, pso);
        QueryParser.TriplePattern seed = rem.remove(seedIdx);
        out.add(seed);
        bindFrom(seed, bound, repPred, repPos);

        if (log != null) {
            log.printf("[PPX] SEED chosen: %s%n", patToString(seed, q, dict));
            if (spo != null && ops != null && pso != null) {
                SizeInfo si = patternSizeInfo(seed, spo, ops, pso);
                log.printf("       size=%d via=%s%n", si.size, si.via);
            }
            log.println("[PPX] Bound vars after seed: " + boundVarsToString(bound, q));
            log.println("[PPX] Representatives: " + repsToString(bound, repPred, repPos, q, dict));
            log.println("----------------------------------------");
        }

        // ---- greedy steps ----
        int step = 1;
        while (!rem.isEmpty()) {
            int bestIdx = 0;
            long bestScore = Long.MIN_VALUE;

            if (log != null) {
                log.printf("[PPX] Step %d: evaluating %d candidates%n", step, rem.size());
            }

            for (int i = 0; i < rem.size(); i++) {
                QueryParser.TriplePattern cand = rem.get(i);

                int shared = sharedVars(cand, bound);
                int newv = newVars(cand, bound);

                // If disconnected after first pattern => effectively cartesian, huge penalty
                boolean cartesian = (!out.isEmpty() && shared == 0);

                PPXExplain expl = null;
                long estJoin;

                if (cartesian) {
                    estJoin = 9_000_000_000_000L;
                } else {
                    expl = estimateJoinUsingPPX_Explain(cand, bound, repPred, repPos, ppx);
                    estJoin = expl.estimate;
                    if (estJoin == 0L) estJoin = 5_000_000_000L; // unknown => discourage
                }

                long score = (long) shared * 1_000_000_000L
                        - (long) newv   * 2_000_000_000L
                        - estJoin;

                if (log != null) {
                    log.printf("  cand[%d]=%s%n", i, patToString(cand, q, dict));
                    if (spo != null && ops != null && pso != null) {
                        SizeInfo si = patternSizeInfo(cand, spo, ops, pso);
                        log.printf("       size=%d via=%s%n", si.size, si.via);
                    }
                    log.printf("    shared=%d newVars=%d%n", shared, newv);

                    if (cartesian) {
                        log.printf("    CARTESIAN penalty estJoin=%d%n", estJoin);
                    } else if (cand.p.isVar) {
                        log.printf("    predicate is VAR => PPX not usable estJoin=%d%n", estJoin);
                    } else if (expl != null && expl.used) {
                        log.printf("    PPX used: sharedVar=%s prevPred=%s prevPos=%s, candPred=%s candPos=%s joinType=%s est=%d%n",
                                varName(expl.sharedVarId, q),
                                predText(expl.prevPred, dict),
                                posName(expl.prevPos),
                                predText(expl.candPred, dict),
                                posName(expl.candPos),
                                expl.joinType,
                                expl.estimate);
                    } else {
                        log.printf("    PPX not used (no representative/unknown) estJoin=%d%n", estJoin);
                    }

                    log.printf("    SCORE=%d%n", score);
                }

                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = i;
                }
            }

            QueryParser.TriplePattern chosen = rem.remove(bestIdx);
            out.add(chosen);
            bindFrom(chosen, bound, repPred, repPos);

            if (log != null) {
                log.printf("[PPX] Step %d CHOSEN: %s%n", step, patToString(chosen, q, dict));
                if (spo != null && ops != null && pso != null) {
                    SizeInfo si = patternSizeInfo(chosen, spo, ops, pso);
                    log.printf("       size=%d via=%s%n", si.size, si.via);
                }
                log.printf("[PPX] Step %d bestScore=%d%n", step, bestScore);
                log.println("[PPX] Bound vars now: " + boundVarsToString(bound, q));
                log.println("[PPX] Representatives: " + repsToString(bound, repPred, repPos, q, dict));
                log.println("----------------------------------------");
            }

            step++;
        }

        if (log != null) {
            log.println("[PPX] Final plan:");
            for (int i = 0; i < out.size(); i++) {
                QueryParser.TriplePattern tp = out.get(i);
                log.printf("  [%d] %s%n", i, patToString(tp, q, dict));
                if (spo != null && ops != null && pso != null) {
                    SizeInfo si = patternSizeInfo(tp, spo, ops, pso);
                    log.printf("       size=%d via=%s%n", si.size, si.via);
                }
            }
            log.println("==========================");
        }

        return new QueryParser.ParsedQuery(
                q.prefixes, q.varToId, q.idToVar, q.selectVarIds, q.selectAll, out
        );
    }

    // --------------------------
    // Seed selection with logs
    // --------------------------
    private static int pickSeed(List<QueryParser.TriplePattern> rem,
                                QueryParser.ParsedQuery q,
                                Dictionary dict,
                                PrintStream log,
                                Index spo,
                                Index ops,
                                Index pso) {
        int bestIdx = 0;
        long best = Long.MIN_VALUE;

        if (log != null) log.println("[PPX] Seed scoring:");

        for (int i = 0; i < rem.size(); i++) {
            QueryParser.TriplePattern p = rem.get(i);

            int constCount = (p.s.isVar ? 0 : 1) + (p.p.isVar ? 0 : 1) + (p.o.isVar ? 0 : 1);
            int varCount   = (p.s.isVar ? 1 : 0) + (p.p.isVar ? 1 : 0) + (p.o.isVar ? 1 : 0);

            long score = constCount * 1000L - varCount * 200L;
            if (!p.p.isVar && !p.o.isVar) score += 500; // rdf:type style bonus

            if (log != null) {
                log.printf("  seed[%d]=%s const=%d vars=%d score=%d%n",
                        i, patToString(p, q, dict), constCount, varCount, score);
                if (spo != null && ops != null && pso != null) {
                    SizeInfo si = patternSizeInfo(p, spo, ops, pso);
                    log.printf("       size=%d via=%s%n", si.size, si.via);
                }
            }

            if (score > best) {
                best = score;
                bestIdx = i;
            }
        }

        if (log != null) log.printf("[PPX] Seed bestIdx=%d bestScore=%d%n", bestIdx, best);
        return bestIdx;
    }

    // --------------------------
    // PPX estimate (explain)
    // --------------------------
    private static PPXExplain estimateJoinUsingPPX_Explain(QueryParser.TriplePattern cand,
                                                           boolean[] bound,
                                                           int[] repPred,
                                                           byte[] repPos,
                                                           PPXStat ppx) {
        PPXExplain ex = new PPXExplain();
        ex.used = false;
        ex.estimate = 5_000_000_000L;

        if (cand.p.isVar) return ex;
        int candPred = cand.p.id;

        long best = Long.MAX_VALUE;

        // shared var in Subject position
        if (cand.s.isVar && bound[cand.s.id]) {
            long est = estForVar(candPred, (byte) 0, cand.s.id, repPred, repPos, ppx);
            if (est < best) {
                best = est;
                ex.used = true;
                ex.sharedVarId = cand.s.id;
                ex.candPred = candPred;
                ex.candPos = 0;
                ex.prevPred = repPred[cand.s.id];
                ex.prevPos = repPos[cand.s.id];
                ex.joinType = joinType(ex.prevPos, ex.candPos).name();
            }
        }

        // shared var in Object position
        if (cand.o.isVar && bound[cand.o.id]) {
            long est = estForVar(candPred, (byte) 1, cand.o.id, repPred, repPos, ppx);
            if (est < best) {
                best = est;
                ex.used = true;
                ex.sharedVarId = cand.o.id;
                ex.candPred = candPred;
                ex.candPos = 1;
                ex.prevPred = repPred[cand.o.id];
                ex.prevPos = repPos[cand.o.id];
                ex.joinType = joinType(ex.prevPos, ex.candPos).name();
            }
        }

        if (best == Long.MAX_VALUE) {
            ex.used = false;
            ex.estimate = 5_000_000_000L;
            return ex;
        }

        ex.estimate = best;
        return ex;
    }

    private static long estForVar(int candPred, byte candPos, int varId,
                                  int[] repPred, byte[] repPos, PPXStat ppx) {
        int prevPred = repPred[varId];
        byte prevPos = repPos[varId];
        if (prevPred == 0 || prevPos < 0) return 5_000_000_000L;

        PPXStat.JoinType jt = joinType(prevPos, candPos);
        long est = ppx.estimate(prevPred, candPred, jt);

        // 0 => unknown (e.g., predicate not in top-K ppx)
        if (est == 0L) return 5_000_000_000L;
        return est;
    }

    private static PPXStat.JoinType joinType(byte prevPos, byte candPos) {
        if (prevPos == 0 && candPos == 0) return PPXStat.JoinType.SS;
        if (prevPos == 1 && candPos == 1) return PPXStat.JoinType.OO;
        if (prevPos == 0 && candPos == 1) return PPXStat.JoinType.SO;
        return PPXStat.JoinType.OS;
    }

    // --------------------------
    // Binding tracking
    // --------------------------
    private static void bindFrom(QueryParser.TriplePattern p,
                                 boolean[] bound,
                                 int[] repPred,
                                 byte[] repPos) {

        int pred = p.p.isVar ? 0 : p.p.id;

        if (p.s.isVar) {
            int v = p.s.id;
            bound[v] = true;
            if (repPred[v] == 0 && pred != 0) { repPred[v] = pred; repPos[v] = 0; }
        }
        if (p.o.isVar) {
            int v = p.o.id;
            bound[v] = true;
            if (repPred[v] == 0 && pred != 0) { repPred[v] = pred; repPos[v] = 1; }
        }
    }

    private static int sharedVars(QueryParser.TriplePattern p, boolean[] bound) {
        int s = 0;
        if (p.s.isVar && bound[p.s.id]) s++;
        if (p.o.isVar && bound[p.o.id]) s++;
        return s;
    }

    private static int newVars(QueryParser.TriplePattern p, boolean[] bound) {
        int n = 0;
        if (p.s.isVar && !bound[p.s.id]) n++;
        if (p.o.isVar && !bound[p.o.id]) n++;
        return n;
    }

    // --------------------------
    // Pretty-print helpers using Dictionary + var names
    // --------------------------
    private static String patToString(QueryParser.TriplePattern p, QueryParser.ParsedQuery q, Dictionary dict) {
        return termToString(p.s, q, dict) + " " + termToString(p.p, q, dict) + " " + termToString(p.o, q, dict);
    }

    private static String termToString(QueryParser.Term t, QueryParser.ParsedQuery q, Dictionary dict) {
        if (t.isVar) return varName(t.id, q);
        if (dict == null) return "CONST(" + t.id + ")";
        return dict.decode(t.id);
    }

    private static String varName(int varId, QueryParser.ParsedQuery q) {
        if (q != null && q.idToVar != null && varId >= 0 && varId < q.idToVar.size()) {
            return q.idToVar.get(varId);
        }
        return "VAR(" + varId + ")";
    }

    private static String predText(int predId, Dictionary dict) {
        if (predId == 0) return "NONE";
        if (dict == null) return "CONST(" + predId + ")";
        return dict.decode(predId);
    }

    private static String boundVarsToString(boolean[] bound, QueryParser.ParsedQuery q) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (int i = 0; i < bound.length; i++) {
            if (bound[i]) {
                if (!first) sb.append(", ");
                sb.append(varName(i, q));
                first = false;
            }
        }
        sb.append("}");
        return sb.toString();
    }

    private static String repsToString(boolean[] bound, int[] repPred, byte[] repPos,
                                       QueryParser.ParsedQuery q, Dictionary dict) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (int i = 0; i < bound.length; i++) {
            if (bound[i]) {
                if (!first) sb.append(" | ");
                sb.append(varName(i, q))
                        .append(": pred=").append(predText(repPred[i], dict))
                        .append(", pos=").append(posName(repPos[i]));
                first = false;
            }
        }
        sb.append("}");
        return sb.toString();
    }

    private static String posName(byte pos) {
        if (pos == 0) return "S";
        if (pos == 1) return "O";
        return "?";
    }

    // --------------------------
    // Pattern size (static) logging helpers
    // --------------------------
    private static final class SizeInfo {
        final int size;
        final String via;
        SizeInfo(int size, String via) { this.size = size; this.via = via; }
    }

    private static SizeInfo patternSizeInfo(QueryParser.TriplePattern pat, Index spo, Index ops, Index pso) {
        int s = pat.s.isVar ? 0 : pat.s.id;
        int p = pat.p.isVar ? 0 : pat.p.id;
        int o = pat.o.isVar ? 0 : pat.o.id;

        if (p != 0) {
            int cnt = countSafe(pso, p, s, o);
            return new SizeInfo(cnt, "PSO(key=p, filter s/o)");
        }
        if (s != 0) {
            int cnt = countSafe(spo, s, p, o);
            return new SizeInfo(cnt, "SPO(key=s, filter p/o)");
        }
        if (o != 0) {
            int cnt = countSafe(ops, o, p, s); // OPS filters are (p,s)
            return new SizeInfo(cnt, "OPS(key=o, filter p/s)");
        }
        return new SizeInfo(Integer.MAX_VALUE, "ALL-VARS (unknown/huge)");
    }

    private static int countSafe(Index idx, int key, int boundSecond, int boundThird) {
        try {
            return idx.count(key, boundSecond, boundThird);
        } catch (Throwable t) {
            // fallback: allocates; OK for logs
            return idx.get(key, boundSecond, boundThird).length / 3;
        }
    }

    // --------------------------
    // Explain struct
    // --------------------------
    private static final class PPXExplain {
        boolean used;
        long estimate;

        int sharedVarId;
        int prevPred;
        byte prevPos;

        int candPred;
        byte candPos;

        String joinType;
    }
}
