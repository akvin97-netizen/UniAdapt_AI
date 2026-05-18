package query;

import storage.BatchShapeCache;
import storage.Dictionary;
import storage.Index;

import java.util.Arrays;

public final class BatchShapeCacheSelfTest {

    private static final String RDF_TYPE = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>";
    private static final String DESCRIPTION = "<http://schema.org/description>";
    private static final String KEYWORDS = "<http://schema.org/keywords>";
    private static final String LANGUAGE = "<http://schema.org/language>";

    private BatchShapeCacheSelfTest() {}

    public static void main(String[] args) throws Exception {
        testObjectParameterizedFamily();
        testSubjectParameterizedFamily();
        testPartialCacheWhenGeneralizedResultTooLarge();
        testPartialCacheFillsExtraValuesUntilLimit();
        testRepeatedExactQueryDoesNotTriggerReusableFamily();
        testEvictionKeepsBoundedSize();
        System.out.println("BatchShapeCacheSelfTest OK");
    }

    private static void testObjectParameterizedFamily() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("p0", "Cat0", "Lang0", "Desc0", "Kw0");
        f.addProduct("p1", "Cat1", "Lang0", "Desc1", "Kw1");
        f.addProduct("p2", "Cat2", "Lang0", "Desc2", "Kw2");
        f.addProduct("p3", "Cat0", "Lang1", "Desc3", "Kw3");
        f.finish();

        String q0 = productQuery("Cat0", "Lang0");
        String q1 = productQuery("Cat1", "Lang0");
        String q2 = productQuery("Cat2", "Lang0");

        QueryParser.ParsedQuery pq0 = QueryParser.parse(q0, f.dict);
        QueryParser.ParsedQuery pq1 = QueryParser.parse(q1, f.dict);
        QueryParser.ParsedQuery pq2 = QueryParser.parse(q2, f.dict);

        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(4, 10_000L, 100, 2, 4));
        BatchShapeCache.WarmStats warm = cache.warmFromBatch(Arrays.asList(pq0, pq1, pq2), f::run);

        check(warm.built == 1, "expected one cache family for varying category");

        BatchShapeCache.Lookup hit = cache.tryLookup(pq1);
        check(hit != null, "expected cache hit for warmed family");
        check(hit.rowCount() == 1, "expected one row for Cat1/Lang0");

        QueryExecutor.Result res = hit.toResult(f.dict);
        check(res.rowCount() == 1, "materialized result row count mismatch");
        int off = 0;
        checkText(f.dict.decode(res.bindings.data[off + res.selectVarIds[0]]), iri("p1"), "wrong product");
        checkText(f.dict.decode(res.bindings.data[off + res.selectVarIds[1]]), iri("Desc1"), "wrong description");
        checkText(f.dict.decode(res.bindings.data[off + res.selectVarIds[2]]), iri("Kw1"), "wrong keyword");

        QueryParser.ParsedQuery missing = QueryParser.parse(productQuery("Cat999", "Lang0"), f.dict);
        BatchShapeCache.Lookup emptyHit = cache.tryLookup(missing);
        check(emptyHit != null, "expected cache hit for known family with unseen parameter");
        check(emptyHit.rowCount() == 0, "expected empty hit for unseen category");
    }

    private static void testSubjectParameterizedFamily() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("itemA", "CatA", "Lang0", "DescA", "KwA");
        f.addProduct("itemB", "CatA", "Lang0", "DescB", "KwB");
        f.finish();

        String qa = subjectQuery("itemA");
        String qb = subjectQuery("itemB");

        QueryParser.ParsedQuery pqa = QueryParser.parse(qa, f.dict);
        QueryParser.ParsedQuery pqb = QueryParser.parse(qb, f.dict);

        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(4, 10_000L, 100, 2, 4));
        BatchShapeCache.WarmStats warm = cache.warmFromBatch(Arrays.asList(pqa, pqb), f::run);

        check(warm.built == 1, "expected one cache family for varying subject");

        BatchShapeCache.Lookup hit = cache.tryLookup(pqb);
        check(hit != null, "expected subject-parameterized cache hit");
        check(hit.rowCount() == 1, "expected one row for subject family");

        QueryExecutor.Result res = hit.toResult(f.dict);
        checkText(f.dict.decode(res.bindings.data[res.selectVarIds[0]]), iri("DescB"), "wrong subject-family payload");
    }

    private static void testPartialCacheWhenGeneralizedResultTooLarge() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("p0", "Cat0", "Lang0", "Desc0", "Kw0");
        f.addProduct("p1", "Cat1", "Lang0", "Desc1", "Kw1");
        f.addProduct("p2", "Cat2", "Lang0", "Desc2", "Kw2");
        f.addProduct("p3", "Cat3", "Lang0", "Desc3", "Kw3");
        f.finish();

        QueryParser.ParsedQuery pq0 = QueryParser.parse(productQuery("Cat0", "Lang0"), f.dict);
        QueryParser.ParsedQuery pq1 = QueryParser.parse(productQuery("Cat1", "Lang0"), f.dict);
        QueryParser.ParsedQuery unseen = QueryParser.parse(productQuery("Cat2", "Lang0"), f.dict);

        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(4, 10_000L, 2, 2, 4));
        BatchShapeCache.WarmStats warm = cache.warmFromBatch(Arrays.asList(pq0, pq1), f::run);

        check(warm.built == 1, "expected fallback partial cache");
        check(warm.fullBuilt == 0, "full cache should be rejected by row limit");
        check(warm.partialBuilt == 1, "expected one partial cache");
        check(cache.tryLookup(pq0) != null, "observed parameter Cat0 should hit partial cache");
        check(cache.tryLookup(pq1) != null, "observed parameter Cat1 should hit partial cache");
        check(cache.tryLookup(unseen) == null, "unobserved parameter Cat2 should miss partial cache");
    }

    private static void testPartialCacheFillsExtraValuesUntilLimit() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("p0", "Cat0", "Lang0", "Desc0", "Kw0");
        f.addProduct("p1", "Cat1", "Lang0", "Desc1", "Kw1");
        f.addProduct("p2", "Cat2", "Lang0", "Desc2", "Kw2");
        f.addProduct("p3", "Cat3", "Lang0", "Desc3", "Kw3");
        f.finish();

        QueryParser.ParsedQuery pq0 = QueryParser.parse(productQuery("Cat0", "Lang0"), f.dict);
        QueryParser.ParsedQuery pq1 = QueryParser.parse(productQuery("Cat1", "Lang0"), f.dict);
        QueryParser.ParsedQuery extra = QueryParser.parse(productQuery("Cat2", "Lang0"), f.dict);

        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(4, 9L, 10, 2, 4));
        BatchShapeCache.WarmStats warm = cache.warmFromBatch(Arrays.asList(pq0, pq1), f::run);

        check(warm.built == 1, "expected partial cache to build");
        check(warm.partialBuilt == 1, "expected partial cache path");
        check(cache.tryLookup(pq0) != null, "observed parameter Cat0 should hit");
        check(cache.tryLookup(pq1) != null, "observed parameter Cat1 should hit");
        check(cache.tryLookup(extra) != null, "extra parameter Cat2 should be filled while budget remains");
    }

    private static void testEvictionKeepsBoundedSize() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("p0", "Cat0", "Lang0", "Desc0", "Kw0");
        f.addProduct("p1", "Cat1", "Lang0", "Desc1", "Kw1");
        f.addProduct("s0", "Shared", "Lang0", "SDesc0", "SKw0");
        f.addProduct("s1", "Shared", "Lang0", "SDesc1", "SKw1");
        f.finish();

        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(1, 10_000L, 100, 2, 4));

        QueryParser.ParsedQuery famA0 = QueryParser.parse(productQuery("Cat0", "Lang0"), f.dict);
        QueryParser.ParsedQuery famA1 = QueryParser.parse(productQuery("Cat1", "Lang0"), f.dict);
        cache.warmFromBatch(Arrays.asList(famA0, famA1), f::run);
        check(cache.tryLookup(famA0) != null, "first family should be cached");

        QueryParser.ParsedQuery famB0 = QueryParser.parse(subjectQuery("s0"), f.dict);
        QueryParser.ParsedQuery famB1 = QueryParser.parse(subjectQuery("s1"), f.dict);
        cache.warmFromBatch(Arrays.asList(famB0, famB1), f::run);

        BatchShapeCache.Snapshot snap = cache.snapshot();
        check(snap.entryCount == 1, "cache should evict down to one entry");
        check(cache.tryLookup(famA0) == null, "first family should have been evicted");
        check(cache.tryLookup(famB0) != null, "second family should remain cached");
    }

    private static void testRepeatedExactQueryDoesNotTriggerReusableFamily() throws Exception {
        Fixture f = new Fixture();
        f.addProduct("p0", "Cat0", "Lang0", "Desc0", "Kw0");
        f.finish();

        QueryParser.ParsedQuery q = QueryParser.parse(productQuery("Cat0", "Lang0"), f.dict);
        BatchShapeCache cache = new BatchShapeCache(new BatchShapeCache.Config(1, 10_000L, 100, 2, 1));

        check(!cache.hasReusableFamily(Arrays.asList(q, q)), "exactly repeated query should not look reusable");
        BatchShapeCache.WarmStats warm = cache.warmFromBatch(Arrays.asList(q, q), f::run);
        check(warm.built == 0, "exactly repeated query should not build cache");
    }

    private static String productQuery(String category, String language) {
        return "SELECT ?v0 ?v2 ?v3 WHERE { "
                + "?v0 " + RDF_TYPE + " " + iri(category) + " . "
                + "?v0 " + DESCRIPTION + " ?v2 . "
                + "?v0 " + KEYWORDS + " ?v3 . "
                + "?v0 " + LANGUAGE + " " + iri(language) + " . "
                + "}";
    }

    private static String subjectQuery(String subject) {
        return "SELECT ?v1 WHERE { "
                + iri(subject) + " " + DESCRIPTION + " ?v1 . "
                + iri(subject) + " " + LANGUAGE + " " + iri("Lang0") + " . "
                + "}";
    }

    private static String iri(String local) {
        return "<http://example.com/" + local + ">";
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void checkText(String actual, String expected, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static final class Fixture {
        final Dictionary dict = new Dictionary(1, 256);
        final Index spo = new Index(Index.IndexType.SPO, 64);
        final Index ops = new Index(Index.IndexType.OPS, 64);
        final Index pso = new Index(Index.IndexType.PSO, 64);

        void addProduct(String subject, String category, String language, String description, String keyword) {
            add(iri(subject), RDF_TYPE, iri(category));
            add(iri(subject), DESCRIPTION, iri(description));
            add(iri(subject), KEYWORDS, iri(keyword));
            add(iri(subject), LANGUAGE, iri(language));
        }

        void add(String s, String p, String o) {
            int sid = dict.encode(s);
            int pid = dict.encode(p);
            int oid = dict.encode(o);
            spo.add(sid, pid, oid);
            ops.add(sid, pid, oid);
            pso.add(sid, pid, oid);
        }

        void finish() {
            spo.sort();
            ops.sort();
            pso.sort();
        }

        QueryExecutor.Result run(QueryParser.ParsedQuery query) {
            return QueryExecutor.execute(query, dict, spo, ops, pso);
        }
    }
}
