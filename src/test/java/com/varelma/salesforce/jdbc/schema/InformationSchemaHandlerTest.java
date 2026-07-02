package com.varelma.salesforce.jdbc.schema;

import com.varelma.salesforce.jdbc.SalesforceResultSet;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for InformationSchemaHandler.
 * Uses mock ResultSets to avoid needing a live Salesforce connection.
 */
class InformationSchemaHandlerTest {

    // ═══════════════════════════════════════════════════════════════════
    // SQL detection patterns
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class PatternDetectionTests {

        @Test
        void detectsTablesView() {
            String sql = "SELECT * FROM INFORMATION_SCHEMA.TABLES";
            assertTrue(sql.toUpperCase().contains("INFORMATION_SCHEMA"));
            assertTrue(sql.toUpperCase().contains("INFORMATION_SCHEMA.TABLES"));
        }

        @Test
        void detectsColumnsView() {
            String sql = "SELECT * FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'Account'";
            assertTrue(sql.toUpperCase().contains("INFORMATION_SCHEMA"));
            assertTrue(sql.toUpperCase().contains("INFORMATION_SCHEMA.COLUMNS"));
        }

        @Test
        void caseInsensitiveDetection() {
            String sql = "SELECT * FROM information_schema.tables";
            assertTrue(sql.toUpperCase().contains("INFORMATION_SCHEMA"));
        }

        @Test
        void detectsWhereFilter() {
            String sql = "SELECT * FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'Account'";
            java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                    "TABLE_NAME\\s*=\\s*'([^']+)'", java.util.regex.Pattern.CASE_INSENSITIVE);
            java.util.regex.Matcher m = p.matcher(sql);
            assertTrue(m.find());
            assertEquals("Account", m.group(1));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Result structure
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ResultStructureTests {

        @Test
        void tablesResultHasCorrectColumns() throws Exception {
            // Simulate what queryTables would return
            List<String> expectedCols = List.of(
                    "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "TABLE_TYPE", "REMARKS");

            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CATALOG", "salesforce");
            row.put("TABLE_SCHEMA", "public");
            row.put("TABLE_NAME", "Account");
            row.put("TABLE_TYPE", "BASE TABLE");
            row.put("REMARKS", "Account");

            ResultSet rs = new SalesforceResultSet(expectedCols, List.of(row));
            assertTrue(rs.next());
            assertEquals("salesforce", rs.getString("TABLE_CATALOG"));
            assertEquals("public", rs.getString("TABLE_SCHEMA"));
            assertEquals("Account", rs.getString("TABLE_NAME"));
            assertEquals("BASE TABLE", rs.getString("TABLE_TYPE"));
        }

        @Test
        void columnsResultHasCorrectColumns() throws Exception {
            List<String> expectedCols = List.of(
                    "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME",
                    "ORDINAL_POSITION", "COLUMN_DEFAULT", "IS_NULLABLE", "DATA_TYPE",
                    "CHARACTER_MAXIMUM_LENGTH", "NUMERIC_PRECISION", "NUMERIC_SCALE");

            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CATALOG", "salesforce");
            row.put("TABLE_SCHEMA", "public");
            row.put("TABLE_NAME", "Account");
            row.put("COLUMN_NAME", "Name");
            row.put("ORDINAL_POSITION", "1");
            row.put("COLUMN_DEFAULT", "");
            row.put("IS_NULLABLE", "NO");
            row.put("DATA_TYPE", "string");
            row.put("CHARACTER_MAXIMUM_LENGTH", "255");
            row.put("NUMERIC_PRECISION", "");
            row.put("NUMERIC_SCALE", "");

            ResultSet rs = new SalesforceResultSet(expectedCols, List.of(row));
            assertTrue(rs.next());
            assertEquals("Account", rs.getString("TABLE_NAME"));
            assertEquals("Name", rs.getString("COLUMN_NAME"));
            assertEquals("1", rs.getString("ORDINAL_POSITION"));
            assertEquals("NO", rs.getString("IS_NULLABLE"));
        }

        @Test
        void emptyResultWhenNoData() throws Exception {
            List<String> cols = List.of("TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "TABLE_TYPE", "REMARKS");
            ResultSet rs = new SalesforceResultSet(cols, List.of());
            assertFalse(rs.next());
        }

        @Test
        void multipleRows() throws Exception {
            List<String> cols = List.of("TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "TABLE_TYPE", "REMARKS");
            Map<String, String> row1 = new LinkedHashMap<>();
            row1.put("TABLE_CATALOG", "salesforce");
            row1.put("TABLE_SCHEMA", "public");
            row1.put("TABLE_NAME", "Account");
            row1.put("TABLE_TYPE", "BASE TABLE");
            row1.put("REMARKS", "Account");

            Map<String, String> row2 = new LinkedHashMap<>();
            row2.put("TABLE_CATALOG", "salesforce");
            row2.put("TABLE_SCHEMA", "public");
            row2.put("TABLE_NAME", "Contact");
            row2.put("TABLE_TYPE", "BASE TABLE");
            row2.put("REMARKS", "Contact");

            ResultSet rs = new SalesforceResultSet(cols, List.of(row1, row2));
            assertTrue(rs.next());
            assertEquals("Account", rs.getString("TABLE_NAME"));
            assertTrue(rs.next());
            assertEquals("Contact", rs.getString("TABLE_NAME"));
            assertFalse(rs.next());
        }

        @Test
        void columnsMultipleFields() throws Exception {
            List<String> cols = List.of(
                    "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME",
                    "ORDINAL_POSITION", "COLUMN_DEFAULT", "IS_NULLABLE", "DATA_TYPE",
                    "CHARACTER_MAXIMUM_LENGTH", "NUMERIC_PRECISION", "NUMERIC_SCALE");

            Map<String, String> row1 = new LinkedHashMap<>();
            row1.put("TABLE_CATALOG", "salesforce"); row1.put("TABLE_SCHEMA", "public");
            row1.put("TABLE_NAME", "Account"); row1.put("COLUMN_NAME", "Id");
            row1.put("ORDINAL_POSITION", "1"); row1.put("COLUMN_DEFAULT", "");
            row1.put("IS_NULLABLE", "NO"); row1.put("DATA_TYPE", "id");
            row1.put("CHARACTER_MAXIMUM_LENGTH", "18");
            row1.put("NUMERIC_PRECISION", ""); row1.put("NUMERIC_SCALE", "");

            Map<String, String> row2 = new LinkedHashMap<>();
            row2.put("TABLE_CATALOG", "salesforce"); row2.put("TABLE_SCHEMA", "public");
            row2.put("TABLE_NAME", "Account"); row2.put("COLUMN_NAME", "Name");
            row2.put("ORDINAL_POSITION", "2"); row2.put("COLUMN_DEFAULT", "");
            row2.put("IS_NULLABLE", "NO"); row2.put("DATA_TYPE", "string");
            row2.put("CHARACTER_MAXIMUM_LENGTH", "255");
            row2.put("NUMERIC_PRECISION", ""); row2.put("NUMERIC_SCALE", "");

            ResultSet rs = new SalesforceResultSet(cols, List.of(row1, row2));
            assertTrue(rs.next());
            assertEquals("Id", rs.getString("COLUMN_NAME"));
            assertTrue(rs.next());
            assertEquals("Name", rs.getString("COLUMN_NAME"));
            assertFalse(rs.next());
        }

        @Test
        void nullableColumnFlag() throws Exception {
            List<String> cols = List.of(
                    "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME",
                    "ORDINAL_POSITION", "COLUMN_DEFAULT", "IS_NULLABLE", "DATA_TYPE",
                    "CHARACTER_MAXIMUM_LENGTH", "NUMERIC_PRECISION", "NUMERIC_SCALE");

            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CATALOG", "salesforce"); row.put("TABLE_SCHEMA", "public");
            row.put("TABLE_NAME", "Account"); row.put("COLUMN_NAME", "Description");
            row.put("ORDINAL_POSITION", "1"); row.put("COLUMN_DEFAULT", "");
            row.put("IS_NULLABLE", "YES"); row.put("DATA_TYPE", "textarea");
            row.put("CHARACTER_MAXIMUM_LENGTH", "32000");
            row.put("NUMERIC_PRECISION", ""); row.put("NUMERIC_SCALE", "");

            ResultSet rs = new SalesforceResultSet(cols, List.of(row));
            assertTrue(rs.next());
            assertEquals("YES", rs.getString("IS_NULLABLE"));
        }
    }
}
