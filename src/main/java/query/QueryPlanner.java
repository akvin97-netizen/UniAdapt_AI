package query;

import storage.Dictionary;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * heuristic planner:
 * - avoid starting with patterns that introduce disjoint vars (cartesian products)
 * - prefer patterns that share vars already bound
 * - keep constants early if possible
 *
 * Added logging (optional) with Dictionary decoding.
 */
public final class QueryPlanner {

    private QueryPlanner() {}

    /** No logging. */
    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q) {
        return reorder(q, null, null);
    }

    /** Logging without decoding constants (prints CONST(id)). */
    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q, PrintStream log) {
        return reorder(q, null, log);
    }

    /** Logging with Dictionary decoding of constants (prints IRIs/literals). */
    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q, Dictionary dict, PrintStream log) {
        List<QueryParser.TriplePattern> remaining = new ArrayList<>(q.patterns);
        List<QueryParser.TriplePattern> ordered = new ArrayList<>(q.patterns.size());

        HashSet<Integer> boundVars = new HashSet<>(16);

        if (log != null) {
            log.println("====== Simple Planner ======");
            log.println("[SIMPLE] Input patterns:");
            for (int i = 0; i < remaining.size(); i++) {
                log.printf("  [%d] %s%n", i, patToString(remaining.get(i), q, dict));
            }
        }

        // Seed: pick best "starting" pattern: has at least one constant (most selective)
        int seedIdx = pickSeed(remaining, q, dict, log);
        QueryParser.TriplePattern seed = remaining.remove(seedIdx);
        ordered.add(seed);
        addVars(boundVars, seed);

        if (log != null) {
            log.printf("[SIMPLE] SEED chosen: %s%n", patToString(seed, q, dict));
            log.println("[SIMPLE] Bound vars after seed: " + boundVarsToString(boundVars, q));
            log.println("----------------------------------------");
        }

        // Greedy: always pick next pattern that shares vars with boundVars (highest overlap),
        // and penalize ones that introduce totally new vars (cartesian product).
        int step = 1;
        while (!remaining.isEmpty()) {
            int bestIdx = 0;
            int bestScore = Integer.MIN_VALUE;

            if (log != null) {
                log.printf("[SIMPLE] Step %d: evaluating %d candidates%n", step, remaining.size());
            }

            for (int i = 0; i < remaining.size(); i++) {
                QueryParser.TriplePattern p = remaining.get(i);
                int sc = score(boundVars, p);

                if (log != null) {
                    ScoreExplain ex = explainScore(boundVars, p);
                    log.printf("  cand[%d]=%s%n", i, patToString(p, q, dict));
                    log.printf("    shared=%d newVars=%d constants=%d => score=%d%n",
                            ex.shared, ex.newVars, ex.constants, sc);
                }

                if (sc > bestScore) {
                    bestScore = sc;
                    bestIdx = i;
                }
            }

            QueryParser.TriplePattern next = remaining.remove(bestIdx);
            ordered.add(next);
            addVars(boundVars, next);

            if (log != null) {
                log.printf("[SIMPLE] Step %d CHOSEN: %s%n", step, patToString(next, q, dict));
                log.printf("[SIMPLE] Step %d bestScore=%d%n", step, bestScore);
                log.println("[SIMPLE] Bound vars now: " + boundVarsToString(boundVars, q));
                log.println("----------------------------------------");
            }

            step++;
        }

        if (log != null) {
            log.println("[SIMPLE] Final plan:");
            for (int i = 0; i < ordered.size(); i++) {
                log.printf("  [%d] %s%n", i, patToString(ordered.get(i), q, dict));
            }
            log.println("===========================");
        }

        // Return a new ParsedQuery with reordered patterns (reuse other fields)
        return new QueryParser.ParsedQuery(
                q.prefixes, q.varToId, q.idToVar, q.selectVarIds, q.selectAll, ordered
        );
    }

    // -----------------------------
    // Seed selection with logs
    // -----------------------------
    private static int pickSeed(List<QueryParser.TriplePattern> patterns,
                                QueryParser.ParsedQuery q,
                                Dictionary dict,
                                PrintStream log) {
        int bestIdx = 0;
        int best = Integer.MIN_VALUE;

        if (log != null) log.println("[SIMPLE] Seed scoring:");

        for (int i = 0; i < patterns.size(); i++) {
            QueryParser.TriplePattern p = patterns.get(i);
            int constants = (p.s.isVar ? 0 : 1) + (p.p.isVar ? 0 : 1) + (p.o.isVar ? 0 : 1);
            int vars = (p.s.isVar ? 1 : 0) + (p.p.isVar ? 1 : 0) + (p.o.isVar ? 1 : 0);
            int score = constants * 10 - vars; // prefer constants

            if (log != null) {
                log.printf("  seed[%d]=%s constants=%d vars=%d seedScore=%d%n",
                        i, patToString(p, q, dict), constants, vars, score);
            }

            if (score > best) { best = score; bestIdx = i; }
        }

        if (log != null) log.printf("[SIMPLE] Seed bestIdx=%d bestScore=%d%n", bestIdx, best);
        return bestIdx;
    }

    private static int score(HashSet<Integer> bound, QueryParser.TriplePattern p) {
        int shared = 0, newVars = 0, constants = 0;

        if (p.s.isVar) { if (bound.contains(p.s.id)) shared++; else newVars++; } else constants++;
        if (p.p.isVar) { if (bound.contains(p.p.id)) shared++; else newVars++; } else constants++;
        if (p.o.isVar) { if (bound.contains(p.o.id)) shared++; else newVars++; } else constants++;

        // Big reward for shared vars, big penalty for introducing new vars.
        return shared * 100 + constants * 10 - newVars * 200;
    }

    private static ScoreExplain explainScore(HashSet<Integer> bound, QueryParser.TriplePattern p) {
        int shared = 0, newVars = 0, constants = 0;

        if (p.s.isVar) { if (bound.contains(p.s.id)) shared++; else newVars++; } else constants++;
        if (p.p.isVar) { if (bound.contains(p.p.id)) shared++; else newVars++; } else constants++;
        if (p.o.isVar) { if (bound.contains(p.o.id)) shared++; else newVars++; } else constants++;

        return new ScoreExplain(shared, newVars, constants);
    }

    private static void addVars(HashSet<Integer> bound, QueryParser.TriplePattern p) {
        if (p.s.isVar) bound.add(p.s.id);
        if (p.p.isVar) bound.add(p.p.id);
        if (p.o.isVar) bound.add(p.o.id);
    }

    // -----------------------------
    // Pretty-print helpers
    // -----------------------------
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

    private static String boundVarsToString(HashSet<Integer> bound, QueryParser.ParsedQuery q) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        boolean first = true;
        for (Integer id : bound) {
            if (!first) sb.append(", ");
            sb.append(varName(id, q));
            first = false;
        }
        sb.append("}");
        return sb.toString();
    }

    private static final class ScoreExplain {
        final int shared, newVars, constants;
        ScoreExplain(int shared, int newVars, int constants) {
            this.shared = shared;
            this.newVars = newVars;
            this.constants = constants;
        }
    }
}
