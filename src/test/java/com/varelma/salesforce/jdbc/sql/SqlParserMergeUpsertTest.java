package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for MERGE INTO and UPSERT INTO statement parsing.
 */
class SqlParserMergeUpsertTest {

    private SqlAst.Statement parse(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        return new SqlParser(tokens).parse();
    }

    // ═══════════════════════════════════════════════════════════════════
    // UPSERT INTO
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class UpsertTests {

        @Test
        void simpleUpsert() {
            var stmt = parse("UPSERT INTO Account (ExternalId__c, Name, Industry) VALUES ('EXT001', 'Acme', 'Tech') ON ExternalId__c");
            assertInstanceOf(SqlAst.MergeStatement.class, stmt);
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("Account", merge.table());
            assertEquals("ExternalId__c", merge.keyField());
            assertEquals(3, merge.columns().size());
            assertEquals("ExternalId__c", merge.columns().get(0));
            assertEquals("Name", merge.columns().get(1));
            assertEquals("Industry", merge.columns().get(2));
            assertEquals(1, merge.valueRows().size());
            assertEquals(3, merge.valueRows().get(0).size());
        }

        @Test
        void upsertMultipleRows() {
            var stmt = parse("UPSERT INTO Account (ExternalId__c, Name) VALUES ('EXT001', 'Acme'), ('EXT002', 'Globex') ON ExternalId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals(2, merge.valueRows().size());
        }

        @Test
        void upsertWithSemicolon() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Name) VALUES ('001', 'Test') ON ExtId__c;");
            assertInstanceOf(SqlAst.MergeStatement.class, stmt);
        }

        @Test
        void upsertWithParameterMarkers() {
            var stmt = parse("UPSERT INTO Account (ExternalId__c, Name) VALUES (?, ?) ON ExternalId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals(2, merge.valueRows().get(0).size());
            assertInstanceOf(SqlAst.Parameter.class, merge.valueRows().get(0).get(0));
        }

        @Test
        void upsertWithNumericValue() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Revenue) VALUES ('EXT001', 50000.00) ON ExtId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            var revenue = (SqlAst.Literal) merge.valueRows().get(0).get(1);
            assertEquals(SqlAst.LiteralType.NUMBER, revenue.type());
        }

        @Test
        void upsertWithNullValue() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Description) VALUES ('EXT001', NULL) ON ExtId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            var desc = (SqlAst.Literal) merge.valueRows().get(0).get(1);
            assertEquals(SqlAst.LiteralType.NULL, desc.type());
        }

        @Test
        void upsertWithBooleanValue() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Active) VALUES ('EXT001', TRUE) ON ExtId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            var active = (SqlAst.Literal) merge.valueRows().get(0).get(1);
            assertEquals(SqlAst.LiteralType.BOOLEAN, active.type());
            assertEquals(true, active.value());
        }

        @Test
        void upsertLowercase() {
            var stmt = parse("upsert into Account (ExtId__c, Name) values ('001', 'Test') on ExtId__c");
            assertInstanceOf(SqlAst.MergeStatement.class, stmt);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // MERGE INTO (KEY syntax)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class MergeKeyTests {

        @Test
        void simpleMerge() {
            var stmt = parse("MERGE INTO Account (ExternalId__c, Name, Industry) KEY (ExternalId__c) VALUES ('EXT001', 'Acme', 'Tech')");
            assertInstanceOf(SqlAst.MergeStatement.class, stmt);
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("Account", merge.table());
            assertEquals("ExternalId__c", merge.keyField());
            assertEquals(3, merge.columns().size());
            assertEquals(1, merge.valueRows().size());
        }

        @Test
        void mergeMultipleRows() {
            var stmt = parse("MERGE INTO Contact (ExtId__c, FirstName, LastName) KEY (ExtId__c) VALUES ('C1', 'John', 'Doe'), ('C2', 'Jane', 'Doe')");
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals(2, merge.valueRows().size());
            assertEquals(3, merge.valueRows().get(0).size());
            assertEquals(3, merge.valueRows().get(1).size());
        }

        @Test
        void mergeWithParameterMarkers() {
            var stmt = parse("MERGE INTO Account (ExtId__c, Name) KEY (ExtId__c) VALUES (?, ?)");
            var merge = (SqlAst.MergeStatement) stmt;
            assertInstanceOf(SqlAst.Parameter.class, merge.valueRows().get(0).get(0));
        }

        @Test
        void mergeKeyFieldDifferentFromFirst() {
            var stmt = parse("MERGE INTO Account (Name, Industry, ExtId__c) KEY (ExtId__c) VALUES ('Acme', 'Tech', 'E001')");
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("ExtId__c", merge.keyField());
            assertEquals("Name", merge.columns().get(0));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // MERGE INTO (USING/ON/WHEN syntax)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class MergeUsingTests {

        @Test
        void mergeUsingWithWhenClauses() {
            var stmt = parse("""
                MERGE INTO Account USING (VALUES ('EXT001', 'Acme')) AS src (ExtId, Name)
                ON ExternalId__c
                WHEN MATCHED THEN UPDATE SET Name = 'Acme'
                WHEN NOT MATCHED THEN INSERT (ExternalId__c, Name) VALUES ('EXT001', 'Acme')
                """);
            assertInstanceOf(SqlAst.MergeStatement.class, stmt);
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("Account", merge.table());
            assertEquals("ExternalId__c", merge.keyField());
            assertEquals(2, merge.columns().size());
            assertEquals("ExternalId__c", merge.columns().get(0));
            assertEquals("Name", merge.columns().get(1));
        }

        @Test
        void mergeUsingOnlyNotMatched() {
            var stmt = parse("""
                MERGE INTO Contact USING (VALUES ('C1', 'John', 'Doe')) AS src (ExtId, First, Last)
                ON ExternalId__c
                WHEN NOT MATCHED THEN INSERT (ExternalId__c, FirstName, LastName) VALUES ('C1', 'John', 'Doe')
                """);
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("Contact", merge.table());
            assertEquals("ExternalId__c", merge.keyField());
        }

        @Test
        void mergeUsingFallbackToSourceAliases() {
            // When only WHEN MATCHED (no INSERT), columns come from source aliases
            var stmt = parse("""
                MERGE INTO Account USING (VALUES ('EXT001', 'Acme')) AS src (ExtId, Name)
                ON ExternalId__c
                WHEN MATCHED THEN UPDATE SET Name = 'Acme'
                """);
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals("Account", merge.table());
            assertEquals("ExternalId__c", merge.keyField());
            // Should fall back to source column aliases
            assertEquals(2, merge.columns().size());
            assertEquals("ExtId", merge.columns().get(0));
            assertEquals("Name", merge.columns().get(1));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Value extraction from parsed AST
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ValueExtractionTests {

        @Test
        void stringValues() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Name) VALUES ('EXT001', 'Acme Corp') ON ExtId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            var ext = (SqlAst.Literal) merge.valueRows().get(0).get(0);
            var name = (SqlAst.Literal) merge.valueRows().get(0).get(1);
            assertEquals("EXT001", ext.value());
            assertEquals("Acme Corp", name.value());
        }

        @Test
        void mixedTypes() {
            var stmt = parse("UPSERT INTO Account (ExtId__c, Revenue, Active) VALUES ('EXT001', 75000, TRUE) ON ExtId__c");
            var merge = (SqlAst.MergeStatement) stmt;
            var row = merge.valueRows().get(0);
            assertInstanceOf(SqlAst.Literal.class, row.get(0)); // string
            assertInstanceOf(SqlAst.Literal.class, row.get(1)); // number
            assertInstanceOf(SqlAst.Literal.class, row.get(2)); // boolean
        }

        @Test
        void multipleRowValues() {
            var stmt = parse("MERGE INTO Account (ExtId__c, Name) KEY (ExtId__c) VALUES ('E1', 'One'), ('E2', 'Two'), ('E3', 'Three')");
            var merge = (SqlAst.MergeStatement) stmt;
            assertEquals(3, merge.valueRows().size());
            assertEquals("One", ((SqlAst.Literal) merge.valueRows().get(0).get(1)).value());
            assertEquals("Two", ((SqlAst.Literal) merge.valueRows().get(1).get(1)).value());
            assertEquals("Three", ((SqlAst.Literal) merge.valueRows().get(2).get(1)).value());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Error cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ErrorTests {

        @Test
        void upsertMissingOn() {
            assertThrows(SqlParseException.class, () ->
                    parse("UPSERT INTO Account (ExtId__c) VALUES ('001')"));
        }

        @Test
        void mergeMissingKey() {
            assertThrows(SqlParseException.class, () ->
                    parse("MERGE INTO Account (ExtId__c) VALUES ('001')"));
        }

        @Test
        void upsertMissingInto() {
            assertThrows(SqlParseException.class, () ->
                    parse("UPSERT Account (ExtId__c) VALUES ('001') ON ExtId__c"));
        }

        @Test
        void upsertMissingValues() {
            assertThrows(SqlParseException.class, () ->
                    parse("UPSERT INTO Account (ExtId__c) ON ExtId__c"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Token detection
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class TokenTests {

        @Test
        void mergeIsKeyword() {
            List<SqlToken> tokens = new SqlTokenizer("MERGE INTO Account").tokenize();
            assertEquals(SqlTokenType.MERGE, tokens.get(0).type());
        }

        @Test
        void upsertIsKeyword() {
            List<SqlToken> tokens = new SqlTokenizer("UPSERT INTO Account").tokenize();
            assertEquals(SqlTokenType.UPSERT, tokens.get(0).type());
        }

        @Test
        void matchedIsKeyword() {
            List<SqlToken> tokens = new SqlTokenizer("WHEN MATCHED THEN").tokenize();
            assertEquals(SqlTokenType.MATCHED, tokens.get(1).type());
        }

        @Test
        void usingIsKeyword() {
            List<SqlToken> tokens = new SqlTokenizer("USING (VALUES ('a'))").tokenize();
            assertEquals(SqlTokenType.USING, tokens.get(0).type());
        }

        @Test
        void mergeAsIdentifier() {
            // MERGE should work as a field/table name too
            List<SqlToken> tokens = new SqlTokenizer("SELECT MERGE FROM Account").tokenize();
            assertEquals(SqlTokenType.SELECT, tokens.get(0).type());
            assertEquals(SqlTokenType.MERGE, tokens.get(1).type());
        }
    }
}
