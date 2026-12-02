package query;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class LeapfrogIterator {

    private final List<TrieIterator> iterators; /*List of TrieIterator objects
    for example: TrieIterator 1 → possible ?X values from pattern 1
                 TrieIterator 2 → possible ?X values from pattern 2
    */

    private boolean atEnd;

    public LeapfrogIterator(List<TrieIterator> iterators) {
        this.iterators = iterators;
        this.atEnd = iterators.isEmpty(); //If the list is empty, we set atEnd as true
    }

    public void init() {

    if (iterators.isEmpty()) { //If the list is empty, we set atEnd as true
        atEnd = true;
        return;
    }

    if (iterators.size() == 1) { //If there is only one iterator, then there is no intersection
        atEnd = iterators.get(0).atEnd();
        return;
    }

    Collections.sort(iterators, Comparator.comparingInt(TrieIterator::key)); //Sorts the iterators with their current key

    leapfrogSearch(); //Searches an intersection
}

    public boolean atEnd() {
        return atEnd;
    }

    public int key() { //if the iterator finds the same value all the other iterators are on the same key

        if (atEnd) {
            return Integer.MAX_VALUE;
        }

        return iterators.get(0).key(); //Iterators are sorted, iterator with iterators.get(0) smallest key, returns the smallest key
    }

    public void next() { //if there is match next searches the next one

    if (atEnd) {
        return;
    }

    if (iterators.size() == 1) {

        iterators.get(0).next();


        atEnd = iterators.get(0).atEnd();

        return;
    }

    iterators.get(0).next();

    if (iterators.get(0).atEnd()) {
        atEnd = true;
        return;
    }

    leapfrogSearch(); //next search
}

    public void seek(int value) { //jumps to a value that is at least the bigger value

        if (atEnd) {
            return;
        }

        iterators.get(0).seek(value);

        if (iterators.get(0).atEnd()) {
            atEnd = true;
            return;
        }

        leapfrogSearch();
    }

    private void leapfrogSearch() {

    if (iterators.size() < 2) {
        atEnd = iterators.isEmpty()
                || iterators.get(0).atEnd();
        return;
    }

    while (true) {

        TrieIterator min = iterators.get(0);
        TrieIterator max = iterators.get(iterators.size() - 1);

        if (min.atEnd() || max.atEnd()) {
            atEnd = true;
            return;
        }

        if (min.key() == max.key()) {
            atEnd = false;
            return;
        }

        min.seek(max.key());

        if (min.atEnd()) {
            atEnd = true;
            return;
        }

        // Den vorgerückten Iterator wieder einsortieren.
        iterators.remove(0);

        int key = min.key();
        int position = 0;

        while (position < iterators.size()
                && iterators.get(position).key() <= key) {
            position++;
        }

        iterators.add(position, min);
    }
}

    public List<TrieIterator> iterators() {
        return iterators;
    }
}