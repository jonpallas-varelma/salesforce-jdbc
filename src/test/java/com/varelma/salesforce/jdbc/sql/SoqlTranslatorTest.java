package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the SOQL translator.
 */
class SoqlTranslatorTest {

    private SoqlTranslator translator;

    @BeforeEach
    void setUp() {
        translator = new SoqlTranslator();
    }

    private SoqlTranslator.TranslationResult translate(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        SqlAst.Statement stmt = new SqlParser(tokens).parse();
        return translator.translate(stmt);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Simple SELECT pass-through
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("SOQL pass-through")
    class PassThrough {

        @Test
        @DisplayName("simple SELECT")
        void simpleSelect() {
            SoqlTranslator.TranslationResult result = translate("SELECT Name FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name FROM Account", result.soql());
        }

        @Test
        @DisplayName("SELECT with multiple columns")
        void selectMultipleColumns() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name, Industry, Type FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name, Industry, Type FROM Account", result.soql());
        }

        @Test
        @DisplayName("SELECT with WHERE =")
        void selectWhereEq() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Industry = 'Technology'");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name FROM Account WHERE Industry = 'Technology'", result.soql());
        }

        @Test
        @DisplayName("SELECT with WHERE AND/OR")
        void selectWhereAndOr() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Industry = 'Tech' AND Amount > 100");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("AND"));
        }

        @Test
        @DisplayName("SELECT with LIMIT and OFFSET")
        void selectLimitOffset() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account LIMIT 10 OFFSET 5");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name FROM Account LIMIT 10 OFFSET 5", result.soql());
        }

        @Test
        @DisplayName("SELECT with ORDER BY")
        void selectOrderBy() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account ORDER BY Name ASC");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name FROM Account ORDER BY Name ASC", result.soql());
        }

        @Test
        @DisplayName("SELECT with ORDER BY DESC NULLS LAST")
        void selectOrderByDescNullsLast() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account ORDER BY Name DESC NULLS LAST");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("DESC NULLS LAST"));
        }

        @Test
        @DisplayName("SELECT with GROUP BY and HAVING")
        void selectGroupByHaving() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Industry, COUNT(Id) FROM Account GROUP BY Industry HAVING COUNT(Id) > 5");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("GROUP BY Industry"));
            assertTrue(result.soql().contains("HAVING COUNT(Id) > 5"));
        }

        @Test
        @DisplayName("SELECT with IN clause")
        void selectIn() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Industry IN ('Tech', 'Finance')");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("IN ('Tech', 'Finance')"));
        }

        @Test
        @DisplayName("SELECT with NOT IN")
        void selectNotIn() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Industry NOT IN ('Tech')");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("NOT IN"));
        }

        @Test
        @DisplayName("SELECT with LIKE")
        void selectLike() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Name LIKE '%Corp%'");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("LIKE '%Corp%'"));
        }

        @Test
        @DisplayName("SELECT with NOT LIKE emits SOQL (NOT ... LIKE ...)")
        void selectNotLike() {
            // SOQL rejects infix 'field NOT LIKE'; negation must wrap the condition.
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Name NOT LIKE 'Simulated%'");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("(NOT Name LIKE 'Simulated%')"));
            assertFalse(result.soql().contains("NOT LIKE"));
        }

        @Test
        @DisplayName("SELECT with IS NULL")
        void selectIsNull() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Notes IS NULL");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("= null"));
        }

        @Test
        @DisplayName("SELECT with IS NOT NULL")
        void selectIsNotNull() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Notes IS NOT NULL");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("!= null"));
        }

        @Test
        @DisplayName("SELECT with subquery IN")
        void selectSubqueryIn() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Id IN (SELECT AccountId FROM Contact)");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("IN (SELECT AccountId FROM Contact)"));
        }

        @Test
        @DisplayName("IN (SELECT ... UNION ...) is flagged client-side, not emitted as broken SOQL (M47)")
        void unionInSubqueryGoesClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Id IN "
                            + "(SELECT AccountId FROM Contact UNION SELECT Id FROM Lead)");
            assertTrue(result.needsClientSide());
            assertNull(result.soql());
        }

        @Test
        @DisplayName("SELECT with aggregate functions")
        void selectAggregates() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT COUNT(Id), SUM(Amount) FROM Account");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("COUNT(Id)"));
            assertTrue(result.soql().contains("SUM(Amount)"));
        }

        @Test
        @DisplayName("SELECT * flags hasWildcard")
        void selectStarWildcard() {
            SoqlTranslator.TranslationResult result = translate("SELECT * FROM Account");
            assertFalse(result.needsClientSide());
            assertTrue(result.hasWildcard());
            assertEquals("Account", result.tableName());
        }

        @Test
        @DisplayName("SELECT with boolean literal")
        void selectBoolean() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Active = TRUE");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("TRUE"));
        }

        @Test
        @DisplayName("SELECT with NULL literal")
        void selectNull() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Notes = NULL");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("null"));
        }

        @Test
        @DisplayName("parenthesized expression")
        void parenExpr() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE (Active = TRUE OR Amount > 100) AND Industry = 'Tech'");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("(Active = TRUE OR Amount > 100)"));
        }

        @Test
        @DisplayName("NOT expression")
        void notExpr() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE NOT Active = TRUE");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("NOT Active = TRUE"));
        }

        @Test
        @DisplayName("relationship column (table.column)")
        void relationshipColumn() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Account.Name FROM Contact");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Account.Name FROM Contact", result.soql());
        }

        @Test
        @DisplayName("COUNT(*) converted to COUNT(Id) for SOQL")
        void countStarToCountId() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT COUNT(*) FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT COUNT(Id) FROM Account", result.soql());
        }

        @Test
        @DisplayName("COUNT(field) preserved as-is")
        void countFieldPreserved() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT COUNT(Id) FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT COUNT(Id) FROM Account", result.soql());
        }

        @Test
        @DisplayName("column aliases stripped from SOQL output")
        void aliasStripped() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name AS n FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT Name FROM Account", result.soql());
        }

        @Test
        @DisplayName("aggregate alias stripped from SOQL output")
        void aggregateAliasStripped() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT COUNT(*) counts FROM Account");
            assertFalse(result.needsClientSide());
            assertEquals("SELECT COUNT(Id) FROM Account", result.soql());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // BETWEEN rewrite
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("BETWEEN rewrite")
    class BetweenRewrite {

        @Test
        @DisplayName("BETWEEN rewrites to >= AND <=")
        void betweenRewrite() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Amount BETWEEN 100 AND 500");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains(">= 100"));
            assertTrue(result.soql().contains("<= 500"));
            assertFalse(result.soql().contains("BETWEEN"));
        }

        @Test
        @DisplayName("NOT BETWEEN rewrites to < OR >")
        void notBetweenRewrite() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Amount NOT BETWEEN 100 AND 500");
            assertFalse(result.needsClientSide());
            assertTrue(result.soql().contains("< 100"));
            assertTrue(result.soql().contains("> 500"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Client-side flagging
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Client-side flagging")
    class ClientSideFlagging {

        @Test
        @DisplayName("JOIN requires client-side")
        void joinClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT a.Name FROM Account a INNER JOIN Contact c ON c.AccountId = a.Id");
            assertTrue(result.needsClientSide());
            assertNull(result.soql());
        }

        @Test
        @DisplayName("UNION requires client-side")
        void unionClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account UNION SELECT LastName FROM Contact");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("CASE in SELECT requires client-side")
        void caseClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT CASE WHEN Amount > 100 THEN 'Big' ELSE 'Small' END FROM Account");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("CAST requires client-side")
        void castClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT CAST(Amount AS INTEGER) FROM Account");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("EXISTS requires client-side")
        void existsClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE EXISTS (SELECT Id FROM Contact)");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("string concatenation requires client-side")
        void concatClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT FirstName || ' ' || LastName FROM Contact");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("SELECT DISTINCT requires client-side")
        void distinctClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT DISTINCT Name FROM Account");
            assertTrue(result.needsClientSide());
        }

        @Test
        @DisplayName("scalar subquery in WHERE requires client-side")
        void scalarSubqueryClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "SELECT Name FROM Account WHERE Amount > (SELECT AVG(Amount) FROM Account)");
            assertTrue(result.needsClientSide());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DML statements
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("DML statements")
    class DmlStatements {

        @Test
        @DisplayName("INSERT is not client-side")
        void insertNotClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "INSERT INTO Account (Name) VALUES ('Acme')");
            assertFalse(result.needsClientSide());
            assertEquals("Account", result.tableName());
        }

        @Test
        @DisplayName("UPDATE is not client-side")
        void updateNotClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "UPDATE Account SET Name = 'New' WHERE Id = '001xx'");
            assertFalse(result.needsClientSide());
            assertEquals("Account", result.tableName());
        }

        @Test
        @DisplayName("DELETE is not client-side")
        void deleteNotClientSide() {
            SoqlTranslator.TranslationResult result = translate(
                    "DELETE FROM Account WHERE Id = '001xx'");
            assertFalse(result.needsClientSide());
            assertEquals("Account", result.tableName());
        }
    }

    @Nested
    @DisplayName("Identifier validation (M46 injection defence)")
    class IdentifierValidation {

        @Test
        @DisplayName("a crafted column identifier in the AST is rejected, not emitted")
        void rejectsInjectedColumn() {
            SqlAst.SelectStatement sel = new SqlAst.SelectStatement(
                    false,
                    List.of(new SqlAst.ExpressionItem(
                            new SqlAst.ColumnRef(null, "Name WHERE Id != null"), null)),
                    new SqlAst.FromClause(new SqlAst.TableRef("Account", null), List.of()),
                    null, null, null, null, null, null);
            assertThrows(SqlParseException.class, () -> translator.translate(sel));
        }

        @Test
        @DisplayName("a crafted table identifier in the AST is rejected")
        void rejectsInjectedTable() {
            SqlAst.SelectStatement sel = new SqlAst.SelectStatement(
                    false,
                    List.of(new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, "Name"), null)),
                    new SqlAst.FromClause(new SqlAst.TableRef("Account WHERE 1=1", null), List.of()),
                    null, null, null, null, null, null);
            assertThrows(SqlParseException.class, () -> translator.translate(sel));
        }

        @Test
        @DisplayName("legitimate dotted relationship and custom fields still translate")
        void allowsLegitimateIdentifiers() {
            SoqlTranslator.TranslationResult r = translate(
                    "SELECT Owner.Name, My_Field__c FROM Contact WHERE Account.Industry = 'Tech'");
            assertFalse(r.needsClientSide());
            assertNotNull(r.soql());
        }
    }
}
