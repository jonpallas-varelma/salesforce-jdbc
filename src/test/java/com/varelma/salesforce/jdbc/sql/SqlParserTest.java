package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the recursive descent SQL parser.
 */
class SqlParserTest {

    private SqlAst.Statement parse(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        return new SqlParser(tokens).parse();
    }

    // ═══════════════════════════════════════════════════════════════════
    // SELECT statements
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("SELECT")
    class SelectTests {

        @Test
        @DisplayName("simple SELECT * FROM table")
        void selectStar() {
            SqlAst.Statement stmt = parse("SELECT * FROM Account");
            assertInstanceOf(SqlAst.SelectStatement.class, stmt);
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) stmt;
            assertEquals(1, sel.columns().size());
            assertInstanceOf(SqlAst.AllColumns.class, sel.columns().get(0));
            assertEquals("Account", sel.from().primary().table());
        }

        @Test
        @DisplayName("SELECT with named columns")
        void selectColumns() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT Name, Industry FROM Account");
            assertEquals(2, sel.columns().size());
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.ColumnRef col = (SqlAst.ColumnRef) item.expr();
            assertEquals("Name", col.column());
        }

        @Test
        @DisplayName("SELECT DISTINCT")
        void selectDistinct() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT DISTINCT Name FROM Account");
            assertTrue(sel.distinct());
        }

        @Test
        @DisplayName("SELECT with column alias")
        void selectAlias() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT Name AS n FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            assertEquals("n", item.alias());
        }

        @Test
        @DisplayName("SELECT with implicit alias")
        void selectImplicitAlias() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT Name n FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            assertEquals("n", item.alias());
        }

        @Test
        @DisplayName("SELECT with table alias")
        void selectTableAlias() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT a.Name FROM Account a");
            assertEquals("a", sel.from().primary().alias());
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.ColumnRef col = (SqlAst.ColumnRef) item.expr();
            assertEquals("a", col.table());
            assertEquals("Name", col.column());
        }

        @Test
        @DisplayName("SELECT t.*")
        void selectTableStar() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT a.* FROM Account a");
            assertInstanceOf(SqlAst.TableAllColumns.class, sel.columns().get(0));
            assertEquals("a", ((SqlAst.TableAllColumns) sel.columns().get(0)).table());
        }

        @Test
        @DisplayName("SELECT with WHERE")
        void selectWhere() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Industry = 'Technology'");
            assertNotNull(sel.where());
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) sel.where();
            assertEquals("=", where.op());
        }

        @Test
        @DisplayName("SELECT with LIMIT and OFFSET")
        void selectLimitOffset() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account LIMIT 10 OFFSET 5");
            assertEquals(10, sel.limit());
            assertEquals(5, sel.offset());
        }

        @Test
        @DisplayName("SELECT with ORDER BY")
        void selectOrderBy() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account ORDER BY Name ASC, Industry DESC");
            assertEquals(2, sel.orderBy().size());
            assertTrue(sel.orderBy().get(0).ascending());
            assertFalse(sel.orderBy().get(1).ascending());
        }

        @Test
        @DisplayName("SELECT with ORDER BY NULLS FIRST/LAST")
        void selectOrderByNulls() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account ORDER BY Name ASC NULLS LAST");
            assertEquals(SqlAst.NullOrder.LAST, sel.orderBy().get(0).nullOrder());
        }

        @Test
        @DisplayName("SELECT with GROUP BY and HAVING")
        void selectGroupByHaving() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Industry, COUNT(Id) FROM Account GROUP BY Industry HAVING COUNT(Id) > 5");
            assertNotNull(sel.groupBy());
            assertEquals(1, sel.groupBy().size());
            assertNotNull(sel.having());
        }

        @Test
        @DisplayName("SELECT with trailing semicolon")
        void selectSemicolon() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT * FROM Account;");
            assertNotNull(sel);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JOIN
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JOIN")
    class JoinTests {

        @Test
        @DisplayName("INNER JOIN")
        void innerJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name, c.LastName FROM Account a INNER JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(1, sel.from().joins().size());
            assertEquals(SqlAst.JoinType.INNER, sel.from().joins().get(0).type());
            assertEquals("Contact", sel.from().joins().get(0).table().table());
            assertEquals("c", sel.from().joins().get(0).table().alias());
        }

        @Test
        @DisplayName("LEFT OUTER JOIN")
        void leftJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a LEFT OUTER JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(SqlAst.JoinType.LEFT, sel.from().joins().get(0).type());
        }

        @Test
        @DisplayName("LEFT JOIN (without OUTER)")
        void leftJoinNoOuter() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a LEFT JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(SqlAst.JoinType.LEFT, sel.from().joins().get(0).type());
        }

        @Test
        @DisplayName("RIGHT JOIN")
        void rightJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a RIGHT JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(SqlAst.JoinType.RIGHT, sel.from().joins().get(0).type());
        }

        @Test
        @DisplayName("FULL OUTER JOIN")
        void fullJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a FULL OUTER JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(SqlAst.JoinType.FULL, sel.from().joins().get(0).type());
        }

        @Test
        @DisplayName("CROSS JOIN")
        void crossJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a CROSS JOIN Contact c");
            assertEquals(SqlAst.JoinType.CROSS, sel.from().joins().get(0).type());
            assertNull(sel.from().joins().get(0).on());
        }

        @Test
        @DisplayName("multiple JOINs")
        void multipleJoins() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a " +
                    "INNER JOIN Contact c ON c.AccountId = a.Id " +
                    "LEFT JOIN Opportunity o ON o.AccountId = a.Id");
            assertEquals(2, sel.from().joins().size());
        }

        @Test
        @DisplayName("implicit INNER JOIN (just JOIN)")
        void implicitInnerJoin() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            assertEquals(SqlAst.JoinType.INNER, sel.from().joins().get(0).type());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // UNION / INTERSECT / EXCEPT
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Set operations")
    class SetOperationTests {

        @Test
        @DisplayName("UNION")
        void union() {
            SqlAst.Statement stmt = parse(
                    "SELECT Name FROM Account UNION SELECT LastName FROM Contact");
            assertInstanceOf(SqlAst.UnionStatement.class, stmt);
            SqlAst.UnionStatement union = (SqlAst.UnionStatement) stmt;
            assertEquals(SqlAst.SetOperationType.UNION, union.type());
            assertFalse(union.all());
        }

        @Test
        @DisplayName("UNION ALL")
        void unionAll() {
            SqlAst.UnionStatement union = (SqlAst.UnionStatement) parse(
                    "SELECT Name FROM Account UNION ALL SELECT LastName FROM Contact");
            assertTrue(union.all());
        }

        @Test
        @DisplayName("INTERSECT")
        void intersect() {
            SqlAst.UnionStatement union = (SqlAst.UnionStatement) parse(
                    "SELECT Name FROM Account INTERSECT SELECT Name FROM Contact");
            assertEquals(SqlAst.SetOperationType.INTERSECT, union.type());
        }

        @Test
        @DisplayName("EXCEPT")
        void except() {
            SqlAst.UnionStatement union = (SqlAst.UnionStatement) parse(
                    "SELECT Name FROM Account EXCEPT SELECT Name FROM Contact");
            assertEquals(SqlAst.SetOperationType.EXCEPT, union.type());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // INSERT
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("INSERT")
    class InsertTests {

        @Test
        @DisplayName("INSERT with VALUES")
        void insertValues() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Account (Name, Industry) VALUES ('Acme', 'Technology')");
            assertEquals("Account", ins.table());
            assertEquals(List.of("Name", "Industry"), ins.columns());
            assertEquals(1, ins.valueRows().size());
            assertEquals(2, ins.valueRows().get(0).size());
            assertNull(ins.selectSource());
        }

        @Test
        @DisplayName("INSERT with multiple value rows")
        void insertMultipleRows() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Account (Name) VALUES ('Acme'), ('Foo')");
            assertEquals(2, ins.valueRows().size());
        }

        @Test
        @DisplayName("INSERT with SELECT")
        void insertSelect() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Contact (LastName) SELECT Name FROM Account");
            assertNull(ins.valueRows());
            assertNotNull(ins.selectSource());
            assertInstanceOf(SqlAst.SelectStatement.class, ins.selectSource());
        }

        @Test
        @DisplayName("INSERT with SELECT ... UNION source (M48)")
        void insertSelectUnion() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Contact (LastName) SELECT Name FROM Account UNION SELECT Name FROM Lead");
            assertNull(ins.valueRows());
            assertInstanceOf(SqlAst.UnionStatement.class, ins.selectSource());
        }

        @Test
        @DisplayName("INSERT with NULL and boolean values")
        void insertMixedTypes() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Account (Name, Active, Notes) VALUES ('Acme', TRUE, NULL)");
            List<SqlAst.Expression> vals = ins.valueRows().get(0);
            assertInstanceOf(SqlAst.Literal.class, vals.get(0));
            assertEquals(SqlAst.LiteralType.STRING, ((SqlAst.Literal) vals.get(0)).type());
            assertEquals(SqlAst.LiteralType.BOOLEAN, ((SqlAst.Literal) vals.get(1)).type());
            assertEquals(SqlAst.LiteralType.NULL, ((SqlAst.Literal) vals.get(2)).type());
        }

        @Test
        @DisplayName("INSERT with numeric values")
        void insertNumeric() {
            SqlAst.InsertStatement ins = (SqlAst.InsertStatement) parse(
                    "INSERT INTO Account (Name, Amount) VALUES ('Acme', 42.5)");
            SqlAst.Literal amount = (SqlAst.Literal) ins.valueRows().get(0).get(1);
            assertEquals(SqlAst.LiteralType.NUMBER, amount.type());
            assertEquals(42.5, amount.value());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // UPDATE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("UPDATE")
    class UpdateTests {

        @Test
        @DisplayName("UPDATE with simple WHERE")
        void updateSimpleWhere() {
            SqlAst.UpdateStatement upd = (SqlAst.UpdateStatement) parse(
                    "UPDATE Account SET Name = 'New Corp' WHERE Id = '001xx'");
            assertEquals("Account", upd.table());
            assertEquals(1, upd.setClauses().size());
            assertEquals("Name", upd.setClauses().get(0).column());
            assertNotNull(upd.where());
        }

        @Test
        @DisplayName("UPDATE with multiple SET clauses")
        void updateMultipleSet() {
            SqlAst.UpdateStatement upd = (SqlAst.UpdateStatement) parse(
                    "UPDATE Account SET Name = 'New', Industry = 'Tech' WHERE Id = '001xx'");
            assertEquals(2, upd.setClauses().size());
        }

        @Test
        @DisplayName("UPDATE with complex WHERE")
        void updateComplexWhere() {
            SqlAst.UpdateStatement upd = (SqlAst.UpdateStatement) parse(
                    "UPDATE Account SET Industry = 'Tech' WHERE Name LIKE '%Corp%' AND Amount > 100");
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) upd.where();
            assertEquals("AND", where.op());
        }

        @Test
        @DisplayName("UPDATE without WHERE")
        void updateNoWhere() {
            SqlAst.UpdateStatement upd = (SqlAst.UpdateStatement) parse(
                    "UPDATE Account SET Active = FALSE");
            assertNull(upd.where());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DELETE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("DELETE")
    class DeleteTests {

        @Test
        @DisplayName("DELETE with simple WHERE")
        void deleteSimpleWhere() {
            SqlAst.DeleteStatement del = (SqlAst.DeleteStatement) parse(
                    "DELETE FROM Account WHERE Id = '001xx'");
            assertEquals("Account", del.table());
            assertNotNull(del.where());
        }

        @Test
        @DisplayName("DELETE with complex WHERE")
        void deleteComplexWhere() {
            SqlAst.DeleteStatement del = (SqlAst.DeleteStatement) parse(
                    "DELETE FROM Account WHERE Name LIKE '%old%' OR Active = FALSE");
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) del.where();
            assertEquals("OR", where.op());
        }

        @Test
        @DisplayName("DELETE without WHERE")
        void deleteNoWhere() {
            SqlAst.DeleteStatement del = (SqlAst.DeleteStatement) parse("DELETE FROM Account");
            assertNull(del.where());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Expressions
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Expressions")
    class ExpressionTests {

        @Test
        @DisplayName("BETWEEN")
        void between() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Amount BETWEEN 100 AND 500");
            assertInstanceOf(SqlAst.BetweenExpr.class, sel.where());
            SqlAst.BetweenExpr between = (SqlAst.BetweenExpr) sel.where();
            assertFalse(between.not());
        }

        @Test
        @DisplayName("NOT BETWEEN")
        void notBetween() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Amount NOT BETWEEN 100 AND 500");
            SqlAst.BetweenExpr between = (SqlAst.BetweenExpr) sel.where();
            assertTrue(between.not());
        }

        @Test
        @DisplayName("IN with values")
        void inValues() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Industry IN ('Tech', 'Finance')");
            assertInstanceOf(SqlAst.InExpr.class, sel.where());
            SqlAst.InExpr in = (SqlAst.InExpr) sel.where();
            assertEquals(2, in.values().size());
        }

        @Test
        @DisplayName("NOT IN")
        void notIn() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Industry NOT IN ('Tech')");
            SqlAst.InExpr in = (SqlAst.InExpr) sel.where();
            assertTrue(in.not());
        }

        @Test
        @DisplayName("IN with subquery")
        void inSubquery() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact)");
            assertInstanceOf(SqlAst.InSubquery.class, sel.where());
        }

        @Test
        @DisplayName("LIKE")
        void like() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Name LIKE '%Corp%'");
            assertInstanceOf(SqlAst.LikeExpr.class, sel.where());
        }

        @Test
        @DisplayName("NOT LIKE")
        void notLike() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Name NOT LIKE '%Corp%'");
            SqlAst.LikeExpr like = (SqlAst.LikeExpr) sel.where();
            assertTrue(like.not());
        }

        @Test
        @DisplayName("IS NULL")
        void isNull() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Notes IS NULL");
            assertInstanceOf(SqlAst.IsNullExpr.class, sel.where());
            assertFalse(((SqlAst.IsNullExpr) sel.where()).not());
        }

        @Test
        @DisplayName("IS NOT NULL")
        void isNotNull() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Notes IS NOT NULL");
            assertTrue(((SqlAst.IsNullExpr) sel.where()).not());
        }

        @Test
        @DisplayName("EXISTS subquery")
        void exists() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE EXISTS (SELECT Id FROM Contact)");
            assertInstanceOf(SqlAst.ExistsExpr.class, sel.where());
            assertFalse(((SqlAst.ExistsExpr) sel.where()).not());
        }

        @Test
        @DisplayName("NOT EXISTS subquery")
        void notExists() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE NOT EXISTS (SELECT Id FROM Contact)");
            assertTrue(((SqlAst.ExistsExpr) sel.where()).not());
        }

        @Test
        @DisplayName("complex AND/OR/NOT")
        void complexLogical() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE (Active = TRUE OR Industry = 'Tech') AND NOT Name LIKE '%test%'");
            SqlAst.BinaryExpr and = (SqlAst.BinaryExpr) sel.where();
            assertEquals("AND", and.op());
            assertInstanceOf(SqlAst.ParenExpr.class, and.left());
        }

        @Test
        @DisplayName("arithmetic in expression")
        void arithmetic() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Amount * 1.1 FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            assertInstanceOf(SqlAst.BinaryExpr.class, item.expr());
        }

        @Test
        @DisplayName("string concatenation")
        void stringConcat() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT FirstName || ' ' || LastName FROM Contact");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            assertInstanceOf(SqlAst.BinaryExpr.class, item.expr());
            SqlAst.BinaryExpr concat = (SqlAst.BinaryExpr) item.expr();
            assertEquals("||", concat.op());
        }

        @Test
        @DisplayName("parameter marker")
        void parameterMarker() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Id = ?");
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) sel.where();
            assertInstanceOf(SqlAst.Parameter.class, where.right());
            assertEquals(1, ((SqlAst.Parameter) where.right()).index());
        }

        @Test
        @DisplayName("multiple parameter markers")
        void multipleParams() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Name = ? AND Industry = ?");
            SqlAst.BinaryExpr and = (SqlAst.BinaryExpr) sel.where();
            SqlAst.BinaryExpr left = (SqlAst.BinaryExpr) and.left();
            SqlAst.BinaryExpr right = (SqlAst.BinaryExpr) and.right();
            assertEquals(1, ((SqlAst.Parameter) left.right()).index());
            assertEquals(2, ((SqlAst.Parameter) right.right()).index());
        }

        @Test
        @DisplayName("unary minus on a column is a UnaryExpr")
        void unaryMinusColumn() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT -Amount FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            assertInstanceOf(SqlAst.UnaryExpr.class, item.expr());
            assertEquals("-", ((SqlAst.UnaryExpr) item.expr()).op());
        }

        @Test
        @DisplayName("unary minus on a numeric literal: literal stays non-negative")
        void unaryMinusNumeric() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse("SELECT -42 FROM Account");
            SqlAst.UnaryExpr unary = (SqlAst.UnaryExpr) ((SqlAst.ExpressionItem) sel.columns().get(0)).expr();
            SqlAst.Literal lit = (SqlAst.Literal) unary.operand();
            assertEquals(42, lit.value()); // sign lives in the UnaryExpr, not the literal token
        }

        @Test
        @DisplayName("unary minus in a WHERE comparison")
        void unaryMinusInComparison() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT * FROM Account WHERE Amount = -100");
            assertInstanceOf(SqlAst.UnaryExpr.class, ((SqlAst.BinaryExpr) sel.where()).right());
        }

        @Test
        @DisplayName("unary minus in BETWEEN bounds")
        void unaryMinusInBetween() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT * FROM Account WHERE Amount BETWEEN -100 AND 100");
            assertInstanceOf(SqlAst.UnaryExpr.class, ((SqlAst.BetweenExpr) sel.where()).low());
        }

        @Test
        @DisplayName("unary minus in an IN list")
        void unaryMinusInList() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT * FROM Account WHERE Amount IN (-10, 5, 20)");
            assertInstanceOf(SqlAst.UnaryExpr.class, ((SqlAst.InExpr) sel.where()).values().get(0));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Functions & CASE/CAST
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Functions & special expressions")
    class FunctionTests {

        @Test
        @DisplayName("COUNT(*)")
        void countStar() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT COUNT(*) FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.FunctionCall func = (SqlAst.FunctionCall) item.expr();
            assertEquals("COUNT", func.name());
            assertEquals(1, func.args().size());
        }

        @Test
        @DisplayName("COUNT(DISTINCT Name)")
        void countDistinct() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT COUNT(DISTINCT Name) FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.FunctionCall func = (SqlAst.FunctionCall) item.expr();
            assertTrue(func.distinct());
        }

        @Test
        @DisplayName("SUM, AVG, MIN, MAX")
        void aggregates() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT SUM(Amount), AVG(Amount), MIN(Amount), MAX(Amount) FROM Opportunity");
            assertEquals(4, sel.columns().size());
            for (SqlAst.SelectItem item : sel.columns()) {
                SqlAst.FunctionCall func = (SqlAst.FunctionCall) ((SqlAst.ExpressionItem) item).expr();
                assertNotNull(func.name());
            }
        }

        @Test
        @DisplayName("user-defined function call")
        void userFunction() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT UPPER(Name) FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.FunctionCall func = (SqlAst.FunctionCall) item.expr();
            assertEquals("UPPER", func.name());
        }

        @Test
        @DisplayName("simple CASE expression")
        void simpleCaseExpr() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT CASE Industry WHEN 'Tech' THEN 'Technology' ELSE 'Other' END FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.CaseExpr caseExpr = (SqlAst.CaseExpr) item.expr();
            assertNotNull(caseExpr.operand());
            assertEquals(1, caseExpr.whens().size());
            assertNotNull(caseExpr.elseExpr());
        }

        @Test
        @DisplayName("searched CASE expression")
        void searchedCaseExpr() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT CASE WHEN Amount > 1000 THEN 'Big' WHEN Amount > 100 THEN 'Medium' ELSE 'Small' END FROM Opportunity");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.CaseExpr caseExpr = (SqlAst.CaseExpr) item.expr();
            assertNull(caseExpr.operand());
            assertEquals(2, caseExpr.whens().size());
        }

        @Test
        @DisplayName("CAST expression")
        void castExpr() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT CAST(Amount AS INTEGER) FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.CastExpr cast = (SqlAst.CastExpr) item.expr();
            assertEquals("INTEGER", cast.targetType());
        }

        @Test
        @DisplayName("nested subquery expression")
        void nestedSubquery() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Amount > (SELECT AVG(Amount) FROM Account)");
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) sel.where();
            assertInstanceOf(SqlAst.SubqueryExpr.class, where.right());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Error cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Error cases")
    class ErrorTests {

        @Test
        @DisplayName("empty SQL throws")
        void emptySQL() {
            assertThrows(SqlParseException.class, () -> parse(""));
        }

        @Test
        @DisplayName("INSERT missing column list throws")
        void insertMissingColumnList() {
            assertThrows(SqlParseException.class, () -> parse("INSERT INTO Account VALUES ('Acme')"));
        }

        @Test
        @DisplayName("missing table name in INSERT throws")
        void missingInsertTable() {
            assertThrows(SqlParseException.class, () -> parse("INSERT INTO"));
        }

        @Test
        @DisplayName("malformed WHERE throws")
        void malformedWhere() {
            assertThrows(SqlParseException.class, () -> parse("SELECT * FROM Account WHERE"));
        }

        @Test
        @DisplayName("unexpected token throws")
        void unexpectedToken() {
            assertThrows(SqlParseException.class, () -> parse("COMMIT"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Salesforce-specific
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Salesforce-specific")
    class SalesforceTests {

        @Test
        @DisplayName("custom field with __c suffix")
        void customField() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Custom_Field__c FROM Account");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.ColumnRef col = (SqlAst.ColumnRef) item.expr();
            assertEquals("Custom_Field__c", col.column());
        }

        @Test
        @DisplayName("relationship field with __r suffix")
        void relationshipField() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Account__r.Name FROM Contact");
            SqlAst.ExpressionItem item = (SqlAst.ExpressionItem) sel.columns().get(0);
            SqlAst.ColumnRef col = (SqlAst.ColumnRef) item.expr();
            assertEquals("Account__r", col.table());
            assertEquals("Name", col.column());
        }
    }

    @Nested
    @DisplayName("Set-operation subqueries (M47)")
    class SetOperationSubqueries {

        @Test
        @DisplayName("UNION inside a parenthesized scalar subquery")
        void unionInParenSubquery() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Id = (SELECT Id FROM Contact UNION SELECT Id FROM Lead)");
            SqlAst.BinaryExpr where = (SqlAst.BinaryExpr) sel.where();
            SqlAst.SubqueryExpr sub = (SqlAst.SubqueryExpr) where.right();
            assertInstanceOf(SqlAst.UnionStatement.class, sub.subquery());
        }

        @Test
        @DisplayName("UNION inside an IN (subquery)")
        void unionInInSubquery() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact UNION SELECT Id FROM Lead)");
            SqlAst.InSubquery in = (SqlAst.InSubquery) sel.where();
            assertInstanceOf(SqlAst.UnionStatement.class, in.subquery());
        }

        @Test
        @DisplayName("UNION inside an EXISTS (subquery)")
        void unionInExistsSubquery() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE EXISTS (SELECT Id FROM Contact UNION SELECT Id FROM Lead)");
            SqlAst.ExistsExpr exists = (SqlAst.ExistsExpr) sel.where();
            assertInstanceOf(SqlAst.UnionStatement.class, exists.subquery());
        }

        @Test
        @DisplayName("plain IN (SELECT ...) subquery still parses as a SELECT (no regression)")
        void plainInSubqueryStillSelect() {
            SqlAst.SelectStatement sel = (SqlAst.SelectStatement) parse(
                    "SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact)");
            SqlAst.InSubquery in = (SqlAst.InSubquery) sel.where();
            assertInstanceOf(SqlAst.SelectStatement.class, in.subquery());
        }
    }
}
