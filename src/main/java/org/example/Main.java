package org.example;

import java.nio.file.Path;
import java.nio.file.Paths;

import query.QueryExecutor;
import query.QueryParser;
import query.QueryPlannerCostBased;
import storage.Dictionary;
import storage.Index;
import storage.NtFileLoader;
import storage.PPXStat;
import storage.PPXStatBuilder;
import storage.PPXStatHandle;
import storage.PPXStatService;
import storage.PredStatsStore;
import storage.SpecialIndexConfig;

public class Main {

    public static void main(String[] args) throws Exception {

        printHeapStats("start");



        Path ntPath = Paths.get("/Users/apple/IdeaProjects/LUBM temp/data/University1_.nt");

        Dictionary dict = new Dictionary(1, 1_000_000);

        Index spo = new Index(Index.IndexType.SPO, 300_000);
        Index ops = new Index(Index.IndexType.OPS, 300_000);
        Index pso = new Index(Index.IndexType.PSO, 200_000);

        long t0 = System.nanoTime();

        NtFileLoader.Stats st = NtFileLoader.load(ntPath, dict, spo, ops, pso);

        // optional but recommended
        spo.sort();
        ops.sort();
        pso.sort();

        PredStatsStore predStats = PredStatsStore.buildFromPSO(pso, 200); // LUBM has small #predicates


        long t1 = System.nanoTime();
        double loadSec = (t1 - t0) / 1e9;

        System.out.println("Loaded file: " + ntPath);
        System.out.println("Lines: " + st.lines);
        System.out.println("Triples: " + st.triples);
        System.out.println("Skipped: " + st.skipped);
        System.out.println("Dictionary size: " + dict.size());
        System.out.printf("Load+Index time: %.3f s%n", loadSec);


        SpecialIndexConfig cfg = new SpecialIndexConfig(
                128L * 1024 * 1024, // max 64MB
                true,              // build async thread
                0,                 // auto topK from budget
                true
        );

        PPXStatHandle handle = PPXStatService.build(spo, ops, cfg);

// You can continue doing other work here...

      //  PPXStat ppx = handle.await();  // wait only when you need it
      //  System.out.println("ppx predicates: " + ppx.predicateCount());


        // Build ppx_stat (sync for simplicity)
        PPXStat ppx = PPXStatBuilder.build(spo, ops);



        // ---------------------------
        // Parse + execute query
        // ---------------------------
        String q =
                "PREFIX rdf:<http://www.w3.org/1999/02/22-rdf-syntax-ns#>" +
                        "PREFIXub:<http://swat.cse.lehigh.edu/onto/univ-bench.owl#>" +
                        "SELECT ?X, ?Y, ?Z WHERE {" +
                        "?X rdf:type ub:GraduateStudent . " +
                        "?Y rdf:type ub:University . " +
                        "?Z rdf:type ub:Department . " +
                        "?X ub:memberOf ?Z . " +
                        "?Z ub:subOrganizationOf ?Y . " +
                        "?X ub:undergraduateDegreeFrom ?Y" +
                        "}";

        long q0 = System.nanoTime();

        QueryParser.ParsedQuery pq = QueryParser.parse(q, dict);
        //pq = QueryPlanner.reorder(pq,dict,System.out);

       // pq = QueryPlannerCostBased.reorder(pq,  spo,  ops,  pso);

       // pq = QueryPlannerFastCost.reorder(pq,  spo,  ops,  pso);


        long qr0 = System.nanoTime();
        // Reorder with ppx_stat
        //pq = QueryPlannerPPX.reorder(pq, ppx, dict, System.out, spo, ops, pso);
        pq = QueryPlannerCostBased.reorderTimed(pq, spo, ops, pso, ppx, predStats ,dict, System.out);
        long qr1 = System.nanoTime();

        System.out.printf("plan time: %.3f s%n", (qr1 - qr0) / 1e9);


        // (Optional sanity check)
      //  System.out.println("First predicate decoded: " + dict.decode(pq.patterns.get(0).p.id));

        QueryExecutor.Result res = QueryExecutor.execute(pq, dict, spo, ops, pso);

        long q1 = System.nanoTime();
        double querySec = (q1 - q0) / 1e9;

        System.out.println("Query rows: " + res.rowCount());
        System.out.printf("Query time: %.3f s%n", querySec);

        // print first 20 answers decoded
        res.printDecoded(20);
    }


    private static void printHeapStats(String label) {
        Runtime rt = Runtime.getRuntime();
        long max  = rt.maxMemory();   // -Xmx (max heap)
        long total = rt.totalMemory(); // currently allocated heap
        long free  = rt.freeMemory();  // free inside allocated heap
        long used  = total - free;

        System.out.printf(
                "[HEAP] %s  used=%.2f MB, total=%.2f MB, max=%.2f MB%n",
                label,
                used / 1024.0 / 1024.0,
                total / 1024.0 / 1024.0,
                max / 1024.0 / 1024.0
        );
    }
}
