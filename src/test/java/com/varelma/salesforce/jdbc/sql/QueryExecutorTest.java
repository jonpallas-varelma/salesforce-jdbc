package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the client-side QueryExecutor.
 * Tests expression evaluation, JOIN logic, set operations, DISTINCT, and ORDER BY
 * using in-memory data (no Salesforce connection required).
 */
class QueryExecutorTest {

    // ═══════════════════════════════════════════════════════════════════
    // Helper: build a row map
    // ═══════════════════════════════════════════════════════════════════

    private static Map<String, String> row(String... kvPairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < kvPairs.length; i += 2) {
            map.put(kvPairs[i], kvPairs[i + 1]);
        }
        return map;
    }

    private static Map<String, String> rowWithNulls(Object... kvPairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < kvPairs.length; i += 2) {
            map.put((String) kvPairs[i], kvPairs[i + 1] != null ? kvPairs[i + 1].toString() : null);
        }
        return map;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Expression evaluation
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Expression evaluation")
    class ExpressionEval {

        @Test
        @DisplayName("string literal")
        void stringLiteral() throws SQLException {
            SqlAst.Literal expr = new SqlAst.Literal("hello", SqlAst.LiteralType.STRING);
            assertEquals("hello", QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("number literal")
        void numberLiteral() throws SQLException {
            SqlAst.Literal expr = new SqlAst.Literal("42", SqlAst.LiteralType.NUMBER);
            assertEquals(42.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("boolean literal")
        void booleanLiteral() throws SQLException {
            SqlAst.Literal t = new SqlAst.Literal("true", SqlAst.LiteralType.BOOLEAN);
            SqlAst.Literal f = new SqlAst.Literal("false", SqlAst.LiteralType.BOOLEAN);
            assertEquals(true, QueryExecutor.evaluateExpression(t, Map.of()));
            assertEquals(false, QueryExecutor.evaluateExpression(f, Map.of()));
        }

        @Test
        @DisplayName("null literal")
        void nullLiteral() throws SQLException {
            SqlAst.Literal expr = new SqlAst.Literal(null, SqlAst.LiteralType.NULL);
            assertNull(QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("column reference")
        void columnRef() throws SQLException {
            SqlAst.ColumnRef expr = new SqlAst.ColumnRef(null, "Name");
            assertEquals("Acme", QueryExecutor.evaluateExpression(expr, row("Name", "Acme")));
        }

        @Test
        @DisplayName("qualified column reference (table.column)")
        void qualifiedColumnRef() throws SQLException {
            SqlAst.ColumnRef expr = new SqlAst.ColumnRef("a", "Name");
            assertEquals("Acme", QueryExecutor.evaluateExpression(expr, row("a.Name", "Acme")));
        }

        @Test
        @DisplayName("arithmetic: addition")
        void addition() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("10", SqlAst.LiteralType.NUMBER),
                    "+",
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER));
            assertEquals(15.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("arithmetic: subtraction")
        void subtraction() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("10", SqlAst.LiteralType.NUMBER), "-",
                    new SqlAst.Literal("3", SqlAst.LiteralType.NUMBER));
            assertEquals(7.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("arithmetic: multiplication")
        void multiplication() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("6", SqlAst.LiteralType.NUMBER), "*",
                    new SqlAst.Literal("7", SqlAst.LiteralType.NUMBER));
            assertEquals(42.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("arithmetic: division")
        void division() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("15", SqlAst.LiteralType.NUMBER), "/",
                    new SqlAst.Literal("3", SqlAst.LiteralType.NUMBER));
            assertEquals(5.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("division by zero returns null")
        void divisionByZero() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("10", SqlAst.LiteralType.NUMBER), "/",
                    new SqlAst.Literal("0", SqlAst.LiteralType.NUMBER));
            assertNull(QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("string concatenation (||)")
        void concat() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "First"),
                    "||",
                    new SqlAst.ColumnRef(null, "Last"));
            assertEquals("JohnSmith", QueryExecutor.evaluateExpression(expr,
                    row("First", "John", "Last", "Smith")));
        }

        @Test
        @DisplayName("concat with space")
        void concatWithSpace() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.BinaryExpr(
                            new SqlAst.ColumnRef(null, "First"),
                            "||",
                            new SqlAst.Literal(" ", SqlAst.LiteralType.STRING)),
                    "||",
                    new SqlAst.ColumnRef(null, "Last"));
            assertEquals("John Smith", QueryExecutor.evaluateExpression(expr,
                    row("First", "John", "Last", "Smith")));
        }

        @Test
        @DisplayName("comparison: equals")
        void equalsOp() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "X"), "=",
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER));
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("X", "5")));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("X", "3")));
        }

        @Test
        @DisplayName("comparison: not equals")
        void notEquals() throws SQLException {
            SqlAst.BinaryExpr expr = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "X"), "<>",
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("X", "5")));
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("X", "3")));
        }

        @Test
        @DisplayName("comparison: less than / greater than")
        void ltGt() throws SQLException {
            SqlAst.BinaryExpr lt = new SqlAst.BinaryExpr(
                    new SqlAst.ColumnRef(null, "X"), "<",
                    new SqlAst.Literal("10", SqlAst.LiteralType.NUMBER));
            assertEquals(true, QueryExecutor.evaluateExpression(lt, row("X", "5")));
            assertEquals(false, QueryExecutor.evaluateExpression(lt, row("X", "15")));
        }

        @Test
        @DisplayName("logical AND / OR")
        void logicalAndOr() throws SQLException {
            SqlAst.BinaryExpr andExpr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("true", SqlAst.LiteralType.BOOLEAN), "AND",
                    new SqlAst.Literal("false", SqlAst.LiteralType.BOOLEAN));
            assertEquals(false, QueryExecutor.evaluateExpression(andExpr, Map.of()));

            SqlAst.BinaryExpr orExpr = new SqlAst.BinaryExpr(
                    new SqlAst.Literal("true", SqlAst.LiteralType.BOOLEAN), "OR",
                    new SqlAst.Literal("false", SqlAst.LiteralType.BOOLEAN));
            assertEquals(true, QueryExecutor.evaluateExpression(orExpr, Map.of()));
        }

        @Test
        @DisplayName("NOT expression")
        void notExpr() throws SQLException {
            SqlAst.UnaryExpr expr = new SqlAst.UnaryExpr("NOT",
                    new SqlAst.Literal("true", SqlAst.LiteralType.BOOLEAN));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("unary minus")
        void unaryMinus() throws SQLException {
            SqlAst.UnaryExpr expr = new SqlAst.UnaryExpr("-",
                    new SqlAst.Literal("42", SqlAst.LiteralType.NUMBER));
            assertEquals(-42.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("IS NULL / IS NOT NULL")
        void isNull() throws SQLException {
            SqlAst.IsNullExpr isNull = new SqlAst.IsNullExpr(
                    new SqlAst.ColumnRef(null, "X"), false);
            assertEquals(true, QueryExecutor.evaluateExpression(isNull,
                    rowWithNulls("X", null)));
            assertEquals(false, QueryExecutor.evaluateExpression(isNull,
                    row("X", "value")));

            SqlAst.IsNullExpr isNotNull = new SqlAst.IsNullExpr(
                    new SqlAst.ColumnRef(null, "X"), true);
            assertEquals(false, QueryExecutor.evaluateExpression(isNotNull,
                    rowWithNulls("X", null)));
            assertEquals(true, QueryExecutor.evaluateExpression(isNotNull,
                    row("X", "value")));
        }

        @Test
        @DisplayName("BETWEEN expression")
        void between() throws SQLException {
            SqlAst.BetweenExpr expr = new SqlAst.BetweenExpr(
                    new SqlAst.ColumnRef(null, "X"),
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER),
                    new SqlAst.Literal("15", SqlAst.LiteralType.NUMBER),
                    false);
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("X", "10")));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("X", "20")));
        }

        @Test
        @DisplayName("NOT BETWEEN expression")
        void notBetween() throws SQLException {
            SqlAst.BetweenExpr expr = new SqlAst.BetweenExpr(
                    new SqlAst.ColumnRef(null, "X"),
                    new SqlAst.Literal("5", SqlAst.LiteralType.NUMBER),
                    new SqlAst.Literal("15", SqlAst.LiteralType.NUMBER),
                    true);
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("X", "10")));
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("X", "20")));
        }

        @Test
        @DisplayName("IN expression")
        void inExpr() throws SQLException {
            SqlAst.InExpr expr = new SqlAst.InExpr(
                    new SqlAst.ColumnRef(null, "Industry"),
                    List.of(
                            new SqlAst.Literal("Tech", SqlAst.LiteralType.STRING),
                            new SqlAst.Literal("Finance", SqlAst.LiteralType.STRING)),
                    false);
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("Industry", "Tech")));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("Industry", "Healthcare")));
        }

        @Test
        @DisplayName("NOT IN expression")
        void notInExpr() throws SQLException {
            SqlAst.InExpr expr = new SqlAst.InExpr(
                    new SqlAst.ColumnRef(null, "Industry"),
                    List.of(new SqlAst.Literal("Tech", SqlAst.LiteralType.STRING)),
                    true);
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("Industry", "Tech")));
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("Industry", "Healthcare")));
        }

        @Test
        @DisplayName("parenthesized expression")
        void parenExpr() throws SQLException {
            SqlAst.ParenExpr expr = new SqlAst.ParenExpr(
                    new SqlAst.Literal("99", SqlAst.LiteralType.NUMBER));
            assertEquals(99.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // CASE expression
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("CASE expression")
    class CaseExprTest {

        @Test
        @DisplayName("searched CASE WHEN")
        void searchedCase() throws SQLException {
            SqlAst.CaseExpr expr = new SqlAst.CaseExpr(
                    null,
                    List.of(
                            new SqlAst.WhenClause(
                                    new SqlAst.BinaryExpr(
                                            new SqlAst.ColumnRef(null, "Amount"), ">",
                                            new SqlAst.Literal("100", SqlAst.LiteralType.NUMBER)),
                                    new SqlAst.Literal("Big", SqlAst.LiteralType.STRING)),
                            new SqlAst.WhenClause(
                                    new SqlAst.BinaryExpr(
                                            new SqlAst.ColumnRef(null, "Amount"), ">",
                                            new SqlAst.Literal("50", SqlAst.LiteralType.NUMBER)),
                                    new SqlAst.Literal("Medium", SqlAst.LiteralType.STRING))),
                    new SqlAst.Literal("Small", SqlAst.LiteralType.STRING));

            assertEquals("Big", QueryExecutor.evaluateExpression(expr, row("Amount", "200")));
            assertEquals("Medium", QueryExecutor.evaluateExpression(expr, row("Amount", "75")));
            assertEquals("Small", QueryExecutor.evaluateExpression(expr, row("Amount", "10")));
        }

        @Test
        @DisplayName("simple CASE expr WHEN")
        void simpleCase() throws SQLException {
            SqlAst.CaseExpr expr = new SqlAst.CaseExpr(
                    new SqlAst.ColumnRef(null, "Status"),
                    List.of(
                            new SqlAst.WhenClause(
                                    new SqlAst.Literal("A", SqlAst.LiteralType.STRING),
                                    new SqlAst.Literal("Active", SqlAst.LiteralType.STRING)),
                            new SqlAst.WhenClause(
                                    new SqlAst.Literal("I", SqlAst.LiteralType.STRING),
                                    new SqlAst.Literal("Inactive", SqlAst.LiteralType.STRING))),
                    new SqlAst.Literal("Unknown", SqlAst.LiteralType.STRING));

            assertEquals("Active", QueryExecutor.evaluateExpression(expr, row("Status", "A")));
            assertEquals("Inactive", QueryExecutor.evaluateExpression(expr, row("Status", "I")));
            assertEquals("Unknown", QueryExecutor.evaluateExpression(expr, row("Status", "X")));
        }

        @Test
        @DisplayName("CASE without ELSE returns null")
        void caseNoElse() throws SQLException {
            SqlAst.CaseExpr expr = new SqlAst.CaseExpr(
                    null,
                    List.of(new SqlAst.WhenClause(
                            new SqlAst.Literal("false", SqlAst.LiteralType.BOOLEAN),
                            new SqlAst.Literal("yes", SqlAst.LiteralType.STRING))),
                    null);
            assertNull(QueryExecutor.evaluateExpression(expr, Map.of()));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // CAST expression
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("CAST expression")
    class CastExprTest {

        @Test
        @DisplayName("CAST to INTEGER truncates")
        void castToInteger() throws SQLException {
            SqlAst.CastExpr expr = new SqlAst.CastExpr(
                    new SqlAst.Literal("3.7", SqlAst.LiteralType.NUMBER), "INTEGER");
            assertEquals(3.0, QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("CAST to VARCHAR")
        void castToVarchar() throws SQLException {
            SqlAst.CastExpr expr = new SqlAst.CastExpr(
                    new SqlAst.Literal("42", SqlAst.LiteralType.NUMBER), "VARCHAR");
            assertEquals("42.0", QueryExecutor.evaluateExpression(expr, Map.of()));
        }

        @Test
        @DisplayName("CAST NULL returns null")
        void castNull() throws SQLException {
            SqlAst.CastExpr expr = new SqlAst.CastExpr(
                    new SqlAst.Literal(null, SqlAst.LiteralType.NULL), "INTEGER");
            assertNull(QueryExecutor.evaluateExpression(expr, Map.of()));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JOIN operations
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JOIN operations")
    class JoinTests {

        List<Map<String, String>> accounts = List.of(
                row("a.Id", "001", "a.Name", "Acme", "Id", "001", "Name", "Acme"),
                row("a.Id", "002", "a.Name", "Beta", "Id", "002", "Name", "Beta"),
                row("a.Id", "003", "a.Name", "Gamma", "Id", "003", "Name", "Gamma")
        );

        List<Map<String, String>> contacts = List.of(
                row("c.AccountId", "001", "c.LastName", "Smith", "AccountId", "001", "LastName", "Smith"),
                row("c.AccountId", "001", "c.LastName", "Jones", "AccountId", "001", "LastName", "Jones"),
                row("c.AccountId", "002", "c.LastName", "Brown", "AccountId", "002", "LastName", "Brown"),
                row("c.AccountId", "999", "c.LastName", "Nobody", "AccountId", "999", "LastName", "Nobody")
        );

        SqlAst.Expression joinOn = new SqlAst.BinaryExpr(
                new SqlAst.ColumnRef("c", "AccountId"), "=",
                new SqlAst.ColumnRef("a", "Id"));

        @Test
        @DisplayName("INNER JOIN")
        void innerJoin() throws SQLException {
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.INNER, joinOn);
            // Acme has 2 contacts, Beta has 1, Gamma has 0, Nobody matches nothing
            assertEquals(3, result.size());
            // Check Acme + Smith
            assertTrue(result.stream().anyMatch(r ->
                    "Acme".equals(r.get("a.Name")) && "Smith".equals(r.get("c.LastName"))));
            // Check Acme + Jones
            assertTrue(result.stream().anyMatch(r ->
                    "Acme".equals(r.get("a.Name")) && "Jones".equals(r.get("c.LastName"))));
            // Check Beta + Brown
            assertTrue(result.stream().anyMatch(r ->
                    "Beta".equals(r.get("a.Name")) && "Brown".equals(r.get("c.LastName"))));
        }

        @Test
        @DisplayName("LEFT JOIN preserves unmatched left rows")
        void leftJoin() throws SQLException {
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.LEFT, joinOn);
            // 3 matches + 1 unmatched (Gamma)
            assertEquals(4, result.size());
            // Gamma should have null contact fields
            Map<String, String> gammaRow = result.stream()
                    .filter(r -> "Gamma".equals(r.get("a.Name")))
                    .findFirst().orElseThrow();
            assertNull(gammaRow.get("c.LastName"));
        }

        @Test
        @DisplayName("RIGHT JOIN preserves unmatched right rows")
        void rightJoin() throws SQLException {
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.RIGHT, joinOn);
            // 3 matches + 1 unmatched (Nobody)
            assertEquals(4, result.size());
            Map<String, String> nobodyRow = result.stream()
                    .filter(r -> "Nobody".equals(r.get("c.LastName")))
                    .findFirst().orElseThrow();
            assertNull(nobodyRow.get("a.Name"));
        }

        @Test
        @DisplayName("FULL JOIN preserves both unmatched sides")
        void fullJoin() throws SQLException {
            List<Map<String, String>> result = QueryExecutor.performJoin(
                    accounts, contacts, SqlAst.JoinType.FULL, joinOn);
            // 3 matches + 1 unmatched left (Gamma) + 1 unmatched right (Nobody)
            assertEquals(5, result.size());
        }

        @Test
        @DisplayName("CROSS JOIN produces cartesian product")
        void crossJoin() throws SQLException {
            List<Map<String, String>> small = List.of(
                    row("a.Id", "1"), row("a.Id", "2"));
            List<Map<String, String>> other = List.of(
                    row("b.Id", "A"), row("b.Id", "B"), row("b.Id", "C"));

            List<Map<String, String>> result = QueryExecutor.performJoin(
                    small, other, SqlAst.JoinType.CROSS, null);
            assertEquals(6, result.size()); // 2 × 3
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Set operations (UNION, INTERSECT, EXCEPT)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Set operations")
    class SetOperationTests {

        @Test
        @DisplayName("UNION ALL combines all rows")
        void unionAll() {
            List<Map<String, String>> left = new ArrayList<>(List.of(
                    row("Name", "Alice"), row("Name", "Bob")));
            List<Map<String, String>> right = new ArrayList<>(List.of(
                    row("Name", "Bob"), row("Name", "Carol")));

            List<Map<String, String>> combined = new ArrayList<>(left);
            combined.addAll(right);
            assertEquals(4, combined.size());
        }

        @Test
        @DisplayName("UNION removes duplicates")
        void unionDistinct() {
            List<Map<String, String>> combined = new ArrayList<>(List.of(
                    row("Name", "Alice"), row("Name", "Bob"),
                    row("Name", "Bob"), row("Name", "Carol")));
            List<String> columns = List.of("Name");

            List<Map<String, String>> result = QueryExecutor.removeDuplicates(combined, columns);
            assertEquals(3, result.size());
        }

        @Test
        @DisplayName("INTERSECT keeps common rows")
        void intersect() {
            List<Map<String, String>> left = List.of(
                    row("Name", "Alice"), row("Name", "Bob"), row("Name", "Carol"));
            List<Map<String, String>> right = List.of(
                    row("Name", "Bob"), row("Name", "Carol"), row("Name", "Dave"));
            List<String> columns = List.of("Name");

            Set<String> rightKeys = new LinkedHashSet<>();
            for (Map<String, String> r : right) rightKeys.add(QueryExecutor.rowKey(r, columns));

            List<Map<String, String>> result = new ArrayList<>();
            for (Map<String, String> r : left) {
                if (rightKeys.contains(QueryExecutor.rowKey(r, columns))) result.add(r);
            }

            assertEquals(2, result.size());
            assertEquals("Bob", result.get(0).get("Name"));
            assertEquals("Carol", result.get(1).get("Name"));
        }

        @Test
        @DisplayName("EXCEPT keeps rows only in left")
        void except() {
            List<Map<String, String>> left = List.of(
                    row("Name", "Alice"), row("Name", "Bob"), row("Name", "Carol"));
            List<Map<String, String>> right = List.of(
                    row("Name", "Bob"), row("Name", "Carol"));
            List<String> columns = List.of("Name");

            Set<String> rightKeys = new LinkedHashSet<>();
            for (Map<String, String> r : right) rightKeys.add(QueryExecutor.rowKey(r, columns));

            List<Map<String, String>> result = new ArrayList<>();
            for (Map<String, String> r : left) {
                if (!rightKeys.contains(QueryExecutor.rowKey(r, columns))) result.add(r);
            }

            assertEquals(1, result.size());
            assertEquals("Alice", result.get(0).get("Name"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DISTINCT
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("DISTINCT")
    class DistinctTests {

        @Test
        @DisplayName("removes duplicate rows")
        void distinct() {
            List<Map<String, String>> rows = new ArrayList<>(List.of(
                    row("Name", "Alice", "City", "NYC"),
                    row("Name", "Bob", "City", "LA"),
                    row("Name", "Alice", "City", "NYC"),
                    row("Name", "Bob", "City", "LA"),
                    row("Name", "Carol", "City", "NYC")));
            List<String> columns = List.of("Name", "City");

            List<Map<String, String>> result = QueryExecutor.removeDuplicates(rows, columns);
            assertEquals(3, result.size());
        }

        @Test
        @DisplayName("preserves order of first occurrence")
        void distinctOrder() {
            List<Map<String, String>> rows = new ArrayList<>(List.of(
                    row("X", "B"), row("X", "A"), row("X", "B"), row("X", "A")));
            List<Map<String, String>> result = QueryExecutor.removeDuplicates(rows, List.of("X"));
            assertEquals(2, result.size());
            assertEquals("B", result.get(0).get("X"));
            assertEquals("A", result.get(1).get("X"));
        }

        @Test
        @DisplayName("handles null values in dedup")
        void distinctWithNulls() {
            List<Map<String, String>> rows = new ArrayList<>(List.of(
                    rowWithNulls("X", null),
                    rowWithNulls("X", null),
                    row("X", "val")));
            List<Map<String, String>> result = QueryExecutor.removeDuplicates(rows, List.of("X"));
            assertEquals(2, result.size());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ORDER BY (via compareValues)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Value comparison")
    class CompareTests {

        @Test
        @DisplayName("numeric comparison")
        void numeric() {
            assertTrue(QueryExecutor.compareValues("5", "10") < 0);
            assertTrue(QueryExecutor.compareValues("10", "5") > 0);
            assertEquals(0, QueryExecutor.compareValues("5", "5"));
        }

        @Test
        @DisplayName("string comparison for non-numeric")
        void stringCompare() {
            assertTrue(QueryExecutor.compareValues("apple", "banana") < 0);
            assertTrue(QueryExecutor.compareValues("banana", "apple") > 0);
            assertEquals(0, QueryExecutor.compareValues("same", "same"));
        }

        @Test
        @DisplayName("null handling in comparison")
        void nullCompare() {
            assertTrue(QueryExecutor.compareValues(null, "5") < 0);
            assertTrue(QueryExecutor.compareValues("5", null) > 0);
            assertEquals(0, QueryExecutor.compareValues(null, null));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // formatValue
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("formatValue")
    class FormatTests {

        @Test
        @DisplayName("integer doubles formatted without decimal")
        void integerDouble() {
            assertEquals("5", QueryExecutor.formatValue(5.0));
            assertEquals("42", QueryExecutor.formatValue(42.0));
            assertEquals("0", QueryExecutor.formatValue(0.0));
        }

        @Test
        @DisplayName("fractional doubles keep decimal")
        void fractionalDouble() {
            assertEquals("3.14", QueryExecutor.formatValue(3.14));
        }

        @Test
        @DisplayName("boolean formatted as string")
        void boolFormatted() {
            assertEquals("true", QueryExecutor.formatValue(true));
            assertEquals("false", QueryExecutor.formatValue(false));
        }

        @Test
        @DisplayName("string passed through")
        void stringFormatted() {
            assertEquals("hello", QueryExecutor.formatValue("hello"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // LIKE expression
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("LIKE expression")
    class LikeTests {

        @Test
        @DisplayName("LIKE with % wildcard")
        void likePercent() throws SQLException {
            SqlAst.LikeExpr expr = new SqlAst.LikeExpr(
                    new SqlAst.ColumnRef(null, "Name"),
                    new SqlAst.Literal("%Corp%", SqlAst.LiteralType.STRING),
                    false);
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("Name", "Acme Corp Inc")));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("Name", "Acme Inc")));
        }

        @Test
        @DisplayName("LIKE with _ wildcard")
        void likeUnderscore() throws SQLException {
            SqlAst.LikeExpr expr = new SqlAst.LikeExpr(
                    new SqlAst.ColumnRef(null, "Code"),
                    new SqlAst.Literal("A_C", SqlAst.LiteralType.STRING),
                    false);
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("Code", "ABC")));
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("Code", "ABBC")));
        }

        @Test
        @DisplayName("NOT LIKE")
        void notLike() throws SQLException {
            SqlAst.LikeExpr expr = new SqlAst.LikeExpr(
                    new SqlAst.ColumnRef(null, "Name"),
                    new SqlAst.Literal("%Corp%", SqlAst.LiteralType.STRING),
                    true);
            assertEquals(false, QueryExecutor.evaluateExpression(expr, row("Name", "Acme Corp")));
            assertEquals(true, QueryExecutor.evaluateExpression(expr, row("Name", "Acme Inc")));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Output column naming
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Output column naming")
    class ColumnNaming {

        @Test
        @DisplayName("alias used when present")
        void aliasNaming() {
            List<SqlAst.SelectItem> items = List.of(
                    new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, "Name"), "n"));
            List<String> names = QueryExecutor.resolveOutputColumnNames(items);
            assertEquals(List.of("n"), names);
        }

        @Test
        @DisplayName("column name used when no alias")
        void columnNaming() {
            List<SqlAst.SelectItem> items = List.of(
                    new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, "Name"), null));
            List<String> names = QueryExecutor.resolveOutputColumnNames(items);
            assertEquals(List.of("Name"), names);
        }

        @Test
        @DisplayName("table.column used for qualified ref")
        void qualifiedNaming() {
            List<SqlAst.SelectItem> items = List.of(
                    new SqlAst.ExpressionItem(new SqlAst.ColumnRef("a", "Name"), null));
            List<String> names = QueryExecutor.resolveOutputColumnNames(items);
            assertEquals(List.of("a.Name"), names);
        }

        @Test
        @DisplayName("function name formatted")
        void functionNaming() {
            List<SqlAst.SelectItem> items = List.of(
                    new SqlAst.ExpressionItem(
                            new SqlAst.FunctionCall("COUNT",
                                    List.of(new SqlAst.ColumnRef(null, "Id")), false), null));
            List<String> names = QueryExecutor.resolveOutputColumnNames(items);
            assertEquals(List.of("COUNT(Id)"), names);
        }
    }
}
