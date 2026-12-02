/**
 * The supported join algorithms: NESTED_LOOP is the original UniAdapt algorithm.
 * LTJ is the LeapfrogTrieJoin algorithm (To change them, you have to go to the top of QueryExecutor and
 * in RDFApiServer in line 1360 change JoinAlgorithm.LTJ or JoinAlgorithm.NESTED_LOOP) and in Query Executor at the top
 */
package query;

public enum JoinAlgorithm {
    NESTED_LOOP, //Original UniAdpat Join algorithm
    LTJ //LeapfrogTrieJoin algorithm
}