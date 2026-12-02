/**
 * Determines the order in which query variables are processed by LTJ.
 *
 * The planner first preserves the parser's variable-ID order when that order
 * is compatible with the index and TrieIterator behavior used by LTJJoin.
 * Otherwise, it searches deterministically for a compatible order.
 */
package query;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import storage.Index;

public final class VariableOrder {
    /** Ordered list of variable IDs. */
    private final List<Integer> order;

    public VariableOrder(List<Integer> order) {
        this.order = order;
    }

    public List<Integer> getOrder() {
        return order;
    }

    public static VariableOrder fromQuery(QueryParser.ParsedQuery q) {
        boolean[] used = new boolean[q.idToVar.size()];

        for (QueryParser.TriplePattern pattern : q.patterns) {
            if (pattern.s.isVar) used[pattern.s.id] = true;
            if (pattern.p.isVar) used[pattern.p.id] = true;
            if (pattern.o.isVar) used[pattern.o.id] = true;
        }

        List<Integer> originalOrder = new ArrayList<>();
        for (int variableId = 0; variableId < used.length; variableId++) {
            if (used[variableId]) originalOrder.add(variableId);
        }

        ValidationResult originalValidation = validateOrder(q, originalOrder);
        if (originalValidation.valid) {
            return new VariableOrder(new ArrayList<>(originalOrder));
        }

        BitSet bound = new BitSet(used.length);
        List<Integer> candidateOrder = new ArrayList<>(originalOrder.size());
        Set<BitSet> failedBoundSets = new HashSet<>();
        Failure firstFailure = originalValidation.failure;

        if (searchOrder(q, originalOrder, bound, candidateOrder,
                failedBoundSets)) {
            return new VariableOrder(new ArrayList<>(candidateOrder));
        }

        throw new IllegalArgumentException(buildNoOrderMessage(
                q, originalOrder, firstFailure));
    }

    private static boolean searchOrder(
            QueryParser.ParsedQuery q,
            List<Integer> originalOrder,
            BitSet bound,
            List<Integer> candidateOrder,
            Set<BitSet> failedBoundSets) {

        if (candidateOrder.size() == originalOrder.size()) {
            return true;
        }

        BitSet state = (BitSet) bound.clone();
        if (failedBoundSets.contains(state)) {
            return false;
        }

        // Try more selective variables first, preserving original order on ties.
List<Integer> candidates = new ArrayList<>(originalOrder);
candidates.sort((a, b) -> {
    int scoreA = selectivityScore(q, a);
    int scoreB = selectivityScore(q, b);

    if (scoreA != scoreB) {
        return Integer.compare(scoreB, scoreA);
    }

    return Integer.compare(originalOrder.indexOf(a),
                           originalOrder.indexOf(b));
});


for (int variableId : candidates) {
            if (bound.get(variableId)) continue;

            Failure failure = validateNextVariable(q, variableId, bound,
                    candidateOrder.size());
            if (failure != null) {
    continue;
}

            bound.set(variableId);
            candidateOrder.add(variableId);

            if (searchOrder(q, originalOrder, bound, candidateOrder,
                    failedBoundSets)) {
                return true;
            }

            candidateOrder.remove(candidateOrder.size() - 1);
            bound.clear(variableId);
        }

        failedBoundSets.add(state);
        return false;
    }

        private static int selectivityScore(
        QueryParser.ParsedQuery q,
        int variableId) {

    int score = 0;

    for (QueryParser.TriplePattern pattern : q.patterns) {
        boolean contains =
                (pattern.s.isVar && pattern.s.id == variableId)
                || (pattern.p.isVar && pattern.p.id == variableId)
                || (pattern.o.isVar && pattern.o.id == variableId);

        if (!contains) {
            continue;
        }

        int constants = 0;

        if (!pattern.s.isVar) constants++;
        if (!pattern.p.isVar) constants++;
        if (!pattern.o.isVar) constants++;

        score += constants * constants;
    }

    return score;
}
    private static ValidationResult validateOrder(
            QueryParser.ParsedQuery q,
            List<Integer> order) {
        BitSet bound = new BitSet(q.idToVar.size());

        for (int level = 0; level < order.size(); level++) {
            int variableId = order.get(level);
            Failure failure = validateNextVariable(q, variableId, bound, level);
            if (failure != null) return ValidationResult.invalid(failure);
            bound.set(variableId);
        }

        return ValidationResult.valid();
    }

    private static Failure validateNextVariable(
            QueryParser.ParsedQuery q,
            int variableId,
            BitSet bound,
            int level) {
        for (int patternIndex = 0; patternIndex < q.patterns.size(); patternIndex++) {
            QueryParser.TriplePattern pattern = q.patterns.get(patternIndex);
            if (!containsVariable(pattern, variableId)) continue;

            Index.IndexType indexType = selectedIndex(pattern);
            Failure failure = validateIterator(q, pattern, patternIndex,
                    variableId, bound, level, indexType);
            if (failure != null) return failure;
        }

        return null;
    }

    /** Mirrors LTJJoin's current constant-priority index-selection block. */
    private static Index.IndexType selectedIndex(QueryParser.TriplePattern pattern) {
        if (!pattern.s.isVar) {
            return Index.IndexType.SPO;
        } else if (!pattern.o.isVar) {
            return Index.IndexType.OPS;
        } else if (!pattern.p.isVar) {
            return Index.IndexType.PSO;
        } else {
            return Index.IndexType.SPO;
        }
    }

    private static Failure validateIterator(
            QueryParser.ParsedQuery q,
            QueryParser.TriplePattern pattern,
            int patternIndex,
            int variableId,
            BitSet bound,
            int level,
            Index.IndexType indexType) {

        QueryParser.Term[] components = indexComponents(pattern, indexType);
        int keyPosition = -1;

        for (int position = 0; position < components.length; position++) {
            QueryParser.Term component = components[position];
            if (component.isVar && component.id == variableId) {
                if (keyPosition >= 0) {
                    return new Failure(patternIndex, variableId, level, indexType,
                            "die aktuelle Variable kommt mehrfach im Pattern vor; "
                                    + "TrieIterator kann diese Gleichheitsbedingung "
                                    + "mit next() nicht sicher als einen Key-Stream abbilden");
                }
                keyPosition = position;
            }
        }

        if (keyPosition < 0) {
            return new Failure(patternIndex, variableId, level, indexType,
                    "die aktuelle Variable wurde im Index-Pattern nicht gefunden");
        }

        // TrieIterator.open() opens a primary bucket only from a pattern
        // constant; a previously bound variable is not enough here.
        if (components[0].isVar) {
            return new Failure(patternIndex, variableId, level, indexType,
                    "die primäre Indexkomponente ist eine Variable; open() kann "
                            + "keinen Bucket anhand eines Bindings öffnen");
        }

        if (keyPosition == 0) {
            return new Failure(patternIndex, variableId, level, indexType,
                    "die aktuelle Variable ist die primäre Indexkomponente");
        }

        for (int position = 0; position < keyPosition; position++) {
            QueryParser.Term component = components[position];
            if (component.isVar && !bound.get(component.id)) {
                return new Failure(patternIndex, variableId, level, indexType,
                        "Indexkomponente vor dem Key ist noch nicht gebunden: "
                                + variableName(q, component.id));
            }
        }

        for (int position = keyPosition + 1; position < components.length; position++) {
            QueryParser.Term component = components[position];
            if (!component.isVar) {
                return new Failure(patternIndex, variableId, level, indexType,
                        "konstante Indexkomponente liegt hinter dem aktuellen Key");
            }
            if (bound.get(component.id)) {
                return new Failure(patternIndex, variableId, level, indexType,
                        "bereits gebundene Variable liegt hinter dem aktuellen Key: "
                                + variableName(q, component.id));
            }
        }

        return null;
    }

    private static QueryParser.Term[] indexComponents(
            QueryParser.TriplePattern pattern,
            Index.IndexType indexType) {
        switch (indexType) {
            case SPO:
                return new QueryParser.Term[] { pattern.s, pattern.p, pattern.o };
            case OPS:
                return new QueryParser.Term[] { pattern.o, pattern.p, pattern.s };
            case PSO:
                return new QueryParser.Term[] { pattern.p, pattern.s, pattern.o };
            default:
                throw new IllegalArgumentException("Unsupported index type: " + indexType);
        }
    }

    private static boolean containsVariable(
            QueryParser.TriplePattern pattern,
            int variableId) {
        return (pattern.s.isVar && pattern.s.id == variableId)
                || (pattern.p.isVar && pattern.p.id == variableId)
                || (pattern.o.isVar && pattern.o.id == variableId);
    }

    private static String buildNoOrderMessage(
            QueryParser.ParsedQuery q,
            List<Integer> variables,
            Failure failure) {
        StringBuilder message = new StringBuilder(
                "No TrieIterator-compatible variable order exists. Variables: ");
        message.append(formatVariables(q, variables));

        if (failure != null) {
            message.append(". First detected incompatibility at level ")
                    .append(failure.level)
                    .append(" for ")
                    .append(variableName(q, failure.variableId))
                    .append(" using ")
                    .append(failure.indexType)
                    .append(" on pattern ")
                    .append(formatPattern(q, q.patterns.get(failure.patternIndex)))
                    .append(": ")
                    .append(failure.reason);
        }

        message.append(". Query patterns: ");
        for (int i = 0; i < q.patterns.size(); i++) {
            if (i > 0) message.append(" ; ");
            message.append(formatPattern(q, q.patterns.get(i)));
        }
        return message.toString();
    }

    private static String formatPattern(
            QueryParser.ParsedQuery q,
            QueryParser.TriplePattern pattern) {
        return formatTerm(q, pattern.s) + " "
                + formatTerm(q, pattern.p) + " "
                + formatTerm(q, pattern.o);
    }

    private static String formatTerm(
            QueryParser.ParsedQuery q,
            QueryParser.Term term) {
        return term.isVar ? variableName(q, term.id) : "CONST(" + term.id + ")";
    }

    private static String variableName(QueryParser.ParsedQuery q, int variableId) {
        if (variableId >= 0 && variableId < q.idToVar.size()) {
            return q.idToVar.get(variableId);
        }
        return "?var" + variableId;
    }

    private static String formatVariables(
            QueryParser.ParsedQuery q,
            List<Integer> variables) {
        StringBuilder result = new StringBuilder("[");
        for (int i = 0; i < variables.size(); i++) {
            if (i > 0) result.append(", ");
            result.append(variableName(q, variables.get(i)));
        }
        return result.append(']').toString();
    }

    private static final class ValidationResult {
        final boolean valid;
        final Failure failure;

        private ValidationResult(boolean valid, Failure failure) {
            this.valid = valid;
            this.failure = failure;
        }

        static ValidationResult valid() {
            return new ValidationResult(true, null);
        }

        static ValidationResult invalid(Failure failure) {
            return new ValidationResult(false, failure);
        }
    }

    private static final class Failure {
        final int patternIndex;
        final int variableId;
        final int level;
        final Index.IndexType indexType;
        final String reason;

        Failure(int patternIndex, int variableId, int level,
                Index.IndexType indexType, String reason) {
            this.patternIndex = patternIndex;
            this.variableId = variableId;
            this.level = level;
            this.indexType = indexType;
            this.reason = reason;
        }
    }
}
