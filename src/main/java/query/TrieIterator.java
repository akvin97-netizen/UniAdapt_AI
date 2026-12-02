package query;

import storage.Index;

public final class TrieIterator {

    private final Index index; //Index on which the iterator is working (SPO, PSO, OPS)
    private int position; //The current position in the bucket for example: [S,P,O, S,P,O, S,P,O]
    private final QueryParser.TriplePattern pattern; //Triplepattern from the Query f.e.(S=?x. P=?rdf:type, O=?ub:sex)

    private Index.TripleView currentView;

    private final int variableId; //Which value (ID) belongs to which variable

    private int begin; //Showing the are inside currentView
    private int end;

    public TrieIterator(Index index, //Constructor with index, pattern and variableID are stored the rest is zero or empty
                QueryParser.TriplePattern pattern,int variableId) {
    this.index = index;
    this.pattern = pattern;
    this.variableId = variableId;
    this.currentView = Index.TripleView.EMPTY;
    this.position = 0;
    this.begin = 0;
    this.end = 0;
    }

    public void open(int key) { //Open bucket with this key (Getting the bucket, set begin to 0, end with the amount of integers)
        currentView = index.getView(key);
        begin = 0;
        end = currentView.sizeInts();
        position = begin;
    }

    public void open() { //Open with index

    if (index.type() == Index.IndexType.SPO && !pattern.s.isVar) {
        open(pattern.s.id);
        return;
    }

    if (index.type() == Index.IndexType.OPS && !pattern.o.isVar) {
        open(pattern.o.id);
        return;
    }

    if (index.type() == Index.IndexType.PSO && !pattern.p.isVar) {
        open(pattern.p.id);
        return;
    }

    currentView = Index.TripleView.EMPTY;
    position = 0;
    begin = 0;
    end = 0;
    }

private boolean matchesConstants() { //Does the triple suit the constant

    if (!pattern.s.isVar && pattern.s.id != subject()) {
        return false;
    }

    if (!pattern.p.isVar && pattern.p.id != predicate()) {
        return false;
    }

    if (!pattern.o.isVar && pattern.o.id != object()) {
        return false;
    }

    return true;
}
    public void up() {
    // nothing to do for bucket based iterator
    }

    public Index.TripleView currentView() { //Current view
        return currentView;
    }

    public Index index() { //Current index
        return index;
    }
    public void reset() { //Setting the current position back
        position = 0;
    }

    public boolean atEnd() { //Is the current position the end?
        return position >= end;
    }

    public void next() { //Next value in the list, not the next position (Leapfrog) f.e. (2,2,3), returns 3

    if (atEnd()) {
        return;
    }

    int currentKey = key();

    do {
        position += 3;
    } while (!atEnd() && key() == currentKey);
    }

    public int subject() { //return the current subject of the triple
    return currentView.data()[position];
    }

    public int predicate() { //return the current predicte of the triple
        return currentView.data()[position + 1];
    }

    public int object() { //return the current object of the triple
        return currentView.data()[position + 2];
    }
    public void seek(int value) {
    if (atEnd()) {
        return;
    }

    if (isCurrentVariableSecond()) {
        int lo = position / 3;
        int hi = end / 3;

        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int candidatePosition = mid * 3;

            int candidateKey;

            if (index.type() == Index.IndexType.PSO) {
                candidateKey = currentView.data()[candidatePosition];
            } else {
                candidateKey = currentView.data()[candidatePosition + 1];
            }

            if (candidateKey < value) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }

        position = lo * 3;

        if (position >= end) {
            position = end;
        }

        return;
    }

    while (!atEnd()) {
        if (key() >= value) {
            return;
        }

        next();
    }
}
    public int key() { //Which value does the current variable has for the current TrieIterator (For checking multiple TrieIterators) f.e. Iterator 1. → 44, 101, 124, Iterator 2: → 44, 88, 124

    if (atEnd()) {
        return Integer.MAX_VALUE;
    }

    if (pattern.s.isVar && pattern.s.id == variableId) {
        return subject();
    }

    if (pattern.p.isVar && pattern.p.id == variableId) {
        return predicate();
    }

    if (pattern.o.isVar && pattern.o.id == variableId) {
        return object();
    }

    return Integer.MAX_VALUE;
    }
    public boolean matchesBindings(int[] bindings) { //Checking if triple values match (Already found ones vs new ones)

    if (pattern.s.isVar) {
        int value = bindings[pattern.s.id];
        if (value != 0 && value != subject()) {
            return false;
        }
    }

    if (pattern.p.isVar) {
        int value = bindings[pattern.p.id];
        if (value != 0 && value != predicate()) {
            return false;
        }
    }

    if (pattern.o.isVar) {
        int value = bindings[pattern.o.id];
        if (value != 0 && value != object()) {
            return false;
        }
    }

    return true;
    }

    public QueryParser.TriplePattern pattern() { //return the saved triple pattern
    return pattern;
    }

    public int variableId() {
    return variableId;
    }

    private int getBoundSecond(int[] bindings) {

    if (index.type() == Index.IndexType.SPO) {
        // SPO: S, P, O → zweite Komponente = P
        if (!pattern.p.isVar) {
            return pattern.p.id;
        }

        if (pattern.p.id != variableId) {
            return bindings[pattern.p.id];
        }
    }

    if (index.type() == Index.IndexType.OPS) {
        // OPS: O, P, S → zweite Komponente = P
        if (!pattern.p.isVar) {
            return pattern.p.id;
        }

        if (pattern.p.id != variableId) {
            return bindings[pattern.p.id];
        }
    }

    if (index.type() == Index.IndexType.PSO) {
        // PSO: P, S, O → zweite Komponente = S
        if (!pattern.s.isVar) {
            return pattern.s.id;
        }

        if (pattern.s.id != variableId) {
            return bindings[pattern.s.id];
        }
    }

    return 0;
}
private int secondAt(int triplePosition) {

    if (index.type() == Index.IndexType.SPO) {
        return currentView.data()[triplePosition + 1];
    }

    if (index.type() == Index.IndexType.OPS) {
        return currentView.data()[triplePosition + 1];
    }

    // PSO
    return currentView.data()[triplePosition];
}
private int findFirstSecond(int second) {

    int low = 0;
    int high = currentView.sizeInts() / 3;

    while (low < high) {

        int mid = (low + high) >>> 1;
        int pos = mid * 3;

        if (secondAt(pos) < second) {
            low = mid + 1;
        } else {
            high = mid;
        }
    }

    return low * 3;
}
private int findEndSecond(int second) {

    int low = 0;
    int high = currentView.sizeInts() / 3;

    while (low < high) {

        int mid = (low + high) >>> 1;
        int pos = mid * 3;

        if (secondAt(pos) <= second) {
            low = mid + 1;
        } else {
            high = mid;
        }
    }

    return low * 3;
}


private boolean isCurrentVariableSecond() {
    if (index.type() == Index.IndexType.PSO) {
        return pattern.s.isVar && pattern.s.id == variableId;
    }

    return pattern.p.isVar && pattern.p.id == variableId;
}

    public void open(int[] bindings) {


    open();

    if (currentView == Index.TripleView.EMPTY || bindings == null) {
        return;
    }

    begin = 0;
    end = currentView.sizeInts();

    int boundSecond = getBoundSecond(bindings);

    if (boundSecond != 0) {
        begin = findFirstSecond(boundSecond);
        end = findEndSecond(boundSecond);

        position = begin;
        return;
    }

    // Fast path: current variable is the sorted second component.
// VariableOrder guarantees that the primary component is constant
// and all components after the current key are unbound variables.
if (isCurrentVariableSecond()) {
    begin = 0;
    end = currentView.sizeInts();
    position = begin;
    return;
}

// Fallback: linear scan
while (begin < end) {
    position = begin;

    if (matchesConstants() && matchesPreviousBindings(bindings)) {
        break;
    }

    begin += 3;
}

end = begin;

while (end < currentView.sizeInts()) {
    position = end;

    if (!matchesConstants() || !matchesPreviousBindings(bindings)) {
        break;
    }

    end += 3;
}

position = begin;
}
    private boolean matchesPreviousBindings(int[] bindings) { //We check a variable only if it is not the variable that this iterator is currently processing itself.

    if (pattern.s.isVar &&
        pattern.s.id != variableId) {

        int value = bindings[pattern.s.id];

        if (value != 0 && value != subject()) {
            return false;
        }
    }

    if (pattern.p.isVar &&
        pattern.p.id != variableId) {

        int value = bindings[pattern.p.id];

        if (value != 0 && value != predicate()) {
            return false;
        }
    }

    if (pattern.o.isVar &&
        pattern.o.id != variableId) {

        int value = bindings[pattern.o.id];

        if (value != 0 && value != object()) {
            return false;
        }
    }

    return true;
    }
}