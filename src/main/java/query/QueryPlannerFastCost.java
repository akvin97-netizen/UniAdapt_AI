package query;

import storage.Index;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class QueryPlannerFastCost {

    private QueryPlannerFastCost() {}

    public static QueryParser.ParsedQuery reorder(QueryParser.ParsedQuery q,
                                                  Index spo, Index ops, Index pso) {

        List<QueryParser.TriplePattern> rem = new ArrayList<>(q.patterns);
        List<QueryParser.TriplePattern> ordered = new ArrayList<>(q.patterns.size());

        HashSet<Integer> boundVars = new HashSet<>(16);

        // Seed: choose the best “anchor” pattern using cheap estimates
        int seedIdx = pickBest(rem, boundVars, spo, ops, pso);
        QueryParser.TriplePattern seed = rem.remove(seedIdx);
        ordered.add(seed);
        addVars(boundVars, seed);

        // Greedy: pick next best given current bound vars
        while (!rem.isEmpty()) {
            int bestIdx = pickBest(rem, boundVars, spo, ops, pso);
            QueryParser.TriplePattern next = rem.remove(bestIdx);
            ordered.add(next);
            addVars(boundVars, next);
        }

        return new QueryParser.ParsedQuery(
                q.prefixes, q.varToId, q.idToVar, q.selectVarIds, q.selectAll, ordered
        );
    }

    private static int pickBest(List<QueryParser.TriplePattern> pats,
                                HashSet<Integer> boundVars,
                                Index spo, Index ops, Index pso) {

        int bestIdx = 0;
        long bestScore = Long.MIN_VALUE;

        for (int i = 0; i < pats.size(); i++) {
            QueryParser.TriplePattern p = pats.get(i);

            // 1) Prefer patterns that connect to already-bound vars (avoid cartesian product)
            int shared = sharedVars(p, boundVars);
            int newVars = newVars(p, boundVars);

            // 2) Estimate result size cheaply (smaller is better)
            int est = estimateCount(p, boundVars, spo, ops, pso);

            // Score: high shared, low newVars, low est
            // (Use log-ish compression to avoid overflow / extreme dominance)
            long score = shared * 1_000_000L
                    - newVars * 2_000_000L
                    - est;

            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static int estimateCount(QueryParser.TriplePattern pat,
                                     HashSet<Integer> boundVars,
                                     Index spo, Index ops, Index pso) {

        final int UNBOUND = 0;

        int s = valueIfKnown(pat.s, boundVars);
        int p = valueIfKnown(pat.p, boundVars);
        int o = valueIfKnown(pat.o, boundVars);

        // If nothing is known, discourage heavily (would need full scan)
        if (s == UNBOUND && p == UNBOUND && o == UNBOUND) return Integer.MAX_VALUE / 2;

        // If we have a real KEY value (constant or already-bound var value in general),
        // for planning we only have constants reliably. But that's enough to pick good anchors.
        if (s != UNBOUND) {
            // SPO key=S, second=P, third=O
            if (p == UNBOUND && o == UNBOUND) return spo.getView(s).sizeTriples();
            return spo.count(s, p, o);
        }

        if (o != UNBOUND) {
            // OPS key=O, second=P, third=S
            if (p == UNBOUND && s == UNBOUND) return ops.getView(o).sizeTriples();
            return ops.count(o, p, s);
        }

        if (p != UNBOUND) {
            // PSO key=P, second=S, third=O
            if (s == UNBOUND && o == UNBOUND) return pso.getView(p).sizeTriples();
            return pso.count(p, s, o);
        }

        return Integer.MAX_VALUE / 2;
    }

    /**
     * Returns dictId for constants. For variables: unknown at plan time -> UNBOUND.
     * (We only treat constants as known during planning, which keeps it fast.)
     */
    private static int valueIfKnown(QueryParser.Term t, HashSet<Integer> boundVars) {
        if (!t.isVar) return t.id; // constant dictId
        // variable value is not known at plan time => treat as unknown
        // (boundVars is used for connectivity scoring, not for exact values)
        return 0;
    }

    private static int sharedVars(QueryParser.TriplePattern p, HashSet<Integer> bound) {
        int s = 0;
        if (p.s.isVar && bound.contains(p.s.id)) s++;
        if (p.p.isVar && bound.contains(p.p.id)) s++;
        if (p.o.isVar && bound.contains(p.o.id)) s++;
        return s;
    }

    private static int newVars(QueryParser.TriplePattern p, HashSet<Integer> bound) {
        int n = 0;
        if (p.s.isVar && !bound.contains(p.s.id)) n++;
        if (p.p.isVar && !bound.contains(p.p.id)) n++;
        if (p.o.isVar && !bound.contains(p.o.id)) n++;
        return n;
    }

    private static void addVars(HashSet<Integer> bound, QueryParser.TriplePattern p) {
        if (p.s.isVar) bound.add(p.s.id);
        if (p.p.isVar) bound.add(p.p.id);
        if (p.o.isVar) bound.add(p.o.id);
    }
}
