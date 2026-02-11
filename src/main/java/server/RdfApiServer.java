package server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import query.MultiThreadQueryRunner;
import query.QueryExecutor;
import query.QueryParser;
import query.QueryPlanner;
import query.QueryPlannerCostBased;
import query.QueryPlannerPPX;
import storage.*;
import storage.Dictionary;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Minimal RDF API server:
 *  - OPTIONS *     (CORS preflight)
 *  - GET  /health  (full status)
 *  - POST /load    : { "ntUrl": "http(s)://..." } OR { "ntPath": "/local/path/file.nt" }
 *  - POST /batch   : { "queryFileUrl": "...", "threads": 8, "planner": "none|simple|cost|ppx" }
 *  - POST /query   : { "query": "...", "planner": "...", "silent": true/false, "maxRows": 50 }
 *
 * No external JSON libs: tiny JSON parser for simple inputs.
 *
 * FIXES INCLUDED:
 *  1) Proper CORS preflight handling (OPTIONS) for browser React fetch.
 *  2) /health returns full payload (no duplicate context).
 *  3) /load accepts ntUrl (http/https) OR ntPath (local path), matches your curl.
 */
public final class RdfApiServer {



    // ---- async load state ----
    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();

    private volatile LoadState loadState = new LoadState(); // single shared snapshot

    private static final class LoadState {
        // status: IDLE | LOADING | DONE | ERROR
        volatile String status = "IDLE";
        volatile String source = null;
        volatile long loadId = 0;

        volatile long startedAtMs = 0;
        volatile long lastUpdateMs = 0;

        // progress stats
        volatile long lines = 0;
        volatile long triples = 0;
        volatile long skipped = 0;

        volatile long bytesTotal = 0;
        volatile long bytesProcessed = 0;

        // -1 if unknown
        volatile double percent = -1.0;

        volatile String error = null;

        void resetForStart(long id, String src) {
            status = "LOADING";
            source = src;
            loadId = id;
            startedAtMs = System.currentTimeMillis();
            lastUpdateMs = startedAtMs;

            lines = triples = skipped = 0;
            bytesTotal = bytesProcessed = 0;
            percent = -1.0;
            error = null;
        }
    }




    // ----- dataset state (replaced on /load) -----
    private volatile Dataset dataset = null;
    private volatile IndexMaintenanceManager indexMgr = null;

    // allow many concurrent queries, but exclusive load
    private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();

    public static void main(String[] args) throws Exception {
        int port = 8066;
        if (args.length >= 1) port = Integer.parseInt(args[0]);

        new RdfApiServer().start(port);
    }

    public void start(int port) throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);

        // IMPORTANT: only create /health ONCE (you had it twice)
        http.createContext("/health", this::handleHealth);
        http.createContext("/load", this::handleLoad);
        http.createContext("/batch", this::handleBatch);
        http.createContext("/query", this::handleQuery);

        http.createContext("/loadProgress", this::handleLoadProgress);
        http.createContext("/delete", this::handleDelete);
        http.createContext("/index/status", this::handleIndexStatus);
        http.createContext("/index/rebuild", this::handleIndexRebuild);
        http.createContext("/index/stop", this::handleIndexStop);

        // worker threads for HTTP handling
        http.setExecutor(Executors.newFixedThreadPool(Math.max(4, Runtime.getRuntime().availableProcessors())));
        http.start();

        System.out.println("RDF API listening on http://0.0.0.0:" + port);
        System.out.println("Endpoints: POST /load, POST /batch, POST /query, GET /health (CORS: OPTIONS supported)");
    }

    // =========================
    // Handlers
    // =========================


    private void handleLoadProgress(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use GET"));
            return;
        }

        LoadState ls = this.loadState;

        String json = "{"
                + "\"ok\":true,"
                + "\"status\":" + j(ls.status) + ","
                + "\"loadId\":" + ls.loadId + ","
                + "\"source\":" + (ls.source == null ? "null" : j(ls.source)) + ","
                + "\"startedAtMs\":" + ls.startedAtMs + ","
                + "\"lastUpdateMs\":" + ls.lastUpdateMs + ","
                + "\"lines\":" + ls.lines + ","
                + "\"triples\":" + ls.triples + ","
                + "\"skipped\":" + ls.skipped + ","
                + "\"bytesTotal\":" + ls.bytesTotal + ","
                + "\"bytesProcessed\":" + ls.bytesProcessed + ","
                + "\"percent\":" + fmt(ls.percent) + ","
                + "\"error\":" + (ls.error == null ? "null" : j(ls.error))
                + "}";

        respondJson(ex, 200, json);
    }


    private void handleLoad(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        Map<String, Object> body = readJsonBody(ex);

        String ntUrl = firstNonEmpty(asString(body.get("ntUrl")), asString(body.get("url")));
        String ntPath = firstNonEmpty(asString(body.get("ntPath")), asString(body.get("path")));

        if (isBlank(ntUrl) && isBlank(ntPath)) {
            respondJson(ex, 400, err("Provide either ntUrl (http/https) or ntPath (local path)"));
            return;
        }

        // reject if already loading
        if ("LOADING".equals(loadState.status)) {
            respondJson(ex, 409, err("Load already in progress"));
            return;
        }

        final Path inputNtFile;
        final String sourceLabel;

        // Decide source
        if (!isBlank(ntUrl)) {
            String u = ntUrl.trim();
            if (!(u.startsWith("http://") || u.startsWith("https://"))) {
                respondJson(ex, 400, err("ntUrl must start with http:// or https://"));
                return;
            }
            inputNtFile = downloadHttpToTemp(u, "dataset", ".nt");
            sourceLabel = u;
        } else {
            String p = ntPath.trim();
            inputNtFile = Paths.get(p).toAbsolutePath();
            if (!Files.exists(inputNtFile)) {
                respondJson(ex, 400, err("ntPath not found: " + inputNtFile));
                return;
            }
            sourceLabel = inputNtFile.toString();
        }

        final long loadId = System.currentTimeMillis();
        loadState.resetForStart(loadId, sourceLabel);

        // Start async load (do NOT block request)
        loadExecutor.submit(() -> {
            long t0 = System.nanoTime();

            try {
                // Build fresh dataset OFF the write lock
                Dictionary dict = new Dictionary(1, 1_000_000);

                Index spo = new Index(Index.IndexType.SPO, 300_000);
                Index ops = new Index(Index.IndexType.OPS, 300_000);
                Index pso = new Index(Index.IndexType.PSO, 200_000);

                NtFileLoader.Stats st = NtFileLoader.load(
                        inputNtFile, dict, spo, ops, pso,
                        (s, pct) -> {
                            // update shared loadState (volatile fields)
                            loadState.lines = s.lines;
                            loadState.triples = s.triples;
                            loadState.skipped = s.skipped;
                            loadState.bytesTotal = s.bytesTotal;
                            loadState.bytesProcessed = s.bytesProcessed;
                            loadState.percent = pct;
                            loadState.lastUpdateMs = System.currentTimeMillis();
                        },
                        200_000
                );

                spo.sort();
                ops.sort();
                pso.sort();

                PredStatsStore predStats = PredStatsStore.buildFromPSO(pso, 256);
                PPXStat ppx = null; // optional

                Dataset ds = new Dataset(sourceLabel, inputNtFile, dict, spo, ops, pso, predStats, ppx, st);

                // Swap dataset + manager under write lock (short)
                IndexMaintenanceManager oldMgr = null;
                rw.writeLock().lock();
                try {
                    dataset = ds;

                    oldMgr = indexMgr;
                    indexMgr = new IndexMaintenanceManager(ds.spo, ds.ops, ds.pso, rw);
                } finally {
                    rw.writeLock().unlock();
                }

                // stop old manager outside the lock
                if (oldMgr != null) {
                    try { oldMgr.close(); } catch (Throwable ignore) {}
                }

                // kick background grouped rebuild (auto predicate)
                if (indexMgr != null) {
                    indexMgr.requestRebuild(0);
                }
                loadState.status = "DONE";
                loadState.percent = (loadState.bytesTotal > 0 ? 100.0 : loadState.percent);
                loadState.lastUpdateMs = System.currentTimeMillis();

                double sec = (System.nanoTime() - t0) / 1e9;
                System.out.println("[LOAD] DONE id=" + loadId + " triples=" + st.triples + " time=" + sec + "s");

            } catch (Throwable e) {
                loadState.status = "ERROR";
                loadState.error = e.toString();
                loadState.lastUpdateMs = System.currentTimeMillis();
                System.err.println("[LOAD] ERROR id=" + loadId + " " + e);
            }
        });

        // Immediate response so frontend can poll /loadProgress
        String json = "{"
                + "\"ok\":true,"
                + "\"started\":true,"
                + "\"loadId\":" + loadId + ","
                + "\"source\":" + j(sourceLabel)
                + "}";

        respondJson(ex, 200, json);
    }




    private void handleDelete(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        // If you allow async loading: don't delete while loading (simple + safe)
        if ("LOADING".equals(loadState.status)) {
            respondJson(ex, 409, err("Cannot delete while loading. Wait until load finishes or fails."));
            return;
        }

        Dataset old;
        IndexMaintenanceManager mgr;

        rw.writeLock().lock();
        try {
            old = dataset;
            dataset = null;

            mgr = indexMgr;
            indexMgr = null;

            // reset progress state too
            loadState.status = "IDLE";
            loadState.source = null;
            loadState.error = null;
            loadState.percent = -1.0;
            loadState.lines = 0;
            loadState.triples = 0;
            loadState.skipped = 0;
            loadState.bytesTotal = 0;
            loadState.bytesProcessed = 0;
            loadState.lastUpdateMs = System.currentTimeMillis();

        } finally {
            rw.writeLock().unlock();
        }

        if (mgr != null) {
            try { mgr.close(); } catch (Throwable ignore) {}
        }

        // attempt to delete temp dataset file if it was downloaded
        boolean deletedTemp = false;
        if (old != null && old.tmpNtPath != null) {
            try {
                Path p = old.tmpNtPath;
                if (p.toString().contains("rdf_api_dataset_") || p.getFileName().toString().contains("dataset")) {
                    deletedTemp = Files.deleteIfExists(p);
                }
            } catch (Throwable ignore) {}
        }


            System.gc();

        String json = "{"
                + "\"ok\":true,"
                + "\"deleted\":true,"
                + "\"hadDataset\":" + (old != null) + ","
                + "\"deletedTempFile\":" + deletedTemp
                + "}";

        respondJson(ex, 200, json);
    }


    private void handleIndexStatus(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use GET"));
            return;
        }

        Dataset ds = this.dataset; // volatile
        IndexMaintenanceManager mgr = this.indexMgr;

        if (ds == null || mgr == null) {
            String json = "{"
                    + "\"ok\":true,"
                    + "\"datasetLoaded\":" + (ds != null) + ","
                    + "\"manager\":" + (mgr != null) + ","
                    + "\"status\":null,"
                    + "\"snapshot\":null"
                    + "}";
            respondJson(ex, 200, json);
            return;
        }

        IndexMaintenanceManager.Status st = mgr.getStatus();
        IndexMaintenanceManager.Snapshot snap = mgr.getSnapshot();

        String json = "{"
                + "\"ok\":true,"
                + "\"datasetLoaded\":true,"
                + "\"status\":{"
                +   "\"state\":" + j(st.state) + ","
                +   "\"phase\":" + j(st.phase) + ","
                +   "\"pending\":" + st.pending + ","
                +   "\"requestedPred\":" + st.requestedPred + ","
                +   "\"activePred\":" + st.activePred + ","
                +   "\"startedAtMs\":" + st.startedAtMs + ","
                +   "\"finishedAtMs\":" + st.finishedAtMs + ","
                +   "\"error\":" + (st.error == null ? "null" : j(st.error))
                + "},"
                + "\"snapshot\":{"
                +   "\"freqPredId\":" + snap.freqPredId + ","
                +   "\"freqPredStr\":" + (snap.freqPredId == 0 ? "null" : j(ds.dict.decode(snap.freqPredId))) + ","
                +   "\"maxNode\":" + snap.maxNode + ","
                +   "\"hasSfreqP\":" + (snap.sFreqP != null && snap.sFreqP != SFreqPIndex.EMPTY)
                + "}"
                + "}";

        respondJson(ex, 200, json);
    }

    private void handleIndexRebuild(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        Dataset ds = this.dataset; // volatile
        IndexMaintenanceManager mgr = this.indexMgr;

        if (ds == null || mgr == null) {
            respondJson(ex, 400, err("Dataset not loaded (or manager not initialized). Call POST /load first."));
            return;
        }

        Map<String, Object> body = readJsonBody(ex);

        int predId = asInt(body.get("predicateId"), 0);
        String predStr = asString(body.get("predicate"));

        if (predId <= 0 && predStr != null && !predStr.trim().isEmpty()) {
            int id = ds.dict.tryEncode(predStr.trim());
            if (id < 0) {
                respondJson(ex, 400, err("Unknown predicate (not in dictionary): " + predStr));
                return;
            }
            predId = id;
        }

        // predId==0 => auto
        mgr.requestRebuild(predId);

        String json = "{"
                + "\"ok\":true,"
                + "\"requested\":true,"
                + "\"predicateId\":" + predId + ","
                + "\"predicate\":" + (predId == 0 ? "null" : j(ds.dict.decode(predId)))
                + "}";

        respondJson(ex, 200, json);
    }

    private void handleIndexStop(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        IndexMaintenanceManager mgr;

        rw.writeLock().lock();
        try {
            mgr = indexMgr;
            indexMgr = null;
        } finally {
            rw.writeLock().unlock();
        }

        if (mgr != null) {
            try { mgr.close(); } catch (Throwable ignore) {}
        }

        respondJson(ex, 200, "{\"ok\":true,\"stopped\":true}");
    }


    private void handleHealth(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use GET"));
            return;
        }

        Dataset ds = this.dataset; // volatile read
        IndexMaintenanceManager mgr = this.indexMgr;

        Runtime rt = Runtime.getRuntime();
        long free = rt.freeMemory();
        long total = rt.totalMemory();
        long max = rt.maxMemory();
        long used = total - free;

        long upMs = ManagementFactory.getRuntimeMXBean().getUptime();

        IndexMaintenanceManager.Status st = (mgr == null ? null : mgr.getStatus());
        IndexMaintenanceManager.Snapshot snap = (mgr == null ? null : mgr.getSnapshot());

        String json = "{"
                + "\"ok\":true,"
                + "\"status\":\"UP\","
                + "\"uptimeMs\":" + upMs + ","
                + "\"timeUtc\":" + j(new java.util.Date().toString()) + ","
                + "\"javaVersion\":" + j(System.getProperty("java.version")) + ","
                + "\"heap\":{"
                +   "\"usedBytes\":" + used + ","
                +   "\"freeBytes\":" + free + ","
                +   "\"totalBytes\":" + total + ","
                +   "\"maxBytes\":" + max
                + "},"
                + "\"dataset\":{"
                +   "\"loaded\":" + (ds != null) + ","
                +   "\"ntUrl\":" + (ds == null ? "null" : j(ds.ntUrl)) + ","
                +   "\"triples\":" + (ds == null ? 0 : ds.loadStats.triples) + ","
                +   "\"lines\":" + (ds == null ? 0 : ds.loadStats.lines) + ","
                +   "\"skipped\":" + (ds == null ? 0 : ds.loadStats.skipped) + ","
                +   "\"dictionarySize\":" + (ds == null ? 0 : ds.dict.size())
                + "},"
                + "\"indexManager\":{"
                +   "\"enabled\":" + (mgr != null) + ","
                +   "\"state\":" + (st == null ? "null" : j(st.state)) + ","
                +   "\"phase\":" + (st == null ? "null" : j(st.phase)) + ","
                +   "\"pending\":" + (st == null ? "false" : st.pending) + ","
                +   "\"activePred\":" + (st == null ? 0 : st.activePred) + ","
                +   "\"activePredStr\":" + ((ds == null || snap == null || snap.freqPredId == 0) ? "null" : j(ds.dict.decode(snap.freqPredId))) + ","
                +   "\"error\":" + (st == null || st.error == null ? "null" : j(st.error))
                + "}"
                + "}";

        respondJson(ex, 200, json);
    }

    private void handleBatch(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        Dataset ds = dataset;
        if (ds == null) {
            respondJson(ex, 400, err("Dataset not loaded. Call POST /load first."));
            return;
        }

        Map<String, Object> body = readJsonBody(ex);
        String queryFileUrl = asString(body.get("queryFileUrl"));
        if (queryFileUrl == null || queryFileUrl.isEmpty()) {
            respondJson(ex, 400, err("Missing queryFileUrl"));
            return;
        }

        int threads = asInt(body.get("threads"), Math.max(1, Runtime.getRuntime().availableProcessors()));
        String planner = asString(body.get("planner"));
        PlannerMode mode = PlannerMode.from(planner);

        long t0 = System.nanoTime();
        rw.readLock().lock();
        try {
            Path qtmp = downloadToTemp(queryFileUrl, "queries", ".txt");
            List<String> queries = MultiThreadQueryRunner.readQueriesFromFile(qtmp);

            if (queries.isEmpty()) {
                respondJson(ex, 200, "{"
                        + "\"ok\":true,"
                        + "\"queryFileUrl\":" + j(queryFileUrl) + ","
                        + "\"queries\":0,"
                        + "\"threads\":" + threads + ","
                        + "\"planner\":" + j(mode.name().toLowerCase()) + ","
                        + "\"totalSeconds\":0"
                        + "}");
                return;
            }

            BatchStats stats = executeBatch(ds, queries, threads, mode);
            double sec = (System.nanoTime() - t0) / 1e9;

            StringBuilder sb = new StringBuilder(4096);
            sb.append("{\"ok\":true,");
            sb.append("\"queryFileUrl\":").append(j(queryFileUrl)).append(',');
            sb.append("\"queries\":").append(queries.size()).append(',');
            sb.append("\"threads\":").append(threads).append(',');
            sb.append("\"planner\":").append(j(mode.name().toLowerCase())).append(',');
            sb.append("\"success\":").append(stats.success).append(',');
            sb.append("\"failed\":").append(stats.failed).append(',');
            sb.append("\"totalRows\":").append(stats.totalRows).append(',');
            sb.append("\"totalSeconds\":").append(fmt(sec)).append(',');
            sb.append("\"sumParseMs\":").append(fmt(stats.sumParseNs / 1e6)).append(',');
            sb.append("\"sumPlanMs\":").append(fmt(stats.sumPlanNs / 1e6)).append(',');
            sb.append("\"sumExecMs\":").append(fmt(stats.sumExecNs / 1e6));
            sb.append("}");

            respondJson(ex, 200, sb.toString());

        } catch (Throwable e) {
            respondJson(ex, 500, err(e.toString()));
        } finally {
            rw.readLock().unlock();
        }
    }

    private void handleQuery(HttpExchange ex) throws IOException {
        if (handleOptions(ex)) return;

        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respondJson(ex, 405, err("Use POST"));
            return;
        }

        Dataset ds = dataset;
        if (ds == null) {
            respondJson(ex, 400, err("Dataset not loaded. Call POST /load first."));
            return;
        }

        Map<String, Object> body = readJsonBody(ex);

        String query = asString(body.get("query"));
        if (query == null || query.trim().isEmpty()) {
            respondJson(ex, 400, err("Missing query"));
            return;
        }

        boolean silent = asBool(body.get("silent"), true);
        int maxRows = asInt(body.get("maxRows"), 50);
        if (maxRows < 0) maxRows = 0;
        if (maxRows > 500) maxRows = 500;

        PlannerMode mode = PlannerMode.from(asString(body.get("planner")));

        long t0 = System.nanoTime();
        rw.readLock().lock();
        try {
            long p0 = System.nanoTime();
            QueryParser.ParsedQuery pq = QueryParser.parse(query, ds.dict);
            long parseNs = System.nanoTime() - p0;

            long plan0 = System.nanoTime();
            pq = applyPlanner(ds, pq, mode);
            long planNs = System.nanoTime() - plan0;

            long e0 = System.nanoTime();
            QueryExecutor.Result res = QueryExecutor.execute(pq, ds.dict, ds.spo, ds.ops, ds.pso);
            long execNs = System.nanoTime() - e0;

            int rows = res.rowCount();
            long totalNs = System.nanoTime() - t0;

            StringBuilder sb = new StringBuilder(8192);
            sb.append("{\"ok\":true,");
            sb.append("\"planner\":").append(j(mode.name().toLowerCase())).append(',');
            sb.append("\"parseMs\":").append(fmt(parseNs / 1e6)).append(',');
            sb.append("\"planMs\":").append(fmt(planNs / 1e6)).append(',');
            sb.append("\"execMs\":").append(fmt(execNs / 1e6)).append(',');
            sb.append("\"totalMs\":").append(fmt(totalNs / 1e6)).append(',');
            sb.append("\"rows\":").append(rows);

            if (!silent) {
                sb.append(",\"result\":");
                sb.append(resultToJson(res, maxRows));
            }
            sb.append("}");

            respondJson(ex, 200, sb.toString());

        } catch (Throwable e) {
            respondJson(ex, 500, err(e.toString()));
        } finally {
            rw.readLock().unlock();
        }
    }

    // =========================
    // CORS / OPTIONS
    // =========================

    private static boolean handleOptions(HttpExchange ex) throws IOException {
        if (!"OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) return false;
        respondNoBody(ex, 204);
        return true;
    }

    private static void respondNoBody(HttpExchange ex, int code) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "POST, GET, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");
        ex.sendResponseHeaders(code, -1); // no body
        ex.close();
    }

    // =========================
    // Planning
    // =========================

    private enum PlannerMode {
        NONE, SIMPLE, COST, PPX;

        static PlannerMode from(String s) {
            if (s == null) return NONE;
            String x = s.trim().toLowerCase();
            if (x.isEmpty()) return NONE;
            if (x.equals("none")) return NONE;
            if (x.equals("simple")) return SIMPLE;
            if (x.equals("cost")) return COST;
            if (x.equals("ppx")) return PPX;
            return NONE;
        }
    }

    private static QueryParser.ParsedQuery applyPlanner(Dataset ds, QueryParser.ParsedQuery pq, PlannerMode mode) {
        switch (mode) {
            case SIMPLE:
                return QueryPlanner.reorder(pq);
            case COST:
                if (ds.predStats == null) return pq;
                return QueryPlannerCostBased.reorderTimed(
                        pq, ds.spo, ds.ops, ds.pso, ds.ppx, ds.predStats, ds.dict, null
                );
            case PPX:
                if (ds.ppx == null) return pq;
                return QueryPlannerPPX.reorder(pq, ds.ppx, ds.dict, null);
            case NONE:
            default:
                return pq;
        }
    }

    // =========================
    // Batch execution
    // =========================

    private BatchStats executeBatch(Dataset ds, List<String> queries, int threads, PlannerMode mode)
            throws InterruptedException {

        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
        CompletionService<OneQueryStat> cs = new ExecutorCompletionService<>(pool);

        for (int i = 0; i < queries.size(); i++) {
            final int qid = i;
            final String q = queries.get(i);
            cs.submit(() -> runOne(ds, qid, q, mode));
        }

        BatchStats st = new BatchStats();
        for (int i = 0; i < queries.size(); i++) {
            try {
                OneQueryStat r = cs.take().get();
                if (r.ok) {
                    st.success++;
                    st.totalRows += r.rows;
                    st.sumParseNs += r.parseNs;
                    st.sumPlanNs += r.planNs;
                    st.sumExecNs += r.execNs;
                } else {
                    st.failed++;
                }
            } catch (ExecutionException e) {
                st.failed++;
            }
        }

        pool.shutdown();
        return st;
    }

    private static OneQueryStat runOne(Dataset ds, int qid, String query, PlannerMode mode) {
        OneQueryStat s = new OneQueryStat();
        s.qid = qid;
        try {
            long p0 = System.nanoTime();
            QueryParser.ParsedQuery pq = QueryParser.parse(query, ds.dict);
            s.parseNs = System.nanoTime() - p0;

            long plan0 = System.nanoTime();
            pq = applyPlanner(ds, pq, mode);
            s.planNs = System.nanoTime() - plan0;

            long e0 = System.nanoTime();
            QueryExecutor.Result res = QueryExecutor.execute(pq, ds.dict, ds.spo, ds.ops, ds.pso);
            s.execNs = System.nanoTime() - e0;

            s.rows = res.rowCount();
            s.ok = true;
        } catch (Throwable t) {
            s.ok = false;
            s.err = t.toString();
        }
        return s;
    }

    private static final class OneQueryStat {
        int qid;
        boolean ok;
        int rows;
        long parseNs, planNs, execNs;
        String err;
    }

    private static final class BatchStats {
        int success;
        int failed;
        long totalRows;
        long sumParseNs, sumPlanNs, sumExecNs;
    }

    // =========================
    // Dataset holder
    // =========================

    private static final class Dataset {
        final String ntUrl;
        final Path tmpNtPath;

        final Dictionary dict;
        final Index spo, ops, pso;

        final PredStatsStore predStats;
        final PPXStat ppx;

        final NtFileLoader.Stats loadStats;

        Dataset(String ntUrl,
                Path tmpNtPath,
                Dictionary dict,
                Index spo,
                Index ops,
                Index pso,
                PredStatsStore predStats,
                PPXStat ppx,
                NtFileLoader.Stats loadStats) {
            this.ntUrl = ntUrl;
            this.tmpNtPath = tmpNtPath;
            this.dict = dict;
            this.spo = spo;
            this.ops = ops;
            this.pso = pso;
            this.predStats = predStats;
            this.ppx = ppx;
            this.loadStats = loadStats;
        }
    }

    // =========================
    // Result JSON (decoded)
    // =========================

    private static String resultToJson(QueryExecutor.Result res, int maxRows) {
        int rows = Math.min(maxRows, res.bindings.rowCount);
        int[] sel = res.selectVarIds;

        StringBuilder sb = new StringBuilder(8192);
        sb.append("{\"vars\":[");
        for (int i = 0; i < sel.length; i++) {
            int varId = sel[i];
            String varName = res.query.idToVar.get(varId);
            if (i > 0) sb.append(',');
            sb.append(j(varName));
        }
        sb.append("],\"rows\":[");

        for (int r = 0; r < rows; r++) {
            if (r > 0) sb.append(',');
            int off = r * res.bindings.cols;
            sb.append('[');
            for (int c = 0; c < sel.length; c++) {
                if (c > 0) sb.append(',');
                int varId = sel[c];
                int val = res.bindings.data[off + varId];
                if (val == 0) sb.append("null");
                else sb.append(j(res.dict.decode(val)));
            }
            sb.append(']');
        }

        sb.append("]}");
        return sb.toString();
    }

    // =========================
    // Minimal JSON + IO helpers
    // =========================

    private static Map<String, Object> readJsonBody(HttpExchange ex) throws IOException {
        byte[] body = readAllBytes(ex.getRequestBody());
        String s = new String(body, StandardCharsets.UTF_8).trim();
        if (s.isEmpty()) return Collections.emptyMap();
        return MiniJson.parseObject(s);
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bout = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) bout.write(buf, 0, n);
        return bout.toByteArray();
    }

    private static void respondJson(HttpExchange ex, int code, String json) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "POST, GET, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");

        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static String err(String msg) {
        return "{\"ok\":false,\"error\":" + j(msg) + "}";
    }

    private static String j(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 32) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String fmt(double x) {
        return String.format(Locale.US, "%.3f", x);
    }

    private static String asString(Object o) {
        return (o == null) ? null : String.valueOf(o);
    }

    private static int asInt(Object o, int def) {
        if (o == null) return def;
        if (o instanceof Number) return ((Number) o).intValue();
        try { return Integer.parseInt(o.toString().trim()); } catch (Exception e) { return def; }
    }

    private static boolean asBool(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean) return (Boolean) o;
        String s = o.toString().trim().toLowerCase();
        if (s.equals("true") || s.equals("1") || s.equals("yes")) return true;
        if (s.equals("false") || s.equals("0") || s.equals("no")) return false;
        return def;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String firstNonEmpty(String... xs) {
        for (String x : xs) if (!isBlank(x)) return x;
        return null;
    }

    private static Path downloadHttpToTemp(String url, String prefix, String suffix) throws IOException {
        Path tmp = Files.createTempFile(prefix + "-", suffix);
        tmp.toFile().deleteOnExit();
        try (InputStream in = new URL(url).openStream()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        return tmp;
    }

    private static Path downloadToTemp(String url, String prefix, String suffix) throws IOException {
        URI uri = URI.create(url);
        if (uri.getScheme() == null) {
            Path p = Paths.get(url);
            if (!Files.exists(p)) throw new FileNotFoundException("No such file: " + p);
            return p.toAbsolutePath();
        }
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Paths.get(uri).toAbsolutePath();
        }
        Path tmp = Files.createTempFile(prefix + "-", suffix);
        tmp.toFile().deleteOnExit();
        try (InputStream in = new URL(url).openStream()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        return tmp;
    }

    // =========================
    // Tiny JSON parser
    // =========================

    private static final class MiniJson {

        static Map<String, Object> parseObject(String s) {
            Tokenizer t = new Tokenizer(s);
            t.skipWs();
            t.expect('{');
            Map<String, Object> m = new HashMap<>();
            t.skipWs();
            if (t.peek() == '}') { t.next(); return m; }

            while (true) {
                t.skipWs();
                String key = t.readString();
                t.skipWs();
                t.expect(':');
                t.skipWs();
                Object val = t.readValue();
                m.put(key, val);
                t.skipWs();
                char c = t.next();
                if (c == '}') break;
                if (c != ',') throw new IllegalArgumentException("Expected ',' or '}'");
            }
            return m;
        }

        private static final class Tokenizer {
            final String s;
            int i;

            Tokenizer(String s) { this.s = s; }

            void skipWs() {
                while (i < s.length()) {
                    char c = s.charAt(i);
                    if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++;
                    else break;
                }
            }

            char peek() {
                if (i >= s.length()) return 0;
                return s.charAt(i);
            }

            char next() {
                if (i >= s.length()) throw new IllegalArgumentException("Unexpected end of JSON");
                return s.charAt(i++);
            }

            void expect(char c) {
                char x = next();
                if (x != c) throw new IllegalArgumentException("Expected '" + c + "', got '" + x + "'");
            }

            String readString() {
                expect('"');
                StringBuilder sb = new StringBuilder();
                while (true) {
                    char c = next();
                    if (c == '"') break;
                    if (c == '\\') {
                        char e = next();
                        switch (e) {
                            case '"': sb.append('"'); break;
                            case '\\': sb.append('\\'); break;
                            case 'n': sb.append('\n'); break;
                            case 'r': sb.append('\r'); break;
                            case 't': sb.append('\t'); break;
                            case 'u':
                                int cp = Integer.parseInt(s.substring(i, i + 4), 16);
                                i += 4;
                                sb.append((char) cp);
                                break;
                            default:
                                throw new IllegalArgumentException("Bad escape: \\" + e);
                        }
                    } else sb.append(c);
                }
                return sb.toString();
            }

            Object readValue() {
                char c = peek();
                if (c == '"') return readString();
                if (c == 't') { readLiteral("true"); return Boolean.TRUE; }
                if (c == 'f') { readLiteral("false"); return Boolean.FALSE; }
                if (c == 'n') { readLiteral("null"); return null; }
                if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
                throw new IllegalArgumentException("Unexpected value at pos " + i);
            }

            void readLiteral(String lit) {
                if (!s.startsWith(lit, i)) throw new IllegalArgumentException("Expected " + lit);
                i += lit.length();
            }

            Number readNumber() {
                int start = i;
                if (peek() == '-') i++;
                while (peek() >= '0' && peek() <= '9') i++;
                if (peek() == '.') {
                    i++;
                    while (peek() >= '0' && peek() <= '9') i++;
                    return Double.parseDouble(s.substring(start, i));
                }
                return Long.parseLong(s.substring(start, i));
            }
        }
    }
}
