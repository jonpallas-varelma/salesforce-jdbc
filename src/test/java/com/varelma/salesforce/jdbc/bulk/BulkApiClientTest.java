package com.varelma.salesforce.jdbc.bulk;

import com.varelma.salesforce.jdbc.SalesforceConnection;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@DisplayName("BulkApiClient")
class BulkApiClientTest {

    private static final String INSTANCE = "https://test.my.salesforce.com";
    private static final String API = "v62.0";

    // ─── Test helpers ───────────────────────────────────────────────────

    /** Records HTTP calls for assertion. */
    static class MockHttpSender implements BulkApiClient.HttpSender {
        final List<CapturedRequest> requests = new ArrayList<>();
        final Queue<SalesforceConnection.HttpResult> responses = new LinkedList<>();

        void enqueue(int status, String body) {
            responses.add(new SalesforceConnection.HttpResult(status, body));
        }

        @Override
        public SalesforceConnection.HttpResult send(HttpRequest.Builder builder) throws SQLException {
            HttpRequest req = builder.build();
            requests.add(new CapturedRequest(req.method(), req.uri().toString(),
                    req.headers().firstValue("Content-Type").orElse(null)));
            if (responses.isEmpty()) {
                throw new SQLException("No more mock responses");
            }
            return responses.poll();
        }

        record CapturedRequest(String method, String uri, String contentType) {}
    }

    /** Sets up a standard mock for a complete successful job lifecycle. */
    private MockHttpSender successfulJobMock(int processedCount) {
        MockHttpSender mock = new MockHttpSender();
        // 1. Create job → 200
        mock.enqueue(200, "{\"id\":\"750xx0000001234\",\"state\":\"Open\"}");
        // 2. Upload CSV → 201
        mock.enqueue(201, "");
        // 3. Close job → 200
        mock.enqueue(200, "{\"id\":\"750xx0000001234\",\"state\":\"UploadComplete\"}");
        // 4. Poll → JobComplete
        mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":" + processedCount
                + ",\"numberRecordsFailed\":0}");
        return mock;
    }

    // ─── Job creation ───────────────────────────────────────────────────

    @Nested
    @DisplayName("Job creation")
    class CreateJobTests {

        @Test
        @DisplayName("sends correct POST with JSON body")
        void createJobRequest() throws SQLException {
            MockHttpSender mock = successfulJobMock(2);
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            client.insert("Account", List.of("Name"), List.of(List.of("Acme"), List.of("Beta")));

            MockHttpSender.CapturedRequest createReq = mock.requests.get(0);
            assertEquals("POST", createReq.method());
            assertTrue(createReq.uri().endsWith("/services/data/v62.0/jobs/ingest"));
            assertEquals("application/json", createReq.contentType());
        }

        @Test
        @DisplayName("extracts job ID from response")
        void extractsJobId() throws SQLException {
            MockHttpSender mock = successfulJobMock(1);
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            client.insert("Account", List.of("Name"), List.of(List.of("Acme")));

            // Verify subsequent requests use the job ID
            MockHttpSender.CapturedRequest uploadReq = mock.requests.get(1);
            assertTrue(uploadReq.uri().contains("750xx0000001234"));
        }

        @Test
        @DisplayName("throws on HTTP error")
        void createJobError() {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(400, "{\"error\":\"bad request\"}");
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            SQLException ex = assertThrows(SQLException.class,
                    () -> client.insert("Account", List.of("Name"), List.of(List.of("Acme"))));
            assertTrue(ex.getMessage().contains("failed to create job"));
        }
    }

    // ─── CSV upload ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("CSV upload")
    class UploadCsvTests {

        @Test
        @DisplayName("sends PUT with text/csv content type")
        void uploadContentType() throws SQLException {
            MockHttpSender mock = successfulJobMock(1);
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            client.insert("Account", List.of("Name"), List.of(List.of("Acme")));

            MockHttpSender.CapturedRequest uploadReq = mock.requests.get(1);
            assertEquals("PUT", uploadReq.method());
            assertTrue(uploadReq.uri().endsWith("/batches"));
            assertEquals("text/csv", uploadReq.contentType());
        }

        @Test
        @DisplayName("throws on upload failure")
        void uploadError() {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}"); // create OK
            mock.enqueue(400, "CSV parse error");                        // upload fails
            mock.enqueue(200, "");                                       // abort (best-effort)
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            SQLException ex = assertThrows(SQLException.class,
                    () -> client.insert("Account", List.of("Name"), List.of(List.of("Acme"))));
            assertTrue(ex.getMessage().contains("failed to upload CSV"));
        }
    }

    // ─── Job close ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("Job close")
    class CloseJobTests {

        @Test
        @DisplayName("sends PATCH with UploadComplete state")
        void closeJobRequest() throws SQLException {
            MockHttpSender mock = successfulJobMock(1);
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            client.insert("Account", List.of("Name"), List.of(List.of("Acme")));

            MockHttpSender.CapturedRequest closeReq = mock.requests.get(2);
            assertEquals("PATCH", closeReq.method());
            assertTrue(closeReq.uri().endsWith("/jobs/ingest/750xx0000001234"));
            assertEquals("application/json", closeReq.contentType());
        }
    }

    // ─── Polling ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Status polling")
    class PollTests {

        @Test
        @DisplayName("polls until JobComplete")
        void pollMultipleTimes() throws SQLException {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");          // create
            mock.enqueue(201, "");                                               // upload
            mock.enqueue(200, "{\"state\":\"UploadComplete\"}");                 // close
            mock.enqueue(200, "{\"state\":\"InProgress\"}");                     // poll 1
            mock.enqueue(200, "{\"state\":\"InProgress\"}");                     // poll 2
            mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":3,\"numberRecordsFailed\":0}");

            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);
            BulkApiClient.BulkResult result = client.insert("Account", List.of("Name"),
                    List.of(List.of("A"), List.of("B"), List.of("C")));

            assertEquals(3, result.successCount());
            assertEquals(0, result.failedCount());
            // 6 requests total: create + upload + close + poll + poll + poll
            assertEquals(6, mock.requests.size());
        }

        @Test
        @DisplayName("throws on Failed state")
        void jobFailed() {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
            mock.enqueue(201, "");
            mock.enqueue(200, "{\"state\":\"UploadComplete\"}");
            mock.enqueue(200, "{\"state\":\"Failed\",\"errorMessage\":\"Something broke\"}");
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            SQLException ex = assertThrows(SQLException.class,
                    () -> client.insert("Account", List.of("Name"), List.of(List.of("Acme"))));
            assertTrue(ex.getMessage().contains("Failed"));
        }
    }

    // ─── Failed results ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Failed results")
    class FailedResultTests {

        @Test
        @DisplayName("collects per-record errors")
        void collectErrors() throws SQLException {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
            mock.enqueue(201, "");
            mock.enqueue(200, "{\"state\":\"UploadComplete\"}");
            mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":3,\"numberRecordsFailed\":2}");
            // Failed results CSV
            mock.enqueue(200, "\"sf__Id\",\"sf__Error\",\"Name\"\n"
                    + "\"\",\"REQUIRED_FIELD_MISSING:Name\",\"\"\n"
                    + "\"\",\"DUPLICATE_VALUE:Name already exists\",\"Acme\"\n");

            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);
            BulkApiClient.BulkResult result = client.insert("Account", List.of("Name"),
                    List.of(List.of(""), List.of("Acme"), List.of("Beta")));

            assertEquals(1, result.successCount());
            assertEquals(2, result.failedCount());
            assertEquals(2, result.errors().size());
            assertTrue(result.errors().get(0).contains("REQUIRED_FIELD_MISSING"));
            assertTrue(result.errors().get(1).contains("DUPLICATE_VALUE"));
        }
    }

    // ─── Delete flow ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Delete operation")
    class DeleteTests {

        @Test
        @DisplayName("sends delete operation with Id-only CSV")
        void deleteOperation() throws SQLException {
            MockHttpSender mock = new MockHttpSender();
            mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
            mock.enqueue(201, "");
            mock.enqueue(200, "{\"state\":\"UploadComplete\"}");
            mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":2,\"numberRecordsFailed\":0}");

            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);
            BulkApiClient.BulkResult result = client.delete("Account", List.of("001xx001", "001xx002"));

            assertEquals(2, result.successCount());
            assertEquals(0, result.failedCount());
            // First request is create with delete operation
            assertEquals("POST", mock.requests.get(0).method());
        }
    }

    // ─── Update flow ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Update operation")
    class UpdateTests {

        @Test
        @DisplayName("sends update operation with Id + field columns")
        void updateOperation() throws SQLException {
            MockHttpSender mock = successfulJobMock(2);
            BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 10);

            BulkApiClient.BulkResult result = client.update("Account",
                    List.of("Id", "Industry"),
                    List.of(List.of("001xx001", "Tech"), List.of("001xx002", "Finance")));

            assertEquals(2, result.successCount());
            assertEquals(0, result.failedCount());
        }
    }

    // ─── JSON helper ────────────────────────────────────────────────────

    @Nested
    @DisplayName("extractJsonValue")
    class JsonTests {

        @Test
        @DisplayName("extracts string value")
        void stringValue() {
            assertEquals("750xx", BulkApiClient.extractJsonValue(
                    "{\"id\":\"750xx\",\"state\":\"Open\"}", "id"));
        }

        @Test
        @DisplayName("extracts numeric value")
        void numericValue() {
            assertEquals("42", BulkApiClient.extractJsonValue(
                    "{\"numberRecordsProcessed\":42,\"other\":1}", "numberRecordsProcessed"));
        }

        @Test
        @DisplayName("returns null for missing key")
        void missingKey() {
            assertNull(BulkApiClient.extractJsonValue("{\"a\":\"b\"}", "missing"));
        }
    }

    // ─── CSV error parser ───────────────────────────────────────────────

    @Nested
    @DisplayName("parseCsvErrors")
    class CsvErrorTests {

        @Test
        @DisplayName("parses sf__Error column from CSV")
        void parseErrorColumn() {
            String csv = "\"sf__Id\",\"sf__Error\",\"Name\"\n"
                    + "\"\",\"FIELD_MISSING:Required\",\"\"\n";
            List<String> errors = BulkApiClient.parseCsvErrors(csv);
            assertEquals(1, errors.size());
            assertTrue(errors.get(0).contains("FIELD_MISSING"));
        }

        @Test
        @DisplayName("empty CSV returns no errors")
        void emptyInput() {
            assertEquals(List.of(), BulkApiClient.parseCsvErrors(""));
            assertEquals(List.of(), BulkApiClient.parseCsvErrors(null));
        }

        @Test
        @DisplayName("header-only CSV returns no errors")
        void headerOnly() {
            assertEquals(List.of(), BulkApiClient.parseCsvErrors("\"sf__Id\",\"sf__Error\"\n"));
        }
    }
}
