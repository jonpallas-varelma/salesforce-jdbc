package com.varelma.salesforce.jdbc.sql;

import com.varelma.salesforce.jdbc.SalesforceResultSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the client-side {@link QueryExecutor} fixes:
 * SQL three-valued NULL logic, LIKE-to-regex metacharacter escaping, and
 * hash-join NULL-key semantics.
 */
@DisplayName("QueryExecutor fixes")
class QueryExecutorFixesTest {

    private static Map<String, String> row(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Nested
    @DisplayName("NULL three-valued logic")
    class NullLogic {

        @Test
        @DisplayName("NULL = NULL is UNKNOWN (null), not false")
        void nullEqualsNull() throws SQLException {
            // Three-valued logic: the comparison itself is UNKNOWN; only the WHERE/ON/HAVING
            // boundary collapses UNKNOWN to false (see whereUnknown below).
            assertNull(QueryExecutor.evaluateBinaryValues("=", null, null));
        }

        @Test
        @DisplayName("NULL = value and value = NULL are UNKNOWN (null)")
        void nullEqualsValue() throws SQLException {
            assertNull(QueryExecutor.evaluateBinaryValues("=", null, "a"));
            assertNull(QueryExecutor.evaluateBinaryValues("=", "a", null));
        }

        @Test
        @DisplayName("NULL <> value is UNKNOWN (null), not true")
        void nullNotEquals() throws SQLException {
            assertNull(QueryExecutor.evaluateBinaryValues("<>", null, "a"));
            assertNull(QueryExecutor.evaluateBinaryValues("!=", "a", null));
            assertNull(QueryExecutor.evaluateBinaryValues("<>", null, null));
        }

        @Test
        @DisplayName("non-null equality still works")
        void nonNullStillWorks() throws SQLException {
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "a", "a"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "1", "1.0"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("<>", "a", "b"));
        }

        @Test
        @DisplayName("WHERE with an UNKNOWN predicate excludes the row")
        void whereUnknown() throws SQLException {
            // x = NULL evaluates to UNKNOWN; toBoolean at the WHERE boundary makes it false.
            SqlAst.Expression expr = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "x"), "=",
                    new SqlAst.Literal(null, SqlAst.LiteralType.NULL));
            assertFalse(QueryExecutor.evaluateBoolean(expr, row("x", "5")));
        }

        @Test
        @DisplayName("NOT (x = 5) with x NULL is UNKNOWN, so WHERE excludes the row")
        void notUnknown() throws SQLException {
            // The classic 3VL bug: x=5 is UNKNOWN when x is NULL, NOT UNKNOWN is UNKNOWN, so the
            // row must NOT be selected. The old collapse-to-false logic wrongly included it.
            Map<String, String> xNull = new LinkedHashMap<>();
            xNull.put("x", null);
            SqlAst.Expression inner = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "x"), "=",
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER));
            SqlAst.Expression notExpr = new SqlAst.UnaryExpr("NOT", inner);
            assertFalse(QueryExecutor.evaluateBoolean(notExpr, xNull));
        }

        @Test
        @DisplayName("Kleene AND/OR: FALSE dominates AND, TRUE dominates OR even with UNKNOWN")
        void kleeneShortCircuit() throws SQLException {
            // FALSE AND UNKNOWN = FALSE
            SqlAst.Expression falseAndUnknown = new SqlAst.BinaryExpr(
                    new SqlAst.BinaryExpr(new SqlAst.Literal("1", SqlAst.LiteralType.NUMBER), "=",
                            new SqlAst.Literal("2", SqlAst.LiteralType.NUMBER)),
                    "AND",
                    new SqlAst.BinaryExpr(new SqlAst.ColumnRef(null, "x"), "=",
                            new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER)));
            Map<String, String> xNull = new LinkedHashMap<>();
            xNull.put("x", null);
            assertFalse(QueryExecutor.evaluateBoolean(falseAndUnknown, xNull));

            // TRUE OR UNKNOWN = TRUE
            SqlAst.Expression trueOrUnknown = new SqlAst.BinaryExpr(
                    new SqlAst.BinaryExpr(new SqlAst.Literal("1", SqlAst.LiteralType.NUMBER), "=",
                            new SqlAst.Literal("1", SqlAst.LiteralType.NUMBER)),
                    "OR",
                    new SqlAst.BinaryExpr(new SqlAst.ColumnRef(null, "x"), "=",
                            new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER)));
            assertTrue(QueryExecutor.evaluateBoolean(trueOrUnknown, xNull));
        }
    }

    @Nested
    @DisplayName("Canonical-number equality (M9)")
    class CanonicalNumber {

        @Test
        @DisplayName("leading-zero codes are not equal as numbers")
        void leadingZeroCodes() throws SQLException {
            // Zip codes / account numbers / external ids must stay distinct.
            assertEquals(false, QueryExecutor.evaluateBinaryValues("=", "01234", "1234"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("<>", "01234", "1234"));
            assertEquals(false, QueryExecutor.evaluateBinaryValues("=", "007", "7"));
        }

        @Test
        @DisplayName("genuine numeric equality still holds")
        void genuineNumbers() throws SQLException {
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "1", "1.0"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "0", "0"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "0.5", "0.50"));
            assertEquals(true, QueryExecutor.evaluateBinaryValues("=", "-3", "-3.0"));
        }

        @Test
        @DisplayName("non-canonical numeric forms compare as strings")
        void nonCanonicalAsString() throws SQLException {
            // scientific notation and surrounding whitespace are not canonical → string compare
            assertEquals(false, QueryExecutor.evaluateBinaryValues("=", "1e3", "1000"));
            assertEquals(false, QueryExecutor.evaluateBinaryValues("=", " 1 ", "1"));
        }

        @Test
        @DisplayName("ORDER BY keeps leading-zero codes as text, not numeric rank")
        void compareLeadingZero() {
            assertTrue(QueryExecutor.compareValues("01234", "1234") != 0); // distinct, not equal
            assertTrue(QueryExecutor.compareValues("5", "10") < 0);        // canonical → numeric
            assertTrue(QueryExecutor.compareValues("apple", "banana") < 0); // text
        }

        @Test
        @DisplayName("DISTINCT/UNION dedup agrees with equality for canonical numbers")
        void distinctNormalizesNumbers() {
            List<Map<String, String>> rows = List.of(
                    Map.of("Amount", "1.0"), Map.of("Amount", "1"), Map.of("Amount", "1."),
                    Map.of("Amount", "01234"), Map.of("Amount", "1234"));
            List<Map<String, String>> deduped =
                    QueryExecutor.removeDuplicates(new ArrayList<>(rows), List.of("Amount"));
            // 1.0 / 1 / 1. collapse to one group; the leading-zero code stays distinct from 1234.
            assertEquals(3, deduped.size());
        }

        @Test
        @DisplayName("GROUP BY groups canonical-equal numbers together")
        void groupByNormalizesNumbers() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>();
            data.add(row("Amount", "1.0"));
            data.add(row("Amount", "1"));
            data.add(row("Amount", "2"));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Amount"), data));
            ResultSet rs = ex.execute(parse("SELECT Amount, COUNT(*) FROM Account GROUP BY Amount"));
            int groups = 0;
            while (rs.next()) groups++;
            assertEquals(2, groups); // {1.0, 1} is one group, {2} another
        }
    }

    @Nested
    @DisplayName("LIKE metacharacter escaping")
    class LikeEscaping {

        private boolean like(String value, String pattern) throws SQLException {
            SqlAst.LikeExpr expr = new SqlAst.LikeExpr(
                    new SqlAst.ColumnRef(null, "V"),
                    new SqlAst.Literal(pattern, SqlAst.LiteralType.STRING),
                    false);
            return (boolean) QueryExecutor.evaluateExpression(expr, row("V", value));
        }

        @Test
        @DisplayName("regex metacharacters in the pattern are matched literally")
        void metacharactersLiteral() throws SQLException {
            // '(' and ')' must be literal, not a regex group.
            assertTrue(like("A(B)C", "A(B)C"));
            assertFalse(like("ABC", "A(B)C"));
            // '.' must be literal, not 'any char'.
            assertTrue(like("a.c", "a.c"));
            assertFalse(like("axc", "a.c"));
        }

        @Test
        @DisplayName("% and _ wildcards still work alongside metacharacters")
        void wildcardsStillWork() throws SQLException {
            assertTrue(like("A(BCD", "A(B%"));     // % = .*
            assertTrue(like("a+b", "a_b"));         // _ = single char, '+' literal
            assertFalse(like("a+bc", "a_b"));
        }
    }

    private static SqlAst.Statement parse(String sql) {
        return new SqlParser(new SqlTokenizer(sql).tokenize()).parse();
    }

    @Nested
    @DisplayName("Aggregates and CAST")
    class Aggregates {

        @Test
        @DisplayName("COUNT(DISTINCT col) counts distinct non-null values")
        void countDistinct() throws SQLException {
            List<Map<String, String>> data = new ArrayList<>();
            data.add(row("Industry", "Tech"));
            data.add(row("Industry", "Tech"));
            data.add(row("Industry", "Finance"));
            Map<String, String> nullRow = new LinkedHashMap<>();
            nullRow.put("Industry", null);
            data.add(nullRow);

            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Industry"), data));
            ResultSet rs = ex.execute(parse("SELECT COUNT(DISTINCT Industry) FROM Account"));
            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1)); // Tech, Finance — duplicate and NULL excluded
            assertFalse(rs.next());
        }

        @Test
        @DisplayName("aggregate without GROUP BY yields exactly one row")
        void aggregateNoGroupBy() throws SQLException {
            List<Map<String, String>> data = List.of(
                    row("Id", "1"), row("Id", "2"), row("Id", "3"));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(List.of("Id"), data));
            ResultSet rs = ex.execute(parse("SELECT COUNT(*) FROM Account"));
            assertTrue(rs.next());
            assertEquals(3, rs.getInt(1));
            assertFalse(rs.next()); // one aggregate row, not one per input row
        }

        @Test
        @DisplayName("CAST to INTEGER uses long, not a 32-bit int that would overflow")
        void castToIntegerNoOverflow() throws SQLException {
            SqlAst.CastExpr expr = new SqlAst.CastExpr(
                    new SqlAst.Literal("3000000000", SqlAst.LiteralType.NUMBER), "INTEGER");
            assertEquals(3.0e9, QueryExecutor.evaluateExpression(expr, Map.of()));
        }
    }

    @Nested
    @DisplayName("Hash join NULL keys")
    class JoinNullKeys {

        @Test
        @DisplayName("rows with NULL join keys do not match each other (INNER)")
        void nullKeysDoNotMatch() throws SQLException {
            List<Map<String, String>> left = List.of(
                    row("a.FK", null, "a.Name", "L1", "FK", null, "Name", "L1"),
                    row("a.FK", "1", "a.Name", "L2", "FK", "1", "Name", "L2"));
            List<Map<String, String>> right = List.of(
                    row("b.Id", null, "b.V", "R1", "Id", null, "V", "R1"),
                    row("b.Id", "1", "b.V", "R2", "Id", "1", "V", "R2"));
            SqlAst.Expression on = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef("a", "FK"), "=", new SqlAst.ColumnRef("b", "Id"));

            List<Map<String, String>> result =
                    QueryExecutor.performJoin(left, right, SqlAst.JoinType.INNER, on);

            // Only the FK=1 / Id=1 pair matches; the two NULL-keyed rows must NOT join.
            assertEquals(1, result.size());
            assertEquals("L2", result.get(0).get("a.Name"));
            assertEquals("R2", result.get(0).get("b.V"));
        }
    }

    @Nested
    @DisplayName("Join column namespace (M10)")
    class JoinColumnNamespace {

        @Test
        @DisplayName("unqualified column shared by both tables resolves to the primary (left) table")
        void unqualifiedResolvesToPrimary() throws SQLException {
            // Both Account (a) and Contact (b) have a Name column. An unqualified `Name` must
            // resolve to the driving/left table, not be silently overwritten by the right one.
            List<Map<String, String>> left = List.of(
                    row("a.RefId", "1", "a.Name", "AcctName", "RefId", "1", "Name", "AcctName"));
            List<Map<String, String>> right = List.of(
                    row("b.Id", "1", "b.Name", "ContactName", "Id", "1", "Name", "ContactName"));
            SqlAst.Expression on = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef("a", "RefId"), "=", new SqlAst.ColumnRef("b", "Id"));

            List<Map<String, String>> result =
                    QueryExecutor.performJoin(left, right, SqlAst.JoinType.INNER, on);

            assertEquals(1, result.size());
            Map<String, String> r = result.get(0);
            assertEquals("AcctName", r.get("Name"));        // unqualified -> primary (left)
            assertEquals("AcctName", r.get("a.Name"));      // qualified left still available
            assertEquals("ContactName", r.get("b.Name"));   // qualified right still available
        }

        @Test
        @DisplayName("column present only on the joined (right) table still resolves unqualified")
        void rightOnlyColumnResolves() throws SQLException {
            List<Map<String, String>> left = List.of(
                    row("a.RefId", "1", "a.Name", "AcctName", "RefId", "1", "Name", "AcctName"));
            List<Map<String, String>> right = List.of(
                    row("b.Id", "1", "b.Email", "x@y.com", "Id", "1", "Email", "x@y.com"));
            SqlAst.Expression on = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef("a", "RefId"), "=", new SqlAst.ColumnRef("b", "Id"));

            List<Map<String, String>> result =
                    QueryExecutor.performJoin(left, right, SqlAst.JoinType.INNER, on);

            assertEquals(1, result.size());
            assertEquals("x@y.com", result.get(0).get("Email")); // no collision -> right value kept
        }
    }

    @Nested
    @DisplayName("SELECT * client-side expansion (M16)")
    class WildcardExpansion {

        @Test
        @DisplayName("client-side SELECT * fetches and returns all described fields, not just Id")
        void selectStarExpands() throws SQLException {
            List<String> fields = List.of("Id", "Name", "Industry");
            List<Map<String, String>> data = new ArrayList<>();
            data.add(row("Id", "1", "Name", "Acme", "Industry", "Tech"));
            data.add(row("Id", "2", "Name", "Beta", "Industry", "Tech"));
            // The field expander supplies the wildcard field list; the runner returns the rows.
            QueryExecutor ex = new QueryExecutor(
                    soql -> new SalesforceResultSet(fields, data),
                    obj -> fields);
            ResultSet rs = ex.execute(parse("SELECT DISTINCT * FROM Account"));
            assertEquals(3, rs.getMetaData().getColumnCount()); // not collapsed to Id-only
            assertTrue(rs.next());
            assertEquals("Acme", rs.getString("Name"));
            assertEquals("Tech", rs.getString("Industry"));
        }

        @Test
        @DisplayName("without an expander, SELECT * falls back to Id-only without crashing")
        void noExpanderFallsBack() throws SQLException {
            List<String> cols = List.of("Id");
            List<Map<String, String>> data = List.of(row("Id", "1"));
            QueryExecutor ex = new QueryExecutor(soql -> new SalesforceResultSet(cols, data));
            ResultSet rs = ex.execute(parse("SELECT DISTINCT * FROM Account"));
            assertTrue(rs.next());
            assertEquals("1", rs.getString("Id"));
        }

        @Test
        @DisplayName("SELECT a.*, c.* keeps overlapping columns distinct via qualified names (M16)")
        void overlappingQualifiedWildcards() throws SQLException {
            QueryExecutor ex = new QueryExecutor(
                    soql -> soql.contains("FROM Account")
                            ? new SalesforceResultSet(List.of("Id", "Name"),
                                    List.of(Map.of("Id", "001", "Name", "Acme")))
                            : new SalesforceResultSet(List.of("Id", "Name", "AccountId"),
                                    List.of(Map.of("Id", "c1", "Name", "Smith", "AccountId", "001"))),
                    obj -> "Account".equals(obj) ? List.of("Id", "Name") : List.of("Id", "Name", "AccountId"));
            ResultSet rs = ex.execute(parse(
                    "SELECT a.*, c.* FROM Account a JOIN Contact c ON c.AccountId = a.Id"));
            java.sql.ResultSetMetaData md = rs.getMetaData();
            List<String> cols = new ArrayList<>();
            for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnName(i));
            assertTrue(cols.contains("a.Id") && cols.contains("c.Id"), "both Id columns present: " + cols);
            assertTrue(rs.next());
            assertEquals("001", rs.getString("a.Id"));
            assertEquals("c1", rs.getString("c.Id")); // not overwritten by a.Id
        }
    }
}
