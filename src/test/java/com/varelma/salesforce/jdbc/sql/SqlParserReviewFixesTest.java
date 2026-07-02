package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the 2026-07 code-review fixes in the SQL front end
 * (SqlParser / SqlAst / SqlTokenizer). Each nested class targets one finding.
 */
class SqlParserReviewFixesTest {

    private SqlAst.Statement parse(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        return new SqlParser(tokens).parse();
    }

    // ─── F26: recursion-depth guard ──────────────────────────────────

    @Nested
    @DisplayName("F26 recursion depth")
    class RecursionDepthTests {

        @Test
        @DisplayName("deeply nested parentheses raise SqlParseException, not StackOverflowError")
        void deeplyNestedParens() {
            StringBuilder sb = new StringBuilder("SELECT * FROM t WHERE x = ");
            int depth = 20_000;
            sb.append("(".repeat(depth));
            sb.append("1");
            sb.append(")".repeat(depth));
            String sql = sb.toString();
            // Must be a catchable SqlParseException — never a StackOverflowError.
            assertThrows(SqlParseException.class, () -> parse(sql));
        }

        @Test
        @DisplayName("deeply chained NOT raises SqlParseException")
        void deeplyChainedNot() {
            StringBuilder sb = new StringBuilder("SELECT * FROM t WHERE ");
            sb.append("NOT ".repeat(5_000));
            sb.append("x = 1");
            assertThrows(SqlParseException.class, () -> parse(sb.toString()));
        }

        @Test
        @DisplayName("modest nesting still parses fine")
        void modestNestingOk() {
            String sql = "SELECT * FROM t WHERE x = ((((1))))";
            assertInstanceOf(SqlAst.SelectStatement.class, parse(sql));
        }
    }

    // ─── F60: INTERSECT binds tighter than UNION ─────────────────────

    @Nested
    @DisplayName("F60 set-operation precedence")
    class SetPrecedenceTests {

        @Test
        @DisplayName("UNION ... INTERSECT groups as UNION(left, INTERSECT(mid, right))")
        void intersectBindsTighterThanUnion() {
            SqlAst.Statement stmt = parse(
                    "SELECT a FROM t1 UNION SELECT a FROM t2 INTERSECT SELECT a FROM t3");
            SqlAst.UnionStatement top = assertInstanceOf(SqlAst.UnionStatement.class, stmt);
            assertEquals(SqlAst.SetOperationType.UNION, top.type());
            // left is the plain t1 SELECT
            assertInstanceOf(SqlAst.SelectStatement.class, top.left());
            // right is the INTERSECT of t2 and t3
            SqlAst.UnionStatement right = assertInstanceOf(SqlAst.UnionStatement.class, top.right());
            assertEquals(SqlAst.SetOperationType.INTERSECT, right.type());
        }

        @Test
        @DisplayName("EXCEPT and UNION remain left-associative at their level")
        void unionExceptLeftAssociative() {
            SqlAst.Statement stmt = parse(
                    "SELECT a FROM t1 UNION SELECT a FROM t2 EXCEPT SELECT a FROM t3");
            SqlAst.UnionStatement top = assertInstanceOf(SqlAst.UnionStatement.class, stmt);
            assertEquals(SqlAst.SetOperationType.EXCEPT, top.type());
            SqlAst.UnionStatement left = assertInstanceOf(SqlAst.UnionStatement.class, top.left());
            assertEquals(SqlAst.SetOperationType.UNION, left.type());
        }
    }

    // ─── F63: trailing ORDER BY / LIMIT bind to the whole set op ──────

    @Nested
    @DisplayName("F63 trailing clauses on set operations")
    class TrailingClauseTests {

        @Test
        @DisplayName("ORDER BY / LIMIT after UNION attach to the UnionStatement, not the last branch")
        void trailingClausesHoistedToUnion() {
            SqlAst.Statement stmt = parse(
                    "SELECT Name FROM Account UNION SELECT Name FROM Lead ORDER BY Name LIMIT 10");
            SqlAst.UnionStatement union = assertInstanceOf(SqlAst.UnionStatement.class, stmt);
            assertNotNull(union.orderBy(), "ORDER BY should live on the union");
            assertEquals(1, union.orderBy().size());
            assertEquals(10, union.limit());

            // The right branch must NOT carry the trailing clauses anymore.
            SqlAst.SelectStatement right = assertInstanceOf(SqlAst.SelectStatement.class, union.right());
            assertNull(right.orderBy());
            assertNull(right.limit());
        }

        @Test
        @DisplayName("plain SELECT still carries its own ORDER BY / LIMIT / OFFSET")
        void plainSelectKeepsTrailingClauses() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account ORDER BY Name LIMIT 5 OFFSET 2");
            assertNotNull(sel.orderBy());
            assertEquals(5, sel.limit());
            assertEquals(2, sel.offset());
        }
    }

    // ─── F62: CAST type parameters are bounds-checked ────────────────

    @Nested
    @DisplayName("F62 CAST type parameter parsing")
    class CastParamTests {

        @Test
        @DisplayName("truncated CAST type raises SqlParseException, not IndexOutOfBounds")
        void truncatedCast() {
            assertThrows(SqlParseException.class, () -> parse("SELECT CAST(a AS VARCHAR("));
        }

        @Test
        @DisplayName("non-numeric CAST length raises SqlParseException")
        void nonNumericCastLength() {
            assertThrows(SqlParseException.class, () -> parse("SELECT CAST(a AS VARCHAR(foo))"));
        }

        @Test
        @DisplayName("non-numeric CAST scale raises SqlParseException")
        void nonNumericCastScale() {
            assertThrows(SqlParseException.class, () -> parse("SELECT CAST(a AS DECIMAL(10,x))"));
        }

        @Test
        @DisplayName("well-formed CAST with length and scale still parses")
        void wellFormedCast() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT CAST(a AS DECIMAL(10,2)) FROM t");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.CastExpr cast = (SqlAst.CastExpr) item.expr();
            assertEquals("DECIMAL(10,2)", cast.targetType());
        }
    }

    // ─── F64: high-precision decimals preserved via BigDecimal ───────

    @Nested
    @DisplayName("F64 decimal precision")
    class DecimalPrecisionTests {

        private SqlAst.Literal numericLiteral(String sql) {
            SqlAst.UpdateStatement upd = (SqlAst.UpdateStatement) parse(sql);
            return (SqlAst.Literal) upd.setClauses().get(0).value();
        }

        @Test
        @DisplayName("18-digit currency literal is preserved exactly as BigDecimal")
        void highPrecisionPreserved() {
            SqlAst.Literal lit = numericLiteral(
                    "UPDATE Account SET AnnualRevenue = 92233720368547758.08 WHERE Id = 'x'");
            assertEquals(SqlAst.LiteralType.NUMBER, lit.type());
            assertInstanceOf(BigDecimal.class, lit.value());
            assertEquals(0, new BigDecimal("92233720368547758.08").compareTo((BigDecimal) lit.value()));
            // And it must NOT render in scientific notation.
            assertEquals("92233720368547758.08", lit.value().toString());
        }

        @Test
        @DisplayName("ordinary short decimal keeps its historical Double representation")
        void ordinaryDecimalStaysDouble() {
            SqlAst.Literal lit = numericLiteral(
                    "UPDATE Account SET Rate = 42.5 WHERE Id = 'x'");
            assertEquals(42.5, lit.value());
        }
    }

    // ─── F61: standard-object keywords usable as identifiers ─────────

    @Nested
    @DisplayName("F61 keyword objects/fields")
    class KeywordIdentifierTests {

        @Test
        @DisplayName("FROM Order / Case / Group parse as table references")
        void standardObjectsAsTables() {
            assertEquals("Order",
                    ((SqlAst.SelectStatement) parse("SELECT Id FROM Order")).from().primary().table());
            assertEquals("Case",
                    ((SqlAst.SelectStatement) parse("SELECT Id FROM Case")).from().primary().table());
            assertEquals("Group",
                    ((SqlAst.SelectStatement) parse("SELECT Id FROM Group")).from().primary().table());
        }

        @Test
        @DisplayName("keyword-named column (Date) usable in the SELECT list")
        void keywordColumnInSelectList() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT Date FROM Task");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.ColumnRef col = (SqlAst.ColumnRef) item.expr();
            assertEquals("Date", col.column());
        }
    }

    // ─── F87: Locale.ROOT case-folding of function/type names ────────

    @Nested
    @DisplayName("F87 locale-independent case folding")
    class LocaleTests {

        @Test
        @DisplayName("function name folds to ASCII MIN even on a Turkish default locale")
        void functionNameLocaleRoot() {
            Locale previous = Locale.getDefault();
            try {
                Locale.setDefault(new Locale("tr", "TR"));
                SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT min(Amount) FROM Opportunity");
                SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
                SqlAst.FunctionCall fn = (SqlAst.FunctionCall) item.expr();
                assertEquals("MIN", fn.name());
            } finally {
                Locale.setDefault(previous);
            }
        }

        @Test
        @DisplayName("CREATE TABLE type name folds to ASCII INT on a Turkish default locale")
        void typeNameLocaleRoot() {
            Locale previous = Locale.getDefault();
            try {
                Locale.setDefault(new Locale("tr", "TR"));
                SqlAst.CreateTableStatement ct = (SqlAst.CreateTableStatement) parse("CREATE TABLE t (a int)");
                assertEquals("INT", ct.columns().get(0).dataType());
            } finally {
                Locale.setDefault(previous);
            }
        }
    }
}
