package storage;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Loads N-Triples (.nt) into:
 * - Dictionary (String <-> int)
 * - 3 Indexes (SPO, OPS, PSO)
 *
 * Progress:
 * - optional ProgressListener called every reportEveryLines (default 200_000)
 *
 * Thread-safety: not thread-safe.
 */
public final class NtFileLoader {

    private NtFileLoader() {}

    public static final class Stats {
        public long lines;
        public long triples;
        public long skipped;

        // progress meta
        public long bytesTotal;     // 0 if unknown
        public long bytesProcessed; // estimated
        public long elapsedNanos;
    }

    /** Callback for progress updates. Keep it FAST (no heavy work). */
    public interface ProgressListener {
        /**
         * Called periodically during load.
         * @param stats snapshot (mutable object, do not retain)
         * @param percent -1 if unknown
         */
        void onProgress(Stats stats, double percent);
    }

    // Old API preserved
    public static Stats load(Path ntFile, Dictionary dict, Index spo, Index ops, Index pso) throws IOException {
        return load(ntFile, dict, spo, ops, pso, null, 0);
    }

    /**
     * Load .nt file and fill dictionary + indexes with optional progress reporting.
     *
     * @param listener optional progress callback
     * @param reportEveryLines number of lines between callbacks (0 => default 200_000)
     */
    public static Stats load(Path ntFile,
                             Dictionary dict,
                             Index spo,
                             Index ops,
                             Index pso,
                             ProgressListener listener,
                             long reportEveryLines) throws IOException {

        if (ntFile == null) throw new IllegalArgumentException("ntFile is null");
        if (dict == null) throw new IllegalArgumentException("dict is null");
        if (spo == null || ops == null || pso == null) throw new IllegalArgumentException("indexes must not be null");

        if (spo.type() != Index.IndexType.SPO) throw new IllegalArgumentException("spo index type must be SPO");
        if (ops.type() != Index.IndexType.OPS) throw new IllegalArgumentException("ops index type must be OPS");
        if (pso.type() != Index.IndexType.PSO) throw new IllegalArgumentException("pso index type must be PSO");

        if (reportEveryLines <= 0) reportEveryLines = 200_000;

        Stats stats = new Stats();

        // known total bytes (for %)
        try {
            stats.bytesTotal = Files.size(ntFile);
        } catch (Exception ignore) {
            stats.bytesTotal = 0;
        }

        final long start = System.nanoTime();
        long lastReportAt = 0;

        try (BufferedReader br = Files.newBufferedReader(ntFile, StandardCharsets.UTF_8)) {
            String line;
            long lineNo = 0;

            while ((line = br.readLine()) != null) {
                lineNo++;
                stats.lines++;

                // approximate bytes read (UTF-8). Most .nt is ASCII -> close enough.
                stats.bytesProcessed += (line.length() + 1L);

                int len = line.length();
                int i = skipWs(line, 0, len);

                // empty / comment
                if (i >= len || line.charAt(i) == '#') {
                    stats.skipped++;
                    maybeReport(listener, stats, start, lineNo, reportEveryLines);
                    continue;
                }

                try {
                    // subject
                    TermParse sTerm = parseTerm(line, i, len);
                    i = skipWs(line, sTerm.next, len);

                    // predicate
                    TermParse pTerm = parseTerm(line, i, len);
                    i = skipWs(line, pTerm.next, len);

                    // object
                    TermParse oTerm = parseTerm(line, i, len);
                    i = skipWs(line, oTerm.next, len);

                    // expect '.' (allow whitespace before)
                    if (i >= len || line.charAt(i) != '.') {
                        throw new IllegalArgumentException("Expected '.' at end of triple");
                    }

                    // encode and add
                    int s = dict.encode(sTerm.token);
                    int p = dict.encode(pTerm.token);
                    int o = dict.encode(oTerm.token);

                    spo.add(s, p, o);
                    ops.add(s, p, o);
                    pso.add(s, p, o);

                    stats.triples++;

                } catch (RuntimeException ex) {
                    String snippet = (line.length() > 240) ? line.substring(0, 240) + "..." : line;
                    throw new IOException("Parse error at line " + lineNo + ": " + ex.getMessage() + "\n" + snippet, ex);
                }

                // progress callback
                if (listener != null && (lineNo - lastReportAt) >= reportEveryLines) {
                    lastReportAt = lineNo;
                    stats.elapsedNanos = System.nanoTime() - start;

                    double percent = -1.0;
                    if (stats.bytesTotal > 0) {
                        percent = Math.min(100.0, (stats.bytesProcessed * 100.0) / stats.bytesTotal);
                    }
                    listener.onProgress(stats, percent);
                }
            }
        }

        // final callback
        stats.elapsedNanos = System.nanoTime() - start;
        if (listener != null) {
            double percent = (stats.bytesTotal > 0) ? 100.0 : -1.0;
            listener.onProgress(stats, percent);
        }

        return stats;
    }

    private static void maybeReport(ProgressListener listener,
                                    Stats stats,
                                    long startNanos,
                                    long lineNo,
                                    long reportEveryLines) {
        if (listener == null) return;
        if ((lineNo % reportEveryLines) != 0) return;

        stats.elapsedNanos = System.nanoTime() - startNanos;

        double percent = -1.0;
        if (stats.bytesTotal > 0) {
            percent = Math.min(100.0, (stats.bytesProcessed * 100.0) / stats.bytesTotal);
        }
        listener.onProgress(stats, percent);
    }

    // -------------------------
    // Parsing helpers
    // -------------------------

    private static int skipWs(String s, int i, int n) {
        while (i < n) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r') return i;
            i++;
        }
        return i;
    }

    private static final class TermParse {
        final String token;
        final int next;
        TermParse(String token, int next) {
            this.token = token;
            this.next = next;
        }
    }

    private static TermParse parseTerm(String line, int i, int n) {
        if (i >= n) throw new IllegalArgumentException("Unexpected end of line while parsing term");

        char c = line.charAt(i);

        if (c == '<') {
            int j = i + 1;
            while (j < n && line.charAt(j) != '>') j++;
            if (j >= n) throw new IllegalArgumentException("Unterminated IRI <...>");
            String tok = line.substring(i, j + 1);
            return new TermParse(tok, j + 1);
        }

        if (c == '_' && i + 1 < n && line.charAt(i + 1) == ':') {
            int j = i + 2;
            while (j < n) {
                char ch = line.charAt(j);
                if (ch == ' ' || ch == '\t' || ch == '\r') break;
                j++;
            }
            String tok = line.substring(i, j);
            return new TermParse(tok, j);
        }

        if (c == '"') {
            int j = i + 1;
            boolean escaped = false;

            while (j < n) {
                char ch = line.charAt(j);
                if (escaped) {
                    escaped = false;
                    j++;
                    continue;
                }
                if (ch == '\\') {
                    escaped = true;
                    j++;
                    continue;
                }
                if (ch == '"') {
                    j++;
                    break;
                }
                j++;
            }
            if (j > n) throw new IllegalArgumentException("Unterminated literal \"...\"");

            int k = j;

            if (k < n && line.charAt(k) == '@') {
                k++;
                while (k < n) {
                    char ch = line.charAt(k);
                    if (ch == ' ' || ch == '\t' || ch == '\r') break;
                    k++;
                }
                String tok = line.substring(i, k);
                return new TermParse(tok, k);
            }

            if (k + 1 < n && line.charAt(k) == '^' && line.charAt(k + 1) == '^') {
                k += 2;
                k = skipWs(line, k, n);
                if (k >= n || line.charAt(k) != '<') throw new IllegalArgumentException("Expected datatype IRI after ^^");
                k++;
                while (k < n && line.charAt(k) != '>') k++;
                if (k >= n) throw new IllegalArgumentException("Unterminated datatype IRI <...>");
                k++;

                String tok = line.substring(i, k);
                return new TermParse(tok, k);
            }

            String tok = line.substring(i, j);
            return new TermParse(tok, j);
        }

        throw new IllegalArgumentException("Unknown term start '" + c + "'");
    }
}
