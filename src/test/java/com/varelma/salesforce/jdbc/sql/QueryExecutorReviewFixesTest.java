package com.varelma.salesforce.jdbc.sql;

import com.varelma.salesforce.jdbc.SalesforceResultSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the 2026-07 client-side {@link QueryExecutor} review fixes.
 *
 * <p>Covers: LIKE ReDoS collapsing (F17), paren/composite hash-join fast path (F18), WHERE
 * pushdown into the fetch SOQL (F19), ordering/BETWEEN comparison semantics (F20), ORDER BY on
 * aggregates and non-selected columns (F21), aggregates nested in wrappers (F22), IN-list
 * three-valued logic and numeric equality (F23/F84), join output cap (F52), simple CASE / NULLIF
 * equality (F53), SUM over empty/all-NULL (F54), set-operation column alignment (F55) and
 * INTERSECT/EXCEPT dedup (F56), and out-of-long-range whole-double formatting (F85).
 */
@DisplayName("QueryExecutor review fixes (2026-07)")
class QueryExecutorReviewFixesTest {

    private static Map<String, String> row(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    /** A row with a single column whose value may be null (varargs helper can't hold nulls easily). */
    private static Map<String, String> nullRow(String col) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(col, null);
        return m;
    }

    private static SqlAst.Statement parse(String sql) {
        return new SqlParser(new SqlTokenizer(sql).tokenize()).parse();
    }

    private static SqlAst.Literal num(String v) {
        return new SqlAst.Literal(v, SqlAst.LiteralType.NUMBER);
    }

    private static SqlAst.Literal str(String v) {
        return new SqlAst.Literal(v, SqlAst.LiteralType.STRING);
    }

    private static SqlAst.ColumnRef col(String name) {
        return new SqlAst.ColumnRef(null, name);
    }

    // ───────────────────────────── F17: LIKE ReDoS ─────────────────────────────

    @Nested
    @DisplayName("F17 LIKE catastrophic backtracking")
    class LikeReDoS {

        private boolean like(String value, String pattern) throws SQLException {
            SqlAst.LikeExpr expr = new SqlAst.LikeExpr(col("V"), str(pattern), false);
            return (boolean) QueryExecutor.evaluateExpression(expr, row("V", value));
        }

        @Test
        @DisplayName("many consecutive % against a long non-match completes fast (no ReDoS)")
        void collapsesWildcards() {
            String pattern = "%".repeat(30) + "z";  // 30 wildcards + trailing literal
            String value = "a".repeat(60);          // long value that never matches
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertFalse(like(value, pattern)));
        }

        @Test
        @DisplayName("collapsed wildcards preserve LIKE semantics")
        void semanticsPreserved() throws SQLException {
            assertTrue(like("abcz", "%%%z"));   // trailing z present
            assertTrue(like("hello world", "hello%%%%world"));
            assertFalse(like("abc", "%%%z"));
        }
    }

    // ───────────────────────────── F18: hash-join fast path ─────────────────────────────

    @Nested
    @DisplayName("F18 paren/composite equi-join hash path")
    class HashJoinShapes {

        private final List<Map<String, String>> accounts = List.of(
                row("a.Id", "1", "a.Region", "W", "Id", "1", "Region", "W"),
                row("a.Id", "2", "a.Region", "E", "Id", "2", "Region", "E"));
        private final List<Map<String, String>> contacts = List.of(
                row("c.AccountId", "1", "c.Region", "W", "AccountId", "1", "Region", "W"),
                row("c.AccountId", "1", "c.Region", "E", "AccountId", "1", "Region", "E"),
                row("c.AccountId", "2", "c.Region", "E", "AccountId", "2", "Region", "E"));

        @Test
        @DisplayName("parenthesized ON (a.Id = c.AccountId) still hash-joins correctly")
        void parenthesizedOn() throws SQLException {
            SqlAst.Expression on = new SqlAst.ParenExpr(new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef("a", "Id"), "=", new SqlAst.ColumnRef("c", "AccountId")));
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.INNER, on);
            assertEquals(3, result.size()); // acct1 x2 contacts + acct2 x1 contact
        }

        @Test
        @DisplayName("composite ON a.Id = c.AccountId AND a.Region = c.Region")
        void compositeOn() throws SQLException {
            SqlAst.Expression on = new SqlAst.BinaryExpr(
                    new SqlAst.BinaryExpr(new SqlAst.ColumnRef("a", "Id"), "=", new SqlAst.ColumnRef("c", "AccountId")),
                    "AND",
                    new SqlAst.BinaryExpr(new SqlAst.ColumnRef("a", "Region"), "=", new SqlAst.ColumnRef("c", "Region")));
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.INNER, on);
            // acct1(W) matches only contact(1,W); acct2(E) matches contact(2,E) -> 2 rows
            assertEquals(2, result.size());
            assertTrue(result.stream().allMatch(r ->
                    r.get("a.Region").equals(r.get("c.Region"))));
        }
    }

    // ───────────────────────────── F19: WHERE pushdown ─────────────────────────────

    @Nested
    @DisplayName("F19 WHERE pushdown into fetch SOQL")
    class WherePushdown {

        @Test
        @DisplayName("SOQL-translatable WHERE is appended to the client-side fetch")
        void pushesWhere() throws SQLException {
            AtomicReference<String> captured = new AtomicReference<>();
            QueryExecutor ex = new QueryExecutor(soql -> {
                captured.set(soql);
                return new SalesforceResultSet(List.of("Amount", "Id"),
                        new ArrayList<>(List.of(row("Amount", "100", "Id", "006"))));
            });
            // CASE forces the client-side path; the WHERE is plain SOQL and must be pushed.
            ex.execute(parse("SELECT CASE WHEN Amount > 0 THEN 'Y' ELSE 'N' END "
                    + "FROM Opportunity WHERE Id = '006'"));
            assertTrue(captured.get().contains("WHERE"),
                    "expected WHERE to be pushed, got: " + captured.get());
            assertTrue(captured.get().contains("006"), captured.get());
        }
    }

    // ─────────────────── F19 (join path): per-alias WHERE pushdown ───────────────────

    @Nested
    @DisplayName("F19 join WHERE pushdown per alias")
    class JoinWherePushdown {

        @Test
        @DisplayName("single-alias WHERE conjunct is pushed into that table's fetch only")
        void pushesSingleAliasConjunct() throws SQLException {
            AtomicReference<String> accountSoql = new AtomicReference<>();
            AtomicReference<String> contactSoql = new AtomicReference<>();
            QueryExecutor ex = new QueryExecutor(soql -> {
                if (soql.contains("FROM Contact")) {
                    contactSoql.set(soql);
                    return new SalesforceResultSet(List.of("LastName", "AccountId", "Id"),
                            new ArrayList<>(List.of(row("LastName", "Smith", "AccountId", "001", "Id", "c1"))));
                }
                accountSoql.set(soql);
                return new SalesforceResultSet(List.of("Name", "Industry", "Id"),
                        new ArrayList<>(List.of(row("Name", "Acme", "Industry", "Tech", "Id", "001"))));
            });
            ex.execute(parse("SELECT a.Name, c.LastName FROM Account a "
                    + "JOIN Contact c ON c.AccountId = a.Id WHERE a.Industry = 'Tech'"));
            // a.Industry='Tech' references only alias a → pushed into the Account fetch.
            assertNotNull(accountSoql.get());
            assertTrue(accountSoql.get().contains("WHERE"), accountSoql.get());
            assertTrue(accountSoql.get().contains("Tech"), accountSoql.get());
            // Contact has no alias-c-only WHERE conjunct → its fetch must carry no WHERE.
            assertNotNull(contactSoql.get());
            assertFalse(contactSoql.get().contains("WHERE"), contactSoql.get());
        }

        @Test
        @DisplayName("cross-alias WHERE conjunct is pushed to neither table")
        void doesNotPushCrossAliasConjunct() throws SQLException {
            AtomicReference<String> accountSoql = new AtomicReference<>();
            AtomicReference<String> contactSoql = new AtomicReference<>();
            QueryExecutor ex = new QueryExecutor(soql -> {
                if (soql.contains("FROM Contact")) {
                    contactSoql.set(soql);
                    return new SalesforceResultSet(List.of("LastName", "AccountId", "Id"),
                            new ArrayList<>(List.of(row("LastName", "Acme", "AccountId", "001", "Id", "c1"))));
                }
                accountSoql.set(soql);
                return new SalesforceResultSet(List.of("Name", "Id"),
                        new ArrayList<>(List.of(row("Name", "Acme", "Id", "001"))));
            });
            // WHERE references BOTH aliases → not a single-alias conjunct → not pushable.
            ex.execute(parse("SELECT a.Name, c.LastName FROM Account a "
                    + "JOIN Contact c ON c.AccountId = a.Id WHERE a.Name = c.LastName"));
            assertFalse(accountSoql.get().contains("WHERE"), accountSoql.get());
            assertFalse(contactSoql.get().contains("WHERE"), contactSoql.get());
        }

        @Test
        @DisplayName("anti-join: predicate on the nullable side of a LEFT JOIN is NOT pushed, result stays correct")
        void doesNotPushIntoNullableSideOfOuterJoin() throws SQLException {
            AtomicReference<String> contactSoql = new AtomicReference<>();
            QueryExecutor ex = new QueryExecutor(soql -> {
                if (soql.contains("FROM Contact")) {
                    contactSoql.set(soql);
                    // c1 matches a1 (AccountId=001); no contact matches a2.
                    return new SalesforceResultSet(List.of("AccountId", "Id"),
                            new ArrayList<>(List.of(row("AccountId", "001", "Id", "c1"))));
                }
                return new SalesforceResultSet(List.of("Name", "Id"),
                        new ArrayList<>(List.of(row("Name", "Acme", "Id", "001"),
                                               row("Name", "Beta", "Id", "002"))));
            });
            // Canonical anti-join: rows with NO matching contact.
            ResultSet rs = ex.execute(parse("SELECT a.Name FROM Account a "
                    + "LEFT JOIN Contact c ON c.AccountId = a.Id WHERE c.Id IS NULL"));
            // `c.Id IS NULL` must NOT be pushed into the Contact fetch — doing so (Id = null → 0 rows)
            // would null-pad every Account row and wrongly return all of them.
            assertNotNull(contactSoql.get());
            assertFalse(contactSoql.get().contains("WHERE"), contactSoql.get());
            // Only Beta (002) has no contact → exactly one row, and it is Beta. A qualified select
            // item `a.Name` is projected under the qualified output column name "a.Name".
            List<String> names = new ArrayList<>();
            while (rs.next()) names.add(rs.getString("a.Name"));
            assertEquals(List.of("Beta"), names);
        }
    }

    // ───────────────────────────── F20: ordering / BETWEEN ─────────────────────────────

    @Nested
    @DisplayName("F20 ordering and BETWEEN over non-numeric values")
    class OrderingComparisons {

        @Test
        @DisplayName("date/string ordering compares lexicographically, not 0-vs-0")
        void stringOrdering() throws SQLException {
            assertEquals(true, QueryExecutor.evaluateBinaryValues(">", "2024-06-02", "2024-06-01"));
            assertEquals(false, QueryExecutor.evaluateBinaryValues(">", "2024-06-01", "2024-06-02"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues(">=", "M", "M"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("<", "apple", "banana"));
        }

        @Test
        @DisplayName("numeric ordering still numeric for canonical numbers")
        void numericOrdering() throws SQLException {
            assertEquals(true, QueryExecutor.evaluateBinaryValues("<", "9", "10"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues(">", "10", "9"));
        }

        @Test
        @DisplayName("BETWEEN over strings selects the real range")
        void betweenStrings() throws SQLException {
            SqlAst.BetweenExpr in = new SqlAst.BetweenExpr(col("Name"), str("A"), str("F"), false);
            assertEquals(true, QueryExecutor.evaluateExpression(in, row("Name", "C")));
            assertEquals(false, QueryExecutor.evaluateExpression(in, row("Name", "Z")));
        }
    }

    // ───────────────────────────── F21: ORDER BY aggregates / non-selected ─────────────────────────────

    @Nested
    @DisplayName("F21 ORDER BY on aggregates and non-selected columns")
    class OrderByResolution {

        @Test
        @DisplayName("ORDER BY COUNT(*) DESC sorts groups by count")
        void orderByAggregate() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(
                    row("Industry", "Tech"), row("Industry", "Tech"), row("Industry", "Tech"),
                    row("Industry", "Retail"), row("Industry", "Retail"),
                    row("Industry", "Finance")));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Industry"), data));
            ResultSet rs = ex.execute(parse(
                    "SELECT Industry, COUNT(*) FROM Account GROUP BY Industry ORDER BY COUNT(*) DESC"));
            List<String> order = new ArrayList<>();
            while (rs.next()) order.add(rs.getString(1));
            assertEquals(List.of("Tech", "Retail", "Finance"), order);
        }

        @Test
        @DisplayName("ORDER BY a fetched-but-not-selected column still sorts")
        void orderByNonSelected() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(
                    row("Name", "Low", "AnnualRevenue", "100"),
                    row("Name", "High", "AnnualRevenue", "900"),
                    row("Name", "Mid", "AnnualRevenue", "500")));
            QueryExecutor ex = new QueryExecutor(
                    soql -> new SalesforceResultSet(List.of("Name", "AnnualRevenue"), data));
            ResultSet rs = ex.execute(parse("SELECT Name FROM Account ORDER BY AnnualRevenue DESC"));
            List<String> order = new ArrayList<>();
            while (rs.next()) order.add(rs.getString(1));
            assertEquals(List.of("High", "Mid", "Low"), order);
        }
    }

    // ───────────────────────────── F22: aggregates in wrappers ─────────────────────────────

    @Nested
    @DisplayName("F22 aggregates nested inside COALESCE/CAST/HAVING wrappers")
    class NestedAggregates {

        @Test
        @DisplayName("COALESCE(SUM(x),0) sums the group, not the first row")
        void coalesceSum() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(
                    row("Dept", "A", "Amount", "10"),
                    row("Dept", "A", "Amount", "20"),
                    row("Dept", "A", "Amount", "30")));
            QueryExecutor ex = new QueryExecutor(
                    soql -> new SalesforceResultSet(List.of("Dept", "Amount"), data));
            ResultSet rs = ex.execute(parse(
                    "SELECT Dept, COALESCE(SUM(Amount), 0) FROM T GROUP BY Dept"));
            assertTrue(rs.next());
            assertEquals("60", rs.getString(2)); // 10+20+30, not the first row's 10
            assertFalse(rs.next());
        }

        @Test
        @DisplayName("CAST(SUM(x) AS INTEGER) with no GROUP BY yields exactly one row")
        void castSumNoGroupBy() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(
                    row("Amount", "1.5"), row("Amount", "2.5"), row("Amount", "1")));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Amount"), data));
            ResultSet rs = ex.execute(parse("SELECT CAST(SUM(Amount) AS INTEGER) FROM T"));
            assertTrue(rs.next());
            assertEquals("5", rs.getString(1)); // 1.5+2.5+1 = 5.0 -> 5
            assertFalse(rs.next());             // one aggregate row, not one per input row
        }

        @Test
        @DisplayName("HAVING NOT (COUNT(*) > 2) filters groups by aggregate")
        void havingNotAggregate() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(
                    row("Industry", "Tech"), row("Industry", "Tech"), row("Industry", "Tech"),
                    row("Industry", "Finance")));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Industry"), data));
            ResultSet rs = ex.execute(parse(
                    "SELECT Industry FROM Account GROUP BY Industry HAVING NOT (COUNT(*) > 2)"));
            List<String> kept = new ArrayList<>();
            while (rs.next()) kept.add(rs.getString(1));
            assertEquals(List.of("Finance"), kept); // Tech has 3, excluded
        }
    }

    // ───────────────────────────── F23 / F84: IN list ─────────────────────────────

    @Nested
    @DisplayName("F23/F84 IN-list numeric equality and three-valued logic")
    class InList {

        @Test
        @DisplayName("literal numeric IN list matches a string column value (1 matches \"1\")")
        void numericInMatches() throws SQLException {
            SqlAst.InExpr in = new SqlAst.InExpr(col("Quantity"),
                    List.of(num("1"), num("2"), num("3")), false);
            assertEquals(true, QueryExecutor.evaluateExpression(in, row("Quantity", "1")));
            assertEquals(false, QueryExecutor.evaluateExpression(in, row("Quantity", "5")));
        }

        @Test
        @DisplayName("NOT IN (value, NULL) with no match is UNKNOWN, not TRUE")
        void notInWithNullUnknown() throws SQLException {
            SqlAst.InExpr in = new SqlAst.InExpr(col("Status"),
                    List.of(str("Open"), new SqlAst.Literal(null, SqlAst.LiteralType.NULL)), true);
            // Status='Closed' matches neither 'Open' nor NULL -> UNKNOWN -> null (row excluded).
            assertNull(QueryExecutor.evaluateExpression(in, row("Status", "Closed")));
        }

        @Test
        @DisplayName("IN (value, NULL) with a real match is TRUE")
        void inWithNullMatch() throws SQLException {
            SqlAst.InExpr in = new SqlAst.InExpr(col("Status"),
                    List.of(str("Closed"), new SqlAst.Literal(null, SqlAst.LiteralType.NULL)), false);
            assertEquals(true, QueryExecutor.evaluateExpression(in, row("Status", "Closed")));
        }
    }

    // ───────────────────────────── F52: join output cap ─────────────────────────────

    @Nested
    @DisplayName("F52 join output size cap")
    class JoinCap {

        @Test
        @DisplayName("CROSS join exceeding MAX_CLIENT_SIDE_ROWS fails loudly")
        void crossJoinCapped() {
            List<Map<String, String>> left = new ArrayList<>();
            for (int i = 0; i < 300; i++) left.add(row("a.Id", String.valueOf(i)));
            List<Map<String, String>> right = new ArrayList<>();
            for (int i = 0; i < 200; i++) right.add(row("b.Id", String.valueOf(i)));
            // 300 * 200 = 60_000 > 50_000 cap
            assertThrows(SQLException.class, () -> QueryExecutor.performJoin(
                    left, right, SqlAst.JoinType.CROSS, null));
        }
    }

    // ───────────────────────────── F53: simple CASE / NULLIF ─────────────────────────────

    @Nested
    @DisplayName("F53 simple CASE and NULLIF numeric equality")
    class CaseNullif {

        @Test
        @DisplayName("simple CASE Quantity WHEN 1 matches a \"1\" column value")
        void simpleCaseNumeric() throws SQLException {
            SqlAst.CaseExpr caseExpr = new SqlAst.CaseExpr(
                    col("Quantity"),
                    List.of(new SqlAst.WhenClause(num("1"), str("one"))),
                    str("other"));
            assertEquals("one", QueryExecutor.evaluateExpression(caseExpr, row("Quantity", "1")));
            assertEquals("other", QueryExecutor.evaluateExpression(caseExpr, row("Quantity", "2")));
        }

        @Test
        @DisplayName("simple CASE never matches on NULL operand")
        void simpleCaseNullNeverMatches() throws SQLException {
            SqlAst.CaseExpr caseExpr = new SqlAst.CaseExpr(
                    col("X"),
                    List.of(new SqlAst.WhenClause(new SqlAst.Literal(null, SqlAst.LiteralType.NULL), str("hit"))),
                    str("miss"));
            assertEquals("miss", QueryExecutor.evaluateExpression(caseExpr, nullRow("X")));
        }

        @Test
        @DisplayName("NULLIF(Amount, 0) nullifies a \"0\" column value")
        void nullifNumeric() throws SQLException {
            SqlAst.FunctionCall nullif = new SqlAst.FunctionCall(
                    "NULLIF", List.of(col("Amount"), num("0")), false);
            assertNull(QueryExecutor.evaluateExpression(nullif, row("Amount", "0")));
            assertEquals("5", QueryExecutor.evaluateExpression(nullif, row("Amount", "5")));
        }
    }

    // ───────────────────────────── F54: SUM of empty / all-NULL ─────────────────────────────

    @Nested
    @DisplayName("F54 SUM over empty or all-NULL group is NULL")
    class SumNull {

        @Test
        @DisplayName("SUM of an all-NULL column returns NULL, not 0")
        void sumAllNull() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>(List.of(nullRow("Amount"), nullRow("Amount")));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Amount"), data));
            ResultSet rs = ex.execute(parse("SELECT SUM(Amount) FROM Account"));
            assertTrue(rs.next());
            assertNull(rs.getString(1));
            assertFalse(rs.next());
        }

        @Test
        @DisplayName("SUM over zero rows returns NULL")
        void sumEmpty() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>();
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Amount"), data));
            ResultSet rs = ex.execute(parse("SELECT SUM(Amount) FROM Account"));
            assertTrue(rs.next());
            assertNull(rs.getString(1));
        }
    }

    // ───────────────────────────── F55 / F56: set operations ─────────────────────────────

    @Nested
    @DisplayName("F55/F56 set-operation column alignment and dedup")
    class SetOps {

        private QueryExecutor branchedExecutor(String rightMarker,
                                               List<String> leftCols, List<Map<String, String>> leftData,
                                               List<String> rightCols, List<Map<String, String>> rightData) {
            return new QueryExecutor(soql -> soql.contains(rightMarker)
                    ? new SalesforceResultSet(rightCols, rightData)
                    : new SalesforceResultSet(leftCols, leftData));
        }

        @Test
        @DisplayName("UNION aligns branches by position even when column names differ")
        void unionByPosition() throws SQLException {
            QueryExecutor ex = branchedExecutor("Contact",
                    List.of("Name"), new ArrayList<>(List.of(row("Name", "Alice"), row("Name", "Bob"))),
                    List.of("FirstName"), new ArrayList<>(List.of(row("FirstName", "Carol"))));
            ResultSet rs = ex.execute(parse("SELECT Name FROM Account UNION SELECT FirstName FROM Contact"));
            int count = 0;
            List<String> names = new ArrayList<>();
            while (rs.next()) { names.add(rs.getString("Name")); count++; }
            assertEquals(3, count);
            assertTrue(names.containsAll(List.of("Alice", "Bob", "Carol")));
        }

        @Test
        @DisplayName("INTERSECT deduplicates its output")
        void intersectDedup() throws SQLException {
            QueryExecutor ex = branchedExecutor("Lead",
                    List.of("Industry"), new ArrayList<>(List.of(
                            row("Industry", "Tech"), row("Industry", "Tech"), row("Industry", "Tech"))),
                    List.of("Industry"), new ArrayList<>(List.of(row("Industry", "Tech"))));
            ResultSet rs = ex.execute(parse("SELECT Industry FROM Account INTERSECT SELECT Industry FROM Lead"));
            int count = 0;
            while (rs.next()) count++;
            assertEquals(1, count); // 3 Tech rows collapse to one
        }

        @Test
        @DisplayName("EXCEPT deduplicates its output")
        void exceptDedup() throws SQLException {
            QueryExecutor ex = branchedExecutor("Lead",
                    List.of("Industry"), new ArrayList<>(List.of(
                            row("Industry", "Tech"), row("Industry", "Tech"), row("Industry", "Finance"))),
                    List.of("Industry"), new ArrayList<>(List.of(row("Industry", "Finance"))));
            ResultSet rs = ex.execute(parse("SELECT Industry FROM Account EXCEPT SELECT Industry FROM Lead"));
            int count = 0;
            while (rs.next()) count++;
            assertEquals(1, count); // two Tech rows collapse to one; Finance removed
        }

        @Test
        @DisplayName("F63: trailing ORDER BY + LIMIT after a UNION apply to the whole combined result")
        void trailingOrderByLimitAppliesToWholeUnion() throws SQLException {
            // Left branch out of order; right branch adds more. A trailing ORDER BY Name LIMIT 2
            // must sort the COMBINED, de-duplicated result and take the global top-2 — not just the
            // last branch (the pre-F63 bug) and not drop the clause (the post-parser-fix regression).
            QueryExecutor ex = branchedExecutor("Contact",
                    List.of("Name"), new ArrayList<>(List.of(
                            row("Name", "Dave"), row("Name", "Bob"))),
                    List.of("Name"), new ArrayList<>(List.of(
                            row("Name", "Alice"), row("Name", "Carol"))));
            ResultSet rs = ex.execute(parse(
                    "SELECT Name FROM Account UNION SELECT Name FROM Contact ORDER BY Name LIMIT 2"));
            List<String> names = new ArrayList<>();
            while (rs.next()) names.add(rs.getString("Name"));
            assertEquals(List.of("Alice", "Bob"), names); // global sort across both branches, then LIMIT 2
        }
    }

    // ───────────────────────────── F85: whole-double formatting ─────────────────────────────

    @Nested
    @DisplayName("F85 formatValue does not saturate out-of-long-range doubles")
    class FormatLarge {

        @Test
        @DisplayName("1e20 formats as its real integer, not Long.MAX_VALUE")
        void largeWholeDouble() {
            assertEquals("100000000000000000000", QueryExecutor.formatValue(1e20));
        }

        @Test
        @DisplayName("in-range whole doubles still narrow to long")
        void inRangeStillWorks() {
            assertEquals("5", QueryExecutor.formatValue(5.0));
            assertEquals("-42", QueryExecutor.formatValue(-42.0));
        }
    }
}
