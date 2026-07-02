package com.varelma.salesforce.jdbc.ddl;

import com.varelma.salesforce.jdbc.SalesforceConnection;
import com.varelma.salesforce.jdbc.sql.SqlAst;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ToolingApiClient DDL operations using mock HTTP responses.
 */
class ToolingApiClientTest {

    private MockHttpSender mockSender;
    private ToolingApiClient client;

    /**
     * Records HTTP requests and returns queued responses.
     */
    static class MockHttpSender implements ToolingApiClient.HttpSender {
        final List<HttpRequest.Builder> requests = new ArrayList<>();
        final Queue<SalesforceConnection.HttpResult> responses = new LinkedList<>();

        void enqueue(int statusCode, String body) {
            responses.add(new SalesforceConnection.HttpResult(statusCode, body));
        }

        @Override
        public SalesforceConnection.HttpResult send(HttpRequest.Builder builder) throws SQLException {
            requests.add(builder);
            SalesforceConnection.HttpResult result = responses.poll();
            if (result == null) {
                return new SalesforceConnection.HttpResult(200, "{}");
            }
            return result;
        }

        HttpRequest lastRequest() {
            return requests.get(requests.size() - 1).build();
        }

        int requestCount() {
            return requests.size();
        }
    }

    @BeforeEach
    void setUp() {
        mockSender = new MockHttpSender();
        client = new ToolingApiClient(mockSender, "https://test.salesforce.com", "v62.0");
    }

    // ═══════════════════════════════════════════════════════════════════
    // Name normalisation
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void ensureSuffixAddsUnderscore() {
        assertEquals("MyTable__c", ToolingApiClient.ensureSuffix("MyTable"));
    }

    @Test
    void ensureSuffixKeepsExisting() {
        assertEquals("MyTable__c", ToolingApiClient.ensureSuffix("MyTable__c"));
    }

    @Test
    void stripSuffixRemoves() {
        assertEquals("MyTable", ToolingApiClient.stripSuffix("MyTable__c"));
    }

    @Test
    void stripSuffixNoop() {
        assertEquals("MyTable", ToolingApiClient.stripSuffix("MyTable"));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Type mapping
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class TypeMappingTests {

        @Test
        void varcharToText() {
            var col = new SqlAst.ColumnDefinition("F", "VARCHAR", 100, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("Text", mapping.sfType());
            assertEquals(100, mapping.length());
        }

        @Test
        void varcharLongToLongTextArea() {
            var col = new SqlAst.ColumnDefinition("F", "VARCHAR", 1000, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("LongTextArea", mapping.sfType());
            assertEquals(1000, mapping.length());
        }

        @Test
        void integerToNumber() {
            var col = new SqlAst.ColumnDefinition("F", "INTEGER", null, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("Number", mapping.sfType());
            assertEquals(18, mapping.precision());
            assertEquals(0, mapping.scale());
        }

        @Test
        void decimalToNumberWithPrecision() {
            var col = new SqlAst.ColumnDefinition("F", "DECIMAL", null, 10, 4, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("Number", mapping.sfType());
            assertEquals(10, mapping.precision());
            assertEquals(4, mapping.scale());
        }

        @Test
        void booleanToCheckbox() {
            var col = new SqlAst.ColumnDefinition("F", "BOOLEAN", null, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("Checkbox", mapping.sfType());
        }

        @Test
        void dateToDate() {
            var col = new SqlAst.ColumnDefinition("F", "DATE", null, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("Date", mapping.sfType());
        }

        @Test
        void timestampToDateTime() {
            var col = new SqlAst.ColumnDefinition("F", "TIMESTAMP", null, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("DateTime", mapping.sfType());
        }

        @Test
        void textToLongTextArea() {
            var col = new SqlAst.ColumnDefinition("F", "TEXT", null, null, null, true, null);
            var mapping = client.mapSqlType(col);
            assertEquals("LongTextArea", mapping.sfType());
            assertEquals(32768, mapping.length());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // CREATE TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class CreateTableTests {

        @Test
        void createTableSendsCorrectRequests() throws SQLException {
            // Enqueue: 1 for object creation + 1 for field creation
            mockSender.enqueue(201, "{\"id\":\"01Ixx0000000001\"}");
            mockSender.enqueue(201, "{\"id\":\"00Nxx0000000001\"}");

            var stmt = new SqlAst.CreateTableStatement(
                    "TestObj",
                    List.of(new SqlAst.ColumnDefinition("MyField", "VARCHAR", 100, null, null, true, null)),
                    List.of());

            client.createTable(stmt);

            assertEquals(2, mockSender.requestCount());
            // First request: create object
            assertTrue(mockSender.requests.get(0).build().uri().toString()
                    .contains("/tooling/sobjects/CustomObject/"));
            // Second request: create field
            assertTrue(mockSender.requests.get(1).build().uri().toString()
                    .contains("/tooling/sobjects/CustomField/"));
        }

        @Test
        void createTableFailureThrows() {
            mockSender.enqueue(400, "{\"message\":\"Bad request\"}");

            var stmt = new SqlAst.CreateTableStatement(
                    "BadObj", List.of(), List.of());

            assertThrows(SQLException.class, () -> client.createTable(stmt));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DROP TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class DropTableTests {

        @Test
        void dropTableQueriesAndDeletes() throws SQLException {
            // Query response with ID
            mockSender.enqueue(200, "{\"size\":1,\"records\":[{\"Id\":\"01Ixx0000000001\"}]}");
            // Delete response
            mockSender.enqueue(204, "");

            var stmt = new SqlAst.DropTableStatement("TestObj", false);
            client.dropTable(stmt);

            assertEquals(2, mockSender.requestCount());
        }

        @Test
        void dropTableIfExistsNotFound() throws SQLException {
            mockSender.enqueue(200, "{\"size\":0,\"records\":[]}");

            var stmt = new SqlAst.DropTableStatement("Missing", true);
            // Should not throw
            client.dropTable(stmt);
            assertEquals(1, mockSender.requestCount());
        }

        @Test
        void dropTableNotFoundThrows() {
            mockSender.enqueue(200, "{\"size\":0,\"records\":[]}");

            var stmt = new SqlAst.DropTableStatement("Missing", false);
            assertThrows(SQLException.class, () -> client.dropTable(stmt));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ALTER TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class AlterTableTests {

        @Test
        void alterTableAddColumn() throws SQLException {
            mockSender.enqueue(201, "{\"id\":\"00Nxx0000000001\"}");

            var stmt = new SqlAst.AlterTableStatement("TestObj", List.of(
                    new SqlAst.AddColumn(new SqlAst.ColumnDefinition("NewField", "INTEGER", null, null, null, true, null))));

            int count = client.alterTable(stmt);
            assertEquals(1, count);
            assertEquals(1, mockSender.requestCount());
        }

        @Test
        void alterTableDropColumn() throws SQLException {
            // Resolve the CustomObject Id (TableEnumOrId is the object's record Id, not its name)
            mockSender.enqueue(200, "{\"size\":1,\"records\":[{\"Id\":\"01Ixx0000000OBJ\"}]}");
            // Query field ID
            mockSender.enqueue(200, "{\"size\":1,\"records\":[{\"Id\":\"00Nxx0000000001\"}]}");
            // Delete field
            mockSender.enqueue(204, "");

            var stmt = new SqlAst.AlterTableStatement("TestObj", List.of(
                    new SqlAst.DropColumn("OldField")));

            int count = client.alterTable(stmt);
            assertEquals(1, count);

            // The field-id query must filter TableEnumOrId by the resolved object Id, not the name.
            String fieldQuery = mockSender.requests.get(1).build().uri().toString();
            assertTrue(fieldQuery.contains("01Ixx0000000OBJ"),
                    "field lookup should filter on the object Id: " + fieldQuery);
        }

        @Test
        void alterTableRenameThrows() {
            var stmt = new SqlAst.AlterTableStatement("TestObj", List.of(
                    new SqlAst.RenameColumn("Old", "New")));

            assertThrows(SQLException.class, () -> client.alterTable(stmt));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ID extraction
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void extractIdFromQueryResult() {
        String json = "{\"size\":1,\"records\":[{\"attributes\":{},\"Id\":\"01Ixx0000000ABC\"}]}";
        assertEquals("01Ixx0000000ABC", ToolingApiClient.extractIdFromQueryResult(json));
    }

    @Test
    void extractIdFromEmptyResult() {
        String json = "{\"size\":0,\"records\":[]}";
        assertNull(ToolingApiClient.extractIdFromQueryResult(json));
    }
}
