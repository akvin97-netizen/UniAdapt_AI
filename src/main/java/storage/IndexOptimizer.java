package storage;

public final class IndexOptimizer {
    private IndexOptimizer() {}





    public static final class Result {
        public final int freqPredId;
        public final int[] primaryVal;
        public final byte[] multiFlag;
        public final SFreqPIndex s_freq_p;

        Result(int freqPredId, int[] primaryVal, byte[] multiFlag, SFreqPIndex s_freq_p) {
            this.freqPredId = freqPredId;
            this.primaryVal = primaryVal;
            this.multiFlag = multiFlag;
            this.s_freq_p = s_freq_p;
        }
    }


    public static Result optimize(Index spo, Index ops, Index pso) {


        int freqPred = findMostCommonPredicateFromPSO(pso);


        if (freqPred == 0) {
            spo.sort(); ops.sort(); pso.sort();
            return new Result(0, new int[0], new byte[0], SFreqPIndex.EMPTY);
        }

        int maxNode = findMaxNodeIdFromSPO(spo);

        int[] primary = new int[maxNode + 1];
        byte[] multi  = new byte[maxNode + 1];

        fillPrimaryAndMultiFromSPO(spo, freqPred, primary, multi);

        spo.sortWithFreqGroup(primary, multi);
        ops.sortWithFreqGroup(primary, multi);
        pso.sortWithFreqGroup(primary, multi);

        spo.buildGroupBlocks(primary, multi);
        ops.buildGroupBlocks(primary, multi);
        pso.buildGroupBlocks(primary, multi);

        SFreqPIndex sFreqP = SFreqPIndex.build(spo, freqPred, maxNode);

        return new Result(freqPred, primary, multi, sFreqP);
    }



    private static void fillPrimaryAndMultiFromSPO(Index spo, int freqPred, int[] primary, byte[] multi) {
        spo.forEachBucket((sKey, view) -> {
            int[] d = view.data();
            int n = view.sizeInts();

            for (int i = 0; i < n; i += 3) {
                int s = d[i];
                int p = d[i + 1];
                int o = d[i + 2];

                if (p != freqPred) continue;
                if (s <= 0 || s >= primary.length) continue;

                int cur = primary[s];
                if (cur == 0) {
                    primary[s] = o;
                } else if (cur != o) {
                    multi[s] = 1;
                    if (o < cur) primary[s] = o; // keep deterministic representative
                }
            }
        });
    }


    private static int findMostCommonPredicate(Index pso) {
        final int[] bestPred = {0};
        final int[] bestCnt  = {0};

        pso.forEachBucket((p, view) -> {
            int c = view.sizeTriples();
            if (c > bestCnt[0]) {
                bestCnt[0] = c;
                bestPred[0] = p;
            }
        });

        return bestPred[0];
    }



    private static void fillNodeTypesFromSPO(Index spo, int typePred, int[] nodeType) {
        spo.forEachBucket((sKey, view) -> {
            int[] d = view.data();
            int n = view.sizeInts();

            for (int i = 0; i < n; i += 3) {
                int s = d[i];
                int p = d[i + 1];
                int o = d[i + 2];

                if (p != typePred) continue;
                if (s <= 0 || s >= nodeType.length) continue;

                int existing = nodeType[s];
                if (existing == 0 || o < existing) nodeType[s] = o; // deterministic if multiple types
            }
        });
    }



    public static int findMostCommonPredicateFromPSO(Index pso) {
        final int[] bestPred = {0};
        final int[] bestCnt  = {0};

        pso.forEachBucket((p, view) -> {
            int c = view.sizeTriples();
            if (c > bestCnt[0]) {
                bestCnt[0] = c;
                bestPred[0] = p;
            }
        });

        return bestPred[0];
    }

    public static int findMaxNodeIdFromSPO(Index spo) {
        final int[] max = {0};

        spo.forEachBucket((sKey, view) -> {
            int[] d = view.data();
            int n = view.sizeInts();
            for (int i = 0; i < n; i += 3) {
                int s = d[i];
                int o = d[i + 2];
                if (s > max[0]) max[0] = s;
                if (o > max[0]) max[0] = o;
            }
        });

        return max[0];
    }

}
