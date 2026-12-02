package query;

import java.util.ArrayList;
import java.util.List;

import storage.Index;
import storage.SFreqPIndex;



public final class LTJJoin {
public static QueryExecutor.BindingTable join(
        QueryParser.ParsedQuery q, //parsed query
        Index spo,
        Index ops,
        Index pso,
        SFreqPIndex sFreqP, //UniAdapt index for statistics
        QueryExecutor.ExecutionStats execStats //other stats
) {
        //System.out.println("LTJ gestartet");
        VariableOrder order = VariableOrder.fromQuery(q); //create a variable order
        List<Integer> variables = order.getOrder(); //gets the list
        //System.out.println("Variable order: " + variables);

        ArrayList<ArrayList<TrieIterator>> trieIteratorsPerVariable = new ArrayList<>(); //every variable is a list of TrieIterators (one variable can exsist in more triple patterns)
        
        for (int variableId : variables) { //variable by variable

        ArrayList<TrieIterator> iterators = new ArrayList<>(); //list for the current variable

        for (QueryParser.TriplePattern pattern : q.patterns) { //Is the current variable actually in other triple patterns

        if ((pattern.s.isVar && pattern.s.id == variableId) ||
            (pattern.p.isVar && pattern.p.id == variableId) ||
            (pattern.o.isVar && pattern.o.id == variableId)) { //Does variableId appear as a subject, predicate, or object in this pattern

        Index index;

        if (!pattern.s.isVar) { //choosing the right index (if, s, p or o is a constant, if all of them are we choose spo)
            index = spo;
        } else if (!pattern.o.isVar) {
            index = ops;
        } else if (!pattern.p.isVar) {
            index = pso;
        } else {
            index = spo; //Fallback
        }

        iterators.add(new TrieIterator(index, pattern, variableId)); //Create a TrieIterator for this triple pattern, use this index, and have it process the current variable `variableId`
        //with more patterns have the same f.e. ?x, then we have more iterators

        /*TrieIterator it = new TrieIterator(index, pattern, variableId);
        iterators.add(it);*/
            }
    }

    trieIteratorsPerVariable.add(iterators); //saving the list for this variable

}

/*After this we have something like this: 
Variable 0 → [Iterator A, Iterator B]
Variable 1 → [Iterator C, Iterator D, Iterator E]
Variable 2 → [Iterator F]*/

List<LeapfrogIterator> leapfrogs = new ArrayList<>(); //for every variable we create a LeapFrog Iterator
int[] bindings = new int[q.idToVar.size()]; //Bindinglist with the count of the variables
for (int i = 0; i < bindings.length; i++) { //initalizing every binding as unbound [0,0,0,...]
    bindings[i] = 0;
}

    for (ArrayList<TrieIterator> iterators : trieIteratorsPerVariable) { //For each variable, we take its list of TrieIterators and construct a LeapfrogIterator from them.
    //Every variable has its own Leapfrog consisting of multiple TrieIterators
        leapfrogs.add(new LeapfrogIterator(iterators));
    }
        QueryExecutor.BindingTable result = //results
        new QueryExecutor.BindingTable(q.idToVar.size(), 64);

search(0, variables, trieIteratorsPerVariable, leapfrogs,
        bindings, result, q.patterns, spo);
    return result;
    }

    private static void search(
        int level, //Which variable do we use right now
        List<Integer> variables, //order of the variables
        List<ArrayList<TrieIterator>> trieIteratorsPerVariable, //Which TrieIterators belong to which variable
        List<LeapfrogIterator> leapfrogs, //Leapfrog for every variable
        int[] bindings, // which variable is already bound
        QueryExecutor.BindingTable result, //saving the results
        List<QueryParser.TriplePattern> patterns,
        Index spo
    ) {
        
    if (level == variables.size()) { //ÄNDERUNG Termination of Recursion

        int[] row = new int[result.cols];

        for (int i = 0; i < result.cols; i++) {
            row[i] = bindings[i];
        }

        // ============================================================
        // IMPROVEMENT: Preserve Bag Semantics / Duplicate Multiplicity
        //
        // LTJ finds each distinct complete binding once because the
        // trie iterators operate on distinct join keys.
        //
        // SPARQL SELECT uses bag semantics, however, so duplicate
        // source triples must contribute multiple identical result rows.
        //
        // For the complete binding found by LTJ, determine the number
        // of matching raw triples for every triple pattern and multiply
        // these multiplicities.
        //
        // Example:
        //   Pattern A occurs 1 time
        //   Pattern B occurs 2 times
        //   => complete binding occurs 1 * 2 = 2 times
        //
        // This preserves duplicate result rows without changing the
        // Leapfrog search or iterator traversal.
        // ============================================================
        long multiplicity = 1L;
        for (QueryParser.TriplePattern pattern : patterns) {
            int s = pattern.s.isVar ? bindings[pattern.s.id] : pattern.s.id;
            int p = pattern.p.isVar ? bindings[pattern.p.id] : pattern.p.id;
            int o = pattern.o.isVar ? bindings[pattern.o.id] : pattern.o.id;

            int patternMultiplicity = spo.count(s, p, o);
            if (patternMultiplicity == 0) {
                return;
            }
            multiplicity *= patternMultiplicity;
        }

        for (long copy = 0; copy < multiplicity; copy++) {
            result.addRowFrom(row, 0, row.length);
        }
        // ============================================================
        // END IMPROVEMENT: Preserve Bag Semantics / Duplicate Multiplicity
        // ============================================================
        return;
        }

        LeapfrogIterator leapfrog = leapfrogs.get(level); //Leafrog for every variable
        for (TrieIterator iterator : trieIteratorsPerVariable.get(level)) { //Open all trie iterators associated with the current variable and take into account the bindings known from previous variables
        iterator.open(bindings);
    }

    leapfrog.init(); //Initialize Leapfrog 

    if (leapfrog.atEnd()) { //No commen value for this variable
        return;
    }

    while (!leapfrog.atEnd()) {
  

        int value = leapfrog.key(); //get common value and put it into bindings
        bindings[variables.get(level)] = value; //ÄNDERUNG


        boolean ok = true;

    for (TrieIterator iterator : trieIteratorsPerVariable.get(level)) { //Checking again if there is a common value
        boolean m = iterator.matchesBindings(bindings);

        if (!m) {
            ok = false;
            break;
        }
    }

        if (!ok) {
            leapfrog.next();
            continue;
        }


        search(level + 1, //If current value fits, go to the next value
                variables,
                trieIteratorsPerVariable,
                leapfrogs,
                bindings,
                result,
                patterns,
                spo);


        for (TrieIterator iterator : trieIteratorsPerVariable.get(level)) {
            iterator.up(); //Nothing to do here, in theory one level back
        }
        leapfrog.next(); //next common value searching
    }

    bindings[variables.get(level)] = 0; //deliting unbound variables //ÄNDERUNG
}
}
