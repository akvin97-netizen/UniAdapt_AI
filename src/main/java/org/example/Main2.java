package org.example;

import java.nio.file.Path;
import java.nio.file.Paths;

import query.MultiThreadQueryRunner;
import storage.Dictionary;
import storage.Index;
import storage.NtFileLoader;
import storage.PPXStat;
import storage.PredStatsStore;





public class Main2 {



    public static void main(String[] args) throws Exception {

        //Path ntPath = Paths.get("test.nt");
        Path ntPath = Paths.get("LUBM1_reasoned.nt"); //1 university
        //Path ntPath = Paths.get("LUBM1-big_reasoned.nt"); //50 university
        //Path ntPath = Paths.get("LUBM34_reasoned.nt"); //34 university

        //Path ntPath = Paths.get("watdiv20M.nt"); //WatDiv 20M
        //Path ntPath = Paths.get("watdiv10M.nt"); //WatDiv 10M
        //Path ntPath = Paths.get("watdiv30M.nt"); //WatDiv 30M



        Dictionary dict = new Dictionary(1, 1_000_000);

        Index spo = new Index(Index.IndexType.SPO, 300_000);
        Index ops = new Index(Index.IndexType.OPS, 300_000);
        Index pso = new Index(Index.IndexType.PSO, 200_000);

        long t0 = System.nanoTime();
        NtFileLoader.Stats st = NtFileLoader.load(ntPath, dict, spo, ops, pso);

        spo.sort();
        ops.sort();
        pso.sort();

        long t1 = System.nanoTime();

        System.out.println("Loaded file: " + ntPath);
        System.out.println("Triples: " + st.triples);
        System.out.println("Dictionary size: " + dict.size());
        System.out.printf("Load time: %.3f s%n", (t1 - t0) / 1e9);

        // ---- optional: build pred stats once (for cost planner) ----
        PredStatsStore predStats = PredStatsStore.buildFromPSO(pso, 256);

        // ---- optional: build PPXStat (if you already have it) ----
        // If you haven't wired PPXStat building yet, keep it null.
        PPXStat ppx = null;

        int threads = Math.max(1, Runtime.getRuntime().availableProcessors());
        MultiThreadQueryRunner.PlannerMode mode = MultiThreadQueryRunner.PlannerMode.NONE;
        Path queryFile = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-t".equals(a) && i + 1 < args.length) {
                threads = Integer.parseInt(args[++i]);
            } else if ("-mode".equals(a) && i + 1 < args.length) {
                String m = args[++i].toLowerCase();
                if ("none".equals(m)) mode = MultiThreadQueryRunner.PlannerMode.NONE;
                else if ("simple".equals(m)) mode = MultiThreadQueryRunner.PlannerMode.SIMPLE;
                else if ("cost".equals(m)) mode = MultiThreadQueryRunner.PlannerMode.COST;
                else if ("ppx".equals(m)) mode = MultiThreadQueryRunner.PlannerMode.PPX;
                else throw new IllegalArgumentException("Unknown mode: " + m);
            } else {
                queryFile = Paths.get(a);
            }
        }

        MultiThreadQueryRunner runner = new MultiThreadQueryRunner(
                dict, spo, ops, pso,
                null,                // ✅ new param
                threads,
                mode,
                ppx,
                predStats,
                System.out
        );


        if (queryFile != null) {
            runner.runBatchFile(queryFile);
        } else {
            runner.runInteractive();
        }
    }
}
