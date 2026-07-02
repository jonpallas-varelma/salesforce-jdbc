package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the 2026-07 translation review fixes (group g2_translation).
 * <p>
 * Each nested class corresponds to a finding id. All tests are pure translation/analysis and
 * require no live Salesforce org or network.
 */
class TranslationReviewFixesTest {

    private final SoqlTranslator translator = new SoqlTranslator();

    private SoqlTranslator.TranslationResult translate(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        SqlAst.Statement stmt = new SqlParser(tokens).parse();
        return translator.translate(stmt);
    }

    private SqlAst.SelectStatement parseSelect(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        return (SqlAst.SelectStatement) new SqlParser(tokens).parse();
    }

    /** Mock resolver knowing Contact.AccountId → "Account". */
    private static final JoinTranslator.RelationshipResolver MOCK_RESOLVER = (child, fk) -> {
        if ("Contact".equalsIgnoreCase(child) && "AccountId".equalsIgnoreCase(fk)) return "Account";
        if ("Opportunity".equalsIgnoreCase(child) && "AccountId".equalsIgnoreCase(fk)) return "Account";
        return null;
    };

    // ─── F16: DISTINCT + JOIN must fall back client-side ──────────────────────────────

    @Nested
    @DisplayName("F16 DISTINCT join")
    class F16 {
        @Test
        @DisplayName("SELECT DISTINCT over a JOIN is not translatable (client-side dedup)")
        void distinctJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT DISTINCT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        @DisplayName("non-DISTINCT JOIN still translates")
        void nonDistinctStillTranslates() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            assertNotNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }
    }

    // ─── F15: INNER JOIN adds 'fk != null' filter; LEFT does not ──────────────────────

    @Nested
    @DisplayName("F15 INNER join null-FK filter")
    class F15 {
        @Test
        @DisplayName("INNER join with no WHERE emits 'WHERE <fk> != null'")
        void innerNoWhere() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE AccountId != null", soql);
        }

        @Test
        @DisplayName("INNER join with a WHERE ANDs in the null-FK filter, parenthesising the user predicate")
        void innerWithWhere() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id "
                            + "WHERE c.LastName = 'Doe'");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact "
                    + "WHERE (LastName = 'Doe') AND AccountId != null", soql);
        }

        @Test
        @DisplayName("child-driven LEFT join does NOT add the null-FK filter (keeps all children)")
        void leftJoinNoFilter() throws SQLException {
            var sel = parseSelect(
                    "SELECT c.FirstName, a.Name FROM Contact c LEFT JOIN Account a ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT FirstName, Account.Name FROM Contact", soql);
        }
    }

    // ─── F25: primary alias stripped; alias.* treated as wildcard ─────────────────────

    @Nested
    @DisplayName("F25 primary alias handling")
    class F25 {
        @Test
        @DisplayName("alias-qualified columns strip the primary alias, producing valid SOQL")
        void aliasStripped() {
            var r = translate("SELECT a.Name FROM Account a WHERE a.Industry = 'Tech'");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT Name FROM Account WHERE Industry = 'Tech'", r.soql());
        }

        @Test
        @DisplayName("table-name-qualified column on the primary object is stripped")
        void tableNameStripped() {
            var r = translate("SELECT Account.Name FROM Account");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT Name FROM Account", r.soql());
        }

        @Test
        @DisplayName("relationship columns (not the primary object) are preserved")
        void relationshipPreserved() {
            var r = translate("SELECT Account.Name FROM Contact");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT Account.Name FROM Contact", r.soql());
        }

        @Test
        @DisplayName("'a.*' on the primary object becomes a wildcard needing expansion")
        void aliasStarWildcard() {
            var r = translate("SELECT a.* FROM Account a");
            assertFalse(r.needsClientSide());
            assertTrue(r.hasWildcard());
            assertEquals("Account", r.tableName());
            assertFalse(r.soql().contains("a.*"));
            assertEquals("SELECT * FROM Account", r.soql());
        }
    }

    // ─── F24: semi-join subqueries — GROUP BY/HAVING/LIMIT ────────────────────────────

    @Nested
    @DisplayName("F24 IN (SELECT ...) subqueries")
    class F24 {
        @Test
        @DisplayName("subquery with GROUP BY/HAVING falls back client-side (membership would change)")
        void groupByHavingClientSide() {
            var r = translate("SELECT Name FROM Account WHERE Id IN "
                    + "(SELECT AccountId FROM Contact GROUP BY AccountId HAVING COUNT(Id) > 2)");
            assertTrue(r.needsClientSide());
            assertNull(r.soql());
        }

        @Test
        @DisplayName("subquery with LIMIT falls back client-side (SOQL rejects LIMIT in semi-joins)")
        void limitClientSide() {
            var r = translate("SELECT Name FROM Account WHERE Id IN (SELECT Id FROM Account LIMIT 10)");
            assertTrue(r.needsClientSide());
            assertNull(r.soql());
        }

        @Test
        @DisplayName("subquery whose WHERE has arithmetic falls back client-side")
        void arithmeticInSubqueryClientSide() {
            var r = translate("SELECT Name FROM Account WHERE Id IN "
                    + "(SELECT AccountId FROM Contact WHERE Age + 1 > 20)");
            assertTrue(r.needsClientSide());
        }

        @Test
        @DisplayName("plain semi-join subquery still translates and emits no LIMIT")
        void plainSubqueryStillTranslates() {
            var r = translate("SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact)");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact)", r.soql());
        }
    }

    // ─── F49: aggregate-over-join column keys use positional exprN; HAVING rejected ────

    @Nested
    @DisplayName("F49 aggregate-over-join")
    class F49 {
        @Test
        @DisplayName("buildSoqlColumnNames maps aggregate items to exprN response keys")
        void aggregatesUseExprKeys() throws SQLException {
            var sel = parseSelect(
                    "SELECT COUNT(c.Id) FROM Contact c JOIN Account a ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            assertNotNull(analysis);
            List<String> soqlCols = JoinTranslator.buildSoqlColumnNames(sel.columns(), analysis);
            assertEquals(List.of("expr0"), soqlCols);
        }

        @Test
        @DisplayName("HAVING over a join is not translatable (would be silently dropped)")
        void havingRejected() throws SQLException {
            var sel = parseSelect(
                    "SELECT COUNT(c.Id) FROM Contact c JOIN Account a ON c.AccountId = a.Id "
                            + "HAVING COUNT(c.Id) > 2");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }
    }

    // ─── F58: ORDER BY / GROUP BY scanned for unsupported constructs ──────────────────

    @Nested
    @DisplayName("F58 ORDER BY / GROUP BY fallback detection")
    class F58 {
        @Test
        @DisplayName("CASE in ORDER BY forces client-side instead of emitting empty ORDER BY")
        void caseInOrderBy() {
            var r = translate(
                    "SELECT Name FROM Account ORDER BY CASE WHEN Industry = 'Tech' THEN 1 ELSE 2 END");
            assertTrue(r.needsClientSide());
            assertNull(r.soql());
        }

        @Test
        @DisplayName("arithmetic in GROUP BY forces client-side")
        void arithmeticInGroupBy() {
            var r = translate("SELECT COUNT(Id) FROM Account GROUP BY Amount + 1");
            assertTrue(r.needsClientSide());
        }
    }

    // ─── F57: arithmetic operators forced client-side ─────────────────────────────────

    @Nested
    @DisplayName("F57 arithmetic operators")
    class F57 {
        @Test
        @DisplayName("arithmetic in WHERE forces client-side")
        void arithmeticInWhere() {
            var r = translate("SELECT Id FROM Opportunity WHERE Amount * 2 > 100");
            assertTrue(r.needsClientSide());
            assertNull(r.soql());
        }

        @Test
        @DisplayName("arithmetic in SELECT forces client-side")
        void arithmeticInSelect() {
            var r = translate("SELECT Amount + 10 FROM Opportunity");
            assertTrue(r.needsClientSide());
        }

        @Test
        @DisplayName("plain comparison operators still translate")
        void comparisonStillTranslates() {
            var r = translate("SELECT Id FROM Opportunity WHERE Amount > 100");
            assertFalse(r.needsClientSide());
        }
    }

    // ─── F59: COUNT(DISTINCT x) → COUNT_DISTINCT(x); other DISTINCT aggregates client-side ─

    @Nested
    @DisplayName("F59 DISTINCT aggregates")
    class F59 {
        @Test
        @DisplayName("COUNT(DISTINCT field) emits COUNT_DISTINCT(field)")
        void countDistinctEmitted() {
            var r = translate("SELECT COUNT(DISTINCT Industry) FROM Account");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT COUNT_DISTINCT(Industry) FROM Account", r.soql());
        }

        @Test
        @DisplayName("SUM(DISTINCT amount) has no SOQL form → client-side")
        void sumDistinctClientSide() {
            var r = translate("SELECT SUM(DISTINCT Amount) FROM Opportunity");
            assertTrue(r.needsClientSide());
        }

        @Test
        @DisplayName("COUNT(DISTINCT c.field) over a JOIN emits COUNT_DISTINCT in SOQL")
        void countDistinctOverJoin() throws SQLException {
            var sel = parseSelect(
                    "SELECT COUNT(DISTINCT c.LastName) FROM Contact c JOIN Account a ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            assertNotNull(analysis);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertTrue(soql.contains("COUNT_DISTINCT(LastName)"), soql);
        }
    }

    // ─── F86: date-shaped LIKE patterns stay quoted ───────────────────────────────────

    @Nested
    @DisplayName("F86 date-shaped LIKE patterns")
    class F86 {
        @Test
        @DisplayName("LIKE on a date-shaped string stays quoted (SoqlTranslator)")
        void likeDateQuotedSoql() {
            var r = translate("SELECT Id FROM Account WHERE Description LIKE '2024-01-01'");
            assertFalse(r.needsClientSide());
            assertEquals("SELECT Id FROM Account WHERE Description LIKE '2024-01-01'", r.soql());
        }

        @Test
        @DisplayName("LIKE on a date-shaped string stays quoted (JoinTranslator)")
        void likeDateQuotedJoin() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id "
                            + "WHERE c.Description LIKE '2024-01-01'");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertTrue(soql.contains("LIKE '2024-01-01'"), soql);
        }

        @Test
        @DisplayName("ordinary LIKE wildcard pattern is still quoted")
        void likeWildcardStillQuoted() {
            var r = translate("SELECT Name FROM Account WHERE Name LIKE '%Corp%'");
            assertFalse(r.needsClientSide());
            assertTrue(r.soql().contains("LIKE '%Corp%'"));
        }
    }

    // ─── Locale sweep: boolean literals uppercased with ROOT ──────────────────────────

    @Nested
    @DisplayName("Locale sweep")
    class LocaleSweep {
        @Test
        @DisplayName("boolean literal emits ASCII TRUE/FALSE")
        void booleanUppercase() {
            var r = translate("SELECT Name FROM Account WHERE IsActive = true");
            assertFalse(r.needsClientSide());
            assertTrue(r.soql().contains("= TRUE"), r.soql());
        }
    }
}
