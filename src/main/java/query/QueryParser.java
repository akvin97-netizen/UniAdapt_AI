package query;

import java.util.*;
import storage.Dictionary;

/**
 * SPARQL subset parser that compiles constants into int IDs using YOUR Dictionary.
 *
 * Supports:
 *  PREFIX p:<iri> ... (even glued like "...#>PREFIXub:<...>")
 *  SELECT ?X, ?Y ... WHERE { triple . triple . ... }
 *
 * Constants (IRI/literal/bnode) => dict.encode(token) -> int
 * Variables => mapped to small varIds (0..n-1)
 *
 * Output patterns contain only:
 *  - VAR(varId)
 *  - CONST(dictId)
 */
public final class QueryParser {

    private QueryParser() {}

    public static ParsedQuery parse(String sparql, Dictionary dict) {
        if (sparql == null) throw new NullPointerException("sparql is null");
        if (dict == null) throw new NullPointerException("dict is null");

        String q = stripWrapperQuotesAndSemicolon(sparql);
        Cursor c = new Cursor(q);

        // prefix -> "<baseIRI...>" (kept with < >)
        Map<String, String> prefixes = new HashMap<>(16);

        // PREFIX*
        while (c.peekKeyword("PREFIX")) {
            c.consumeKeyword("PREFIX");
            c.skipWs();

            String prefix = c.readUntil(':'); // e.g. rdf or ub
            c.expect(':');
            c.skipWs();

            String iriBase = c.readIriRef(); // <http://...#>
            prefixes.put(prefix, iriBase);

            c.skipWs();
        }

        // Practical default for rdf:
        prefixes.putIfAbsent("rdf", "<http://www.w3.org/1999/02/22-rdf-syntax-ns#>");

        // SELECT
        c.consumeKeyword("SELECT");
        c.skipWs();

        HashMap<String, Integer> varToId = new HashMap<>(16);
        ArrayList<String> idToVar = new ArrayList<>(16);
        ArrayList<Integer> selectVarIds = new ArrayList<>(8);

        while (!c.peekKeyword("WHERE")) {
            c.skipWs();
            if (c.eof()) throw c.err("Unexpected end while reading SELECT variables");

            if (c.peekChar() == ',') { c.pos++; continue; }

            String tok = c.readToken();
            if (tok.isEmpty()) throw c.err("Expected variable in SELECT");

            if (tok.equals("*")) {
                // Optional: SELECT *
                return parseSelectAll(c, dict, prefixes, varToId, idToVar);
            }

            if (tok.charAt(0) != '?') throw c.err("SELECT expects variables like ?X but got: " + tok);
            selectVarIds.add(getVarId(tok, varToId, idToVar));

            c.skipWs();
            if (c.peekChar() == ',') c.pos++; // optional comma
        }

        // WHERE { ... }
        c.consumeKeyword("WHERE");
        c.skipWs();
        c.expect('{');
        c.skipWs();

        ArrayList<TriplePattern> patterns = new ArrayList<>(32);

        while (true) {
            c.skipWs();
            if (c.peekChar() == '}') { c.pos++; break; }
            if (c.eof()) throw c.err("Unexpected end inside WHERE { ... }");

            Term s = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();
            Term p = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();
            Term o = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();

            if (c.peekChar() == '.') c.pos++; // optional dot

            patterns.add(new TriplePattern(s, p, o));
            c.skipWs();
        }

        int[] sel = toIntArray(selectVarIds);

        return new ParsedQuery(
                Collections.unmodifiableMap(prefixes),
                Collections.unmodifiableMap(varToId),
                Collections.unmodifiableList(idToVar),
                sel,
                false,
                Collections.unmodifiableList(patterns)
        );
    }

    private static ParsedQuery parseSelectAll(
            Cursor c,
            Dictionary dict,
            Map<String, String> prefixes,
            HashMap<String, Integer> varToId,
            ArrayList<String> idToVar
    ) {
        c.skipWs();
        while (!c.peekKeyword("WHERE")) {
            if (c.eof()) throw c.err("Unexpected end after SELECT *");
            c.pos++;
            c.skipWs();
        }

        c.consumeKeyword("WHERE");
        c.skipWs();
        c.expect('{');
        c.skipWs();

        ArrayList<TriplePattern> patterns = new ArrayList<>(32);

        while (true) {
            c.skipWs();
            if (c.peekChar() == '}') { c.pos++; break; }
            if (c.eof()) throw c.err("Unexpected end inside WHERE { ... }");

            Term s = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();
            Term p = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();
            Term o = readTermCompiled(c, prefixes, dict, varToId, idToVar);
            c.skipWs();

            if (c.peekChar() == '.') c.pos++;

            patterns.add(new TriplePattern(s, p, o));
            c.skipWs();
        }

        return new ParsedQuery(
                Collections.unmodifiableMap(prefixes),
                Collections.unmodifiableMap(varToId),
                Collections.unmodifiableList(idToVar),
                new int[0],
                true,
                Collections.unmodifiableList(patterns)
        );
    }

    // -----------------------------
    // Output structures (compiled)
    // -----------------------------
    public static final class ParsedQuery {
        public final Map<String, String> prefixes;   // prefix -> "<baseIRI>"
        public final Map<String, Integer> varToId;   // "?X" -> 0
        public final List<String> idToVar;           // 0 -> "?X"
        public final int[] selectVarIds;             // varIds in SELECT order (empty if selectAll=true)
        public final boolean selectAll;
        public final List<TriplePattern> patterns;

        public ParsedQuery(Map<String, String> prefixes,
                           Map<String, Integer> varToId,
                           List<String> idToVar,
                           int[] selectVarIds,
                           boolean selectAll,
                           List<TriplePattern> patterns) {
            this.prefixes = prefixes;
            this.varToId = varToId;
            this.idToVar = idToVar;
            this.selectVarIds = selectVarIds;
            this.selectAll = selectAll;
            this.patterns = patterns;
        }
    }

    public static final class TriplePattern {
        public final Term s, p, o;
        public TriplePattern(Term s, Term p, Term o) { this.s = s; this.p = p; this.o = o; }
    }

    /** Term is either VAR(varId) or CONST(dictId). */
    public static final class Term {
        public final boolean isVar;
        public final int id; // if isVar: varId, else: dictionaryId

        private Term(boolean isVar, int id) { this.isVar = isVar; this.id = id; }
        public static Term var(int varId) { return new Term(true, varId); }
        public static Term constant(int dictId) { return new Term(false, dictId); }
    }

    // -----------------------------
    // Term parsing -> compiled terms
    // -----------------------------
    private static Term readTermCompiled(
            Cursor c,
            Map<String, String> prefixes,
            Dictionary dict,
            HashMap<String, Integer> varToId,
            ArrayList<String> idToVar
    ) {
        char ch = c.peekChar();
        if (ch == 0) throw c.err("Unexpected end while reading term");

        // variable
        if (ch == '?') {
            String v = c.readToken();
            return Term.var(getVarId(v, varToId, idToVar));
        }

        // IRIREF <...>
        if (ch == '<') {
            String iri = c.readIriRef();
            return Term.constant(dict.encode(iri));
        }

        // blank node _:b1
        if (ch == '_' && c.peekChar(1) == ':') {
            String b = c.readToken();
            return Term.constant(dict.encode(b));
        }

        // literal "..."@en or "..."^^<dt>
        if (ch == '"') {
            String lit = c.readLiteralToken();
            return Term.constant(dict.encode(lit));
        }

        // shorthand 'a' => rdf:type
        if (c.peekChar() == 'a') {
            int save = c.pos;
            String tok = c.readToken();
            if (tok.equals("a")) {
                String rdfBase = prefixes.get("rdf");
                String expanded = expandPrefixedToIriRef("rdf", "type", rdfBase, c);
                return Term.constant(dict.encode(expanded));
            }
            c.pos = save;
        }

        // prefixed name prefix:local
        String tok = c.readToken();
        int colon = tok.indexOf(':');
        if (colon > 0) {
            String pref = tok.substring(0, colon);
            String local = tok.substring(colon + 1);
            String base = prefixes.get(pref);
            if (base == null) throw c.err("Unknown prefix: " + pref);

            String expanded = expandPrefixedToIriRef(pref, local, base, c);
            return Term.constant(dict.encode(expanded));
        }

        throw c.err("Unknown term: " + tok);
    }

    private static int getVarId(String var, HashMap<String, Integer> varToId, ArrayList<String> idToVar) {
        Integer existing = varToId.get(var);
        if (existing != null) return existing;
        int id = idToVar.size();
        varToId.put(var, id);
        idToVar.add(var);
        return id;
    }

    private static String expandPrefixedToIriRef(String prefix, String local, String baseIriRef, Cursor c) {
        if (baseIriRef.length() < 2 || baseIriRef.charAt(0) != '<' || baseIriRef.charAt(baseIriRef.length() - 1) != '>') {
            throw c.err("Invalid PREFIX IRI for " + prefix + ": " + baseIriRef);
        }
        String base = baseIriRef.substring(1, baseIriRef.length() - 1);
        return "<" + base + local + ">";
    }

    // -----------------------------
    // Cursor / tokenizer
    // -----------------------------
    private static final class Cursor {
        final String s;
        int pos;

        Cursor(String s) { this.s = s; this.pos = 0; }

        boolean eof() { return pos >= s.length(); }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c != ' ' && c != '\t' && c != '\r' && c != '\n') return;
                pos++;
            }
        }

        char peekChar() { return (pos < s.length()) ? s.charAt(pos) : 0; }

        char peekChar(int ahead) {
            int p = pos + ahead;
            return (p < s.length()) ? s.charAt(p) : 0;
        }

        boolean peekKeyword(String kw) {
            skipWs();
            int n = kw.length();
            if (pos + n > s.length()) return false;
            for (int i = 0; i < n; i++) {
                char a = s.charAt(pos + i);
                char b = kw.charAt(i);
                if (toUpper(a) != toUpper(b)) return false;
            }
            // no boundary required (supports "...#>PREFIXub:<...>")
            return true;
        }

        void consumeKeyword(String kw) {
            if (!peekKeyword(kw)) throw err("Expected keyword " + kw);
            pos += kw.length();
        }

        void expect(char ch) {
            skipWs();
            if (peekChar() != ch) throw err("Expected '" + ch + "'");
            pos++;
        }

        String readUntil(char stop) {
            skipWs();
            int start = pos;
            while (pos < s.length() && s.charAt(pos) != stop) pos++;
            if (pos >= s.length()) throw err("Expected '" + stop + "'");
            if (pos == start) throw err("Empty value before '" + stop + "'");
            return s.substring(start, pos);
        }

        String readToken() {
            skipWs();
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (isWsOrDelim(c)) break;
                pos++;
            }
            return s.substring(start, pos);
        }

        String readIriRef() {
            skipWs();
            if (peekChar() != '<') throw err("Expected IRIREF <...>");
            int start = pos;
            pos++; // '<'
            while (pos < s.length() && s.charAt(pos) != '>') pos++;
            if (pos >= s.length()) throw err("Unterminated IRI <...>");
            pos++; // '>'
            return s.substring(start, pos);
        }

        String readLiteralToken() {
            skipWs();
            if (peekChar() != '"') throw err("Expected literal \"...\"");

            int start = pos;
            pos++; // opening quote
            boolean escaped = false;

            while (pos < s.length()) {
                char ch = s.charAt(pos);
                if (escaped) { escaped = false; pos++; continue; }
                if (ch == '\\') { escaped = true; pos++; continue; }
                if (ch == '"') { pos++; break; }
                pos++;
            }
            if (pos > s.length()) throw err("Unterminated literal");

            if (pos < s.length() && s.charAt(pos) == '@') {
                pos++;
                while (pos < s.length() && !isWsOrDelim(s.charAt(pos))) pos++;
            } else if (pos + 1 < s.length() && s.charAt(pos) == '^' && s.charAt(pos + 1) == '^') {
                pos += 2;
                skipWs();
                if (peekChar() != '<') throw err("Expected datatype IRI <...> after ^^");
                readIriRef();
            }

            return s.substring(start, pos);
        }

        RuntimeException err(String msg) {
            int from = Math.max(0, pos - 40);
            int to = Math.min(s.length(), pos + 40);
            String near = s.substring(from, to).replace('\n', ' ');
            return new IllegalArgumentException(msg + " at pos " + pos + " near: " + near);
        }

        private static boolean isWsOrDelim(char c) {
            return c == ' ' || c == '\t' || c == '\r' || c == '\n' ||
                    c == '{' || c == '}' || c == '.' || c == ',';
        }

        private static char toUpper(char c) {
            return (c >= 'a' && c <= 'z') ? (char)(c - 32) : c;
        }
    }

    // -----------------------------
    // Helpers
    // -----------------------------
    private static int[] toIntArray(List<Integer> list) {
        int[] a = new int[list.size()];
        for (int i = 0; i < a.length; i++) a[i] = list.get(i);
        return a;
    }

    private static String stripWrapperQuotesAndSemicolon(String s) {
        String x = s.trim();
        if (!x.isEmpty() && x.charAt(x.length() - 1) == ';') x = x.substring(0, x.length() - 1).trim();

        if (x.length() >= 2) {
            char a = x.charAt(0);
            char b = x.charAt(x.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) {
                x = x.substring(1, x.length() - 1).trim();
            }
        }

        if (x.endsWith("\"")) x = x.substring(0, x.length() - 1).trim();
        if (x.endsWith(";")) x = x.substring(0, x.length() - 1).trim();
        return x;
    }
}
