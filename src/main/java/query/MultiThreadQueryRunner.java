package query;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import storage.Dictionary;
import storage.Index;
import storage.PPXStat;
import storage.PredStatsStore;
import storage.SFreqPIndex;

public final class MultiThreadQueryRunner {

    private final Dictionary dict;
    private final Index spo, ops, pso;
    private final SFreqPIndex sFreqP;

    // optional planning components
    private final PPXStat ppx;
    private final PredStatsStore predStats;
    private final PlannerMode plannerMode;

    private final int threads;
    private final PrintStream out;

    public enum PlannerMode {
        NONE,
        SIMPLE,   // QueryPlanner.reorder(...)
        COST,     // QueryPlannerCostBased.reorderTimed(...) (your timed planner)
        PPX       // QueryPlannerPPX.reorder(...)
    }

    public MultiThreadQueryRunner(Dictionary dict,
                                  Index spo, Index ops, Index pso,
                                  SFreqPIndex sFreqP,
                                  int threads,
                                  PlannerMode plannerMode,
                                  PPXStat ppx,
                                  PredStatsStore predStats,
                                  PrintStream out) {
        this.dict = dict;
        this.spo = spo;
        this.ops = ops;
        this.pso = pso;
        this.sFreqP = (sFreqP == null) ? SFreqPIndex.EMPTY : sFreqP;
        this.threads = Math.max(1, threads);
        this.plannerMode = plannerMode == null ? PlannerMode.NONE : plannerMode;
        this.ppx = ppx;
        this.predStats = predStats;
        this.out = (out == null) ? System.out : out;
    }

    // -----------------------------
    // Interactive mode
    // -----------------------------
    public void runInteractive() throws IOException {
        out.println("Interactive SPARQL mode.");
        out.println(" - End each query with ';' (semicolon) on any line");
        out.println(" - Type 'exit' to quit");
        out.println();

        BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(8192);

        int qid = 0;
        while (true) {
            out.print("sparql> ");
            String line = br.readLine();
            if (line == null) break;

            String trimmed = line.trim();
            if (sb.length() == 0 && trimmed.equalsIgnoreCase("exit")) break;
            if (sb.length() == 0 && trimmed.isEmpty()) continue;

            sb.append(line).append('\n');

            if (trimmed.endsWith(";")) {
                String q = stripTrailingSemicolon(sb.toString()).trim();
                sb.setLength(0);

                if (!q.isEmpty()) {
                    QueryRunResult r = executeSingleQuery(qid++, q);
                    printSummary(r);
                }
            }
        }

        out.println("Bye.");
    }

    // -----------------------------
    // Batch mode
    // -----------------------------
    public void runBatchFile(Path path) throws IOException, InterruptedException {
        List<String> queries = readQueriesFromFile(path);
        if (queries.isEmpty()) {
            out.println("No queries found in: " + path);
            return;
        }
        runBatch(queries);
    }

    public void runBatch(List<String> queries) throws InterruptedException {
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CompletionService<QueryRunResult> cs = new ExecutorCompletionService<>(pool);

        long allStart = System.nanoTime();

        for (int i = 0; i < queries.size(); i++) {
            final int qid = i;
            final String q = queries.get(i);
            cs.submit(() -> executeSingleQuery(qid, q));
        }

        QueryRunResult[] results = new QueryRunResult[queries.size()];
        for (int i = 0; i < queries.size(); i++) {
            Future<QueryRunResult> f = cs.take();
            try {
                QueryRunResult r = f.get();
                results[r.queryId] = r;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                QueryRunResult r = new QueryRunResult();
                r.queryId = -1;
                r.ok = false;
                r.error = (cause == null) ? e.toString() : cause.toString();
                out.println("Query failed: " + r.error);
            }
        }

        pool.shutdown();

        long allNs = System.nanoTime() - allStart;

        out.println("========================================");
        out.printf(Locale.US, "Batch done: queries=%d threads=%d totalTime=%.3f s%n",
                queries.size(), threads, allNs / 1e9);
        out.println("========================================");

        for (int i = 0; i < results.length; i++) {
            if (results[i] != null) printSummary(results[i]);
        }
    }

    // -----------------------------
    // Execute one query (thread-safe)
    // -----------------------------
    private QueryRunResult executeSingleQuery(int queryId, String query) {
        QueryRunResult r = new QueryRunResult();
        r.queryId = queryId;

        long t0 = System.nanoTime();
        try {
            // Parse
            long p0 = System.nanoTime();
            QueryParser.ParsedQuery pq = QueryParser.parse(query, dict);
            r.parseNs = System.nanoTime() - p0;

            // Plan (optional)
            long plan0 = System.nanoTime();
            pq = applyPlanner(pq);
            r.planNs = System.nanoTime() - plan0;

            // Execute (static call)
            long e0 = System.nanoTime();
            QueryExecutor.Result res = QueryExecutor.execute(pq, dict, spo, ops, pso, sFreqP);
            
            /*Printing results for testing
            if (res.rowCount() > 0) { 
            out.println("Results:");
            res.printDecoded(Integer.MAX_VALUE);
            out.println();
            }*/

            r.execNs = System.nanoTime() - e0;

            r.rows = res.rowCount();
            r.ok = true;

        } catch (Throwable ex) {
            r.ok = false;
            r.error = ex.toString();
        } finally {
            r.totalNs = System.nanoTime() - t0;
        }
        return r;
    }

    private QueryParser.ParsedQuery applyPlanner(QueryParser.ParsedQuery pq) {
        switch (plannerMode) {
            case NONE:
                return pq;

            case SIMPLE:
                return QueryPlanner.reorder(pq);

            case PPX:
                // require ppx
                if (ppx == null) return pq;
                return QueryPlannerPPX.reorder(pq, ppx, dict, null);

            case COST:
                // require predStats for best speed (no per-query stats build)
                // If you want timings printed, pass System.out instead of null.
                if (predStats == null) return pq;
                return QueryPlannerCostBased.reorderTimed(
                        pq, spo, ops, pso, ppx, predStats, dict, null, sFreqP
                );

            default:
                return pq;
        }
    }

    private void printSummary(QueryRunResult r) {
        if (!r.ok) {
            out.println("----------------------------------------");
            out.printf("Query[%d] FAILED: %s%n", r.queryId, r.error);
            out.printf(Locale.US, "time=%.3f ms%n", r.totalNs / 1e6);
            return;
        }

        out.println("----------------------------------------");
        out.printf("Query[%d] OK rows=%d%n", r.queryId, r.rows);
        out.printf(Locale.US, "parse=%.3f ms  plan=%.3f ms  exec=%.3f ms  total=%.3f ms%n",
                r.parseNs / 1e6, r.planNs / 1e6, r.execNs / 1e6, r.totalNs / 1e6);
    }

    // -----------------------------
    // Query file parsing
    // -----------------------------
    public static List<String> readQueriesFromFile(Path path) throws IOException {
        try (Reader rr = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return readQueries(rr);
        }
    }

    /** Queries separated by ';' (multi-line supported). */
    public static List<String> readQueries(Reader reader) throws IOException {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder(8192);

        BufferedReader br = new BufferedReader(reader);
        String line;
        while ((line = br.readLine()) != null) {
            sb.append(line).append('\n');
            if (line.trim().endsWith(";")) {
                String q = stripTrailingSemicolon(sb.toString()).trim();
                sb.setLength(0);
                if (!q.isEmpty()) out.add(q);
            }
        }
        String tail = sb.toString().trim();
        if (!tail.isEmpty()) out.add(tail);

        return out;
    }

    private static String stripTrailingSemicolon(String s) {
        int i = s.length() - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
        if (i >= 0 && s.charAt(i) == ';') return s.substring(0, i);
        return s;
    }

    // -----------------------------
    // Result holder
    // -----------------------------
    public static final class QueryRunResult {
        public int queryId;
        public boolean ok;

        public long parseNs;
        public long planNs;
        public long execNs;
        public long totalNs;

        public int rows;
        public String error;
    }
}
