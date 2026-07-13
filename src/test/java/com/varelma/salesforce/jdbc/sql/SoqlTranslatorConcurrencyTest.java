package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for SoqlTranslator's statelessness: a single shared instance (as held in
 * QueryExecutor's static field) must translate concurrently on many threads without one
 * translation's primary table/alias leaking into another's qualifier stripping.
 *
 * <p>The queries are chosen so cross-thread state leakage produces a visibly different SOQL:
 * each query's expected output is derived single-threaded first, then a shared instance is
 * hammered from many threads and every result must match exactly. The 'Contact.Name FROM Task'
 * query is the trap — if another thread's context (primary=Contact) leaked in, its genuine
 * relationship qualifier would be wrongly stripped.
 */
class SoqlTranslatorConcurrencyTest {

    private static final String[] QUERIES = {
            "SELECT a.Name, a.Industry FROM Account a WHERE a.Industry = 'Tech'",
            "SELECT c.Email FROM Contact c WHERE c.LastName = 'Smith'",
            "SELECT Contact.Name FROM Task WHERE Task.Status = 'New'",
            "SELECT o.Amount FROM Opportunity o WHERE o.Id IN "
                    + "(SELECT c.OpportunityId FROM Contact c WHERE c.LastName = 'Jones')",
            "SELECT Account.Name FROM Contact WHERE Contact.Email LIKE '%.org'",
    };

    private static SqlAst.Statement parse(String sql) {
        return new SqlParser(new SqlTokenizer(sql).tokenize()).parse();
    }

    @Test
    @DisplayName("a shared translator instance emits identical SOQL under heavy concurrent use")
    void sharedInstanceIsSafeUnderConcurrency() throws Exception {
        // Expected outputs, derived with a fresh translator per query (no concurrency).
        List<SqlAst.Statement> asts = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (String sql : QUERIES) {
            SqlAst.Statement ast = parse(sql);
            SoqlTranslator.TranslationResult r = new SoqlTranslator().translate(ast);
            assertFalse(r.needsClientSide(), "test query must be SOQL-translatable: " + sql);
            assertNotNull(r.soql());
            asts.add(ast);
            expected.add(r.soql());
        }

        final SoqlTranslator shared = new SoqlTranslator();
        final int threads = 8;
        final int iterations = 300;
        final CountDownLatch start = new CountDownLatch(1);
        final ConcurrentLinkedQueue<String> mismatches = new ConcurrentLinkedQueue<>();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                final int offset = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iterations; i++) {
                            int q = (offset + i) % QUERIES.length;
                            String soql = shared.translate(asts.get(q)).soql();
                            if (!expected.get(q).equals(soql)) {
                                mismatches.add("expected <" + expected.get(q) + "> got <" + soql + ">");
                            }
                        }
                    } catch (Exception e) {
                        mismatches.add("exception: " + e);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "translation threads timed out");
        } finally {
            pool.shutdownNow();
        }

        assertTrue(mismatches.isEmpty(),
                "concurrent translations corrupted each other: " + mismatches.peek()
                        + " (" + mismatches.size() + " total)");
    }
}
