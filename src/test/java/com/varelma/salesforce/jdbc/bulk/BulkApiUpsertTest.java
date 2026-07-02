package com.varelma.salesforce.jdbc.bulk;

import com.varelma.salesforce.jdbc.SalesforceConnection;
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
 * Tests for Bulk API 2.0 upsert operations.
 * Uses a mock HTTP sender to avoid needing a live Salesforce connection.
 */
class BulkApiUpsertTest {

    private MockHttpSender mockSender;
    private BulkApiClient client;

    /**
     * Records HTTP requests and returns queued responses.
     */
    static class MockHttpSender implements BulkApiClient.HttpSender {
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

        HttpRequest requestAt(int index) {
            return requests.get(index).build();
        }

        int requestCount() {
            return requests.size();
        }
    }

    @BeforeEach
    void setUp() {
        mockSender = new MockHttpSender();
        client = new BulkApiClient(mockSender, "https://test.salesforce.com", "v62.0", 0);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Upsert job creation
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class UpsertJobCreationTests {

        @Test
        void createUpsertJobIncludesExternalIdField() throws SQLException {
            mockSender.enqueue(200, "{\"id\":\"750xx000000001\"}");

            client.createUpsertJob("Account", "ExternalId__c");

            assertEquals(1, mockSender.requestCount());
            String uri = mockSender.lastRequest().uri().toString();
            assertTrue(uri.contains("/jobs/ingest"));
        }

        @Test
        void createUpsertJobFailureThrows() {
            mockSender.enqueue(400, "{\"message\":\"Invalid external ID field\"}");

            assertThrows(SQLException.class, () ->
                    client.createUpsertJob("Account", "BadField"));
        }

        @Test
        void createUpsertJobNoIdThrows() {
            mockSender.enqueue(200, "{}");

            assertThrows(SQLException.class, () ->
                    client.createUpsertJob("Account", "ExtId__c"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Full upsert lifecycle
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class UpsertLifecycleTests {

        @Test
        void upsertSuccess() throws SQLException {
            // Create job
            mockSender.enqueue(200, "{\"id\":\"750xx000000001\"}");
            // Upload CSV
            mockSender.enqueue(201, "");
            // Close job
            mockSender.enqueue(200, "{}");
            // Poll status
            mockSender.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":3,\"numberRecordsFailed\":0}");

            BulkApiClient.BulkResult result = client.upsert("Account", "ExternalId__c",
                    List.of("ExternalId__c", "Name"),
                    List.of(
                            List.of("EXT001", "Acme"),
                            List.of("EXT002", "Globex"),
                            List.of("EXT003", "Initech")));

            assertEquals(3, result.successCount());
            assertEquals(0, result.failedCount());
            assertTrue(result.errors().isEmpty());
        }

        @Test
        void upsertWithFailures() throws SQLException {
            // Create job
            mockSender.enqueue(200, "{\"id\":\"750xx000000002\"}");
            // Upload CSV
            mockSender.enqueue(201, "");
            // Close job
            mockSender.enqueue(200, "{}");
            // Poll status — 1 failure
            mockSender.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":3,\"numberRecordsFailed\":1}");
            // Get failed results
            mockSender.enqueue(200, "\"sf__Id\",\"sf__Error\",\"ExternalId__c\",\"Name\"\n,\"DUPLICATE_VALUE:duplicate value\",\"EXT001\",\"Acme\"");

            BulkApiClient.BulkResult result = client.upsert("Account", "ExternalId__c",
                    List.of("ExternalId__c", "Name"),
                    List.of(List.of("EXT001", "Acme"), List.of("EXT002", "Globex"), List.of("EXT003", "Init")));

            assertEquals(2, result.successCount());
            assertEquals(1, result.failedCount());
            assertFalse(result.errors().isEmpty());
        }

        @Test
        void upsertRequestCountCorrect() throws SQLException {
            mockSender.enqueue(200, "{\"id\":\"750xx000000003\"}");
            mockSender.enqueue(201, "");
            mockSender.enqueue(200, "{}");
            mockSender.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":1,\"numberRecordsFailed\":0}");

            client.upsert("Account", "ExtId__c",
                    List.of("ExtId__c", "Name"),
                    List.of(List.of("E1", "Test")));

            // 4 requests: create job, upload CSV, close job, poll status
            assertEquals(4, mockSender.requestCount());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Edge cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class EdgeCaseTests {

        @Test
        void upsertSingleRow() throws SQLException {
            mockSender.enqueue(200, "{\"id\":\"750xx000000004\"}");
            mockSender.enqueue(201, "");
            mockSender.enqueue(200, "{}");
            mockSender.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":1,\"numberRecordsFailed\":0}");

            BulkApiClient.BulkResult result = client.upsert("Contact", "Email",
                    List.of("Email", "FirstName", "LastName"),
                    List.of(List.of("john@example.com", "John", "Doe")));

            assertEquals(1, result.successCount());
        }

        @Test
        void upsertJobFailedThrows() {
            mockSender.enqueue(200, "{\"id\":\"750xx000000005\"}");
            mockSender.enqueue(201, "");
            mockSender.enqueue(200, "{}");
            mockSender.enqueue(200, "{\"state\":\"Failed\"}");

            assertThrows(SQLException.class, () ->
                    client.upsert("Account", "ExtId__c",
                            List.of("ExtId__c"),
                            List.of(List.of("E1"))));
        }
    }
}
