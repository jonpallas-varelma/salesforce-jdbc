package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.bulk.BulkApiClient;
import com.varelma.salesforce.jdbc.bulk.CsvWriter;
import com.varelma.salesforce.jdbc.ddl.ToolingApiClient;
import com.varelma.salesforce.jdbc.sql.SqlAst;

import org.junit.jupiter.api.Test;

import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the g9_support review-fix batch (findings F13, F14, F27, F46, F47, F80,
 * F81, F82). Each test exercises the fix without a live Salesforce org or network by driving the
 * client's public API through in-memory mock HTTP senders and inspecting the request bodies.
 */
class SupportReviewFixesTest {

    private static final String INSTANCE = "https://test.my.salesforce.com";
    private static final String API = "v62.0";

    // ─── Shared helpers ─────────────────────────────────────────────────

    /** Reads the string body of an HttpRequest built from BodyPublishers.ofString(...). */
    static String bodyOf(HttpRequest req) {
        if (req.bodyPublisher().isEmpty()) return "";
        AtomicReference<String> ref = new AtomicReference<>("");
        CountDownLatch latch = new CountDownLatch(1);
        req.bodyPublisher().get().subscribe(new Flow.Subscriber<>() {
            final List<ByteBuffer> bufs = new ArrayList<>();
            public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer b) { bufs.add(b); }
            public void onError(Throwable t) { latch.countDown(); }
            public void onComplete() {
                int total = 0;
                for (ByteBuffer b : bufs) total += b.remaining();
                byte[] arr = new byte[total];
                int off = 0;
                for (ByteBuffer b : bufs) { int r = b.remaining(); b.get(arr, off, r); off += r; }
                ref.set(new String(arr, StandardCharsets.UTF_8));
                latch.countDown();
            }
        });
        try { latch.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return ref.get();
    }

    /** Records requests (built eagerly so bodies/methods can be inspected) and replays responses. */
    static class RecordingSender implements BulkApiClient.HttpSender, ToolingApiClient.HttpSender {
        final List<HttpRequest> requests = new ArrayList<>();
        final Queue<SalesforceConnection.HttpResult> responses = new LinkedList<>();

        void enqueue(int status, String body) {
            responses.add(new SalesforceConnection.HttpResult(status, body));
        }

        @Override
        public SalesforceConnection.HttpResult send(HttpRequest.Builder builder) {
            requests.add(builder.build());
            SalesforceConnection.HttpResult r = responses.poll();
            return r != null ? r : new SalesforceConnection.HttpResult(200, "{}");
        }

        long patchCount() {
            return requests.stream().filter(r -> "PATCH".equals(r.method())).count();
        }
    }

    // ─── F13: Bulk update/upsert null → #N/A ─────────────────────────────

    @Test
    void csvWriterEmitsNullTokenForNullFields() {
        List<List<String>> rows = List.of(Arrays.asList("001", null));
        String csv = CsvWriter.toCsv(List.of("Id", "Industry"), rows, "#N/A");
        assertEquals("Id,Industry\n001,#N/A\n", csv);
    }

    @Test
    void csvWriterDefaultStillEmitsEmptyForNull() {
        List<List<String>> rows = List.of(Arrays.asList("001", null));
        assertEquals("Id,Industry\n001,\n", CsvWriter.toCsv(List.of("Id", "Industry"), rows));
    }

    @Test
    void bulkUpdateSendsNaForNullValue() throws SQLException {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}"); // create
        mock.enqueue(201, "");                                       // upload
        mock.enqueue(200, "{\"state\":\"UploadComplete\"}");         // close
        mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":1,\"numberRecordsFailed\":0}");

        BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 5);
        client.update("Account", List.of("Id", "Industry"),
                List.of(Arrays.asList("001", (String) null)));

        // Second request is the PUT that uploads the CSV.
        HttpRequest upload = mock.requests.get(1);
        assertEquals("PUT", upload.method());
        assertTrue(bodyOf(upload).contains("#N/A"), "update null must be sent as #N/A, not empty");
    }

    @Test
    void bulkInsertKeepsNullAsEmpty() throws SQLException {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
        mock.enqueue(201, "");
        mock.enqueue(200, "{\"state\":\"UploadComplete\"}");
        mock.enqueue(200, "{\"state\":\"JobComplete\",\"numberRecordsProcessed\":1,\"numberRecordsFailed\":0}");

        BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 5);
        client.insert("Account", List.of("Name", "Industry"),
                List.of(Arrays.asList("Acme", (String) null)));

        assertFalse(bodyOf(mock.requests.get(1)).contains("#N/A"), "insert null stays empty");
    }

    // ─── F14: PRIMARY KEY / UNIQUE set inline, no partial-metadata PATCH ──

    @Test
    void createTableWithPrimaryKeySetsFlagsInlineNoPatch() throws SQLException {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(201, "{\"id\":\"01Ixx\"}"); // object
        mock.enqueue(201, "{\"id\":\"00Nxx\"}"); // field

        ToolingApiClient client = new ToolingApiClient(mock, INSTANCE, API);
        var stmt = new SqlAst.CreateTableStatement("Product",
                List.of(new SqlAst.ColumnDefinition("Sku", "VARCHAR", 50, null, null, true, null)),
                List.of(new SqlAst.TableConstraint(SqlAst.ConstraintType.PRIMARY_KEY, null,
                        List.of("Sku"), null, null)));

        client.createTable(stmt);

        // Exactly two requests: object POST + field POST. No follow-up PATCH.
        assertEquals(2, mock.requests.size());
        assertEquals(0, mock.patchCount(), "no partial-metadata PATCH must be sent");
        String fieldBody = bodyOf(mock.requests.get(1));
        assertTrue(fieldBody.contains("\"unique\":true"), fieldBody);
        assertTrue(fieldBody.contains("\"externalId\":true"), fieldBody);
        // Required attributes must still be present (they'd be wiped by a partial PATCH).
        assertTrue(fieldBody.contains("\"label\":"), fieldBody);
        assertTrue(fieldBody.contains("\"type\":"), fieldBody);
    }

    @Test
    void createTableWithUniqueSetsUniqueNotExternalId() throws SQLException {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(201, "{\"id\":\"01Ixx\"}");
        mock.enqueue(201, "{\"id\":\"00Nxx\"}");

        ToolingApiClient client = new ToolingApiClient(mock, INSTANCE, API);
        var stmt = new SqlAst.CreateTableStatement("Widget",
                List.of(new SqlAst.ColumnDefinition("Code", "VARCHAR", 20, null, null, true, null)),
                List.of(new SqlAst.TableConstraint(SqlAst.ConstraintType.UNIQUE, null,
                        List.of("Code"), null, null)));

        client.createTable(stmt);

        String fieldBody = bodyOf(mock.requests.get(1));
        assertTrue(fieldBody.contains("\"unique\":true"), fieldBody);
        assertFalse(fieldBody.contains("\"externalId\":true"), fieldBody);
    }

    // ─── F27: findObjectFieldRange must not match key inside a string value ─

    @Test
    void findObjectFieldRangeSkipsMatchInsideStringValue() {
        String rec = "{\"attributes\":{\"type\":\"Contact\"},"
                + "\"Category__c\":\"Account\","
                + "\"Owner\":{\"Name\":\"Bob\"},"
                + "\"Account\":{\"Name\":\"Acme\"}}";
        int[] range = JsonUtil.findObjectFieldRange(rec, 0, rec.length() - 1, "Account");
        assertNotNull(range);
        String sub = rec.substring(range[0], range[1] + 1);
        assertTrue(sub.contains("Acme"), sub);
        assertFalse(sub.contains("Bob"), sub);
    }

    // ─── F46: poll timeout must NOT abort a still-running job ─────────────

    @Test
    void pollTimeoutDoesNotAbortJob() {
        // GET polls always return InProgress so the deadline is hit; count PATCH requests.
        RecordingSender mock = new RecordingSender() {
            @Override
            public SalesforceConnection.HttpResult send(HttpRequest.Builder builder) {
                HttpRequest req = builder.build();
                requests.add(req);
                switch (req.method()) {
                    case "POST": return new SalesforceConnection.HttpResult(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
                    case "PUT":  return new SalesforceConnection.HttpResult(201, "");
                    case "PATCH": return new SalesforceConnection.HttpResult(200, "{\"state\":\"UploadComplete\"}");
                    default:     return new SalesforceConnection.HttpResult(200, "{\"state\":\"InProgress\"}");
                }
            }
        };

        BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 1);
        client.setMaxPollMillis(1);

        SQLTimeoutException ex = assertThrows(SQLTimeoutException.class,
                () -> client.insert("Account", List.of("Name"), List.of(List.of("Acme"))));
        assertTrue(ex.getMessage().contains("partially processed"), ex.getMessage());
        // Only the close PATCH should have been sent — never an abort PATCH.
        assertEquals(1, mock.patchCount(), "timed-out job must not be aborted");
    }

    // ─── F47: DECIMAL/NUMERIC precision/scale clamped to Salesforce limits ─

    @Test
    void decimal38IsClampedTo18Digits() throws SQLException {
        String body = createFieldBody(new SqlAst.ColumnDefinition("Amount", "DECIMAL", null, 38, 10, true, null));
        assertTrue(body.contains("\"precision\":18"), body);
        assertTrue(body.contains("\"scale\":10"), body);
    }

    @Test
    void decimalWithoutScaleDefaultsToZero() throws SQLException {
        String body = createFieldBody(new SqlAst.ColumnDefinition("Qty", "DECIMAL", null, 9, null, true, null));
        assertTrue(body.contains("\"precision\":9"), body);
        assertTrue(body.contains("\"scale\":0"), body);
    }

    // ─── F81: Date/DateTime defaults become valid formulas; bad text rejected ─

    @Test
    void dateDefaultBecomesDateFormula() throws SQLException {
        String body = createFieldBody(new SqlAst.ColumnDefinition("StartDate", "DATE", null, null, null, true, "2025-01-01"));
        assertTrue(body.contains("DATE(2025,1,1)"), body);
    }

    @Test
    void dateTimeDefaultBecomesDateTimeValueFormula() throws SQLException {
        String body = createFieldBody(new SqlAst.ColumnDefinition("StartAt", "TIMESTAMP", null, null, null, true, "2025-01-01 10:30:00"));
        assertTrue(body.contains("DATETIMEVALUE("), body);
        assertTrue(body.contains("2025-01-01 10:30:00"), body);
    }

    @Test
    void textDefaultWithDoubleQuoteIsRejected() {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(201, "{\"id\":\"01Ixx\"}"); // object create succeeds
        ToolingApiClient client = new ToolingApiClient(mock, INSTANCE, API);
        var stmt = new SqlAst.CreateTableStatement("Note",
                List.of(new SqlAst.ColumnDefinition("Body", "VARCHAR", 100, null, null, true, "he said \"hi\"")),
                List.of());
        SQLException ex = assertThrows(SQLException.class, () -> client.createTable(stmt));
        assertTrue(ex.getMessage().toLowerCase().contains("double quote"), ex.getMessage());
    }

    // ─── F80: constructor rejects negative interval; unchecked failure aborts ─

    @Test
    void constructorRejectsNegativePollInterval() {
        // Negative would make Thread.sleep throw mid-job; reject at construction.
        assertThrows(IllegalArgumentException.class,
                () -> new BulkApiClient((b) -> new SalesforceConnection.HttpResult(200, "{}"), INSTANCE, API, -100));
        // Zero is legal (Thread.sleep(0) is a no-op) and used for tight/instant polling.
        assertDoesNotThrow(
                () -> new BulkApiClient((b) -> new SalesforceConnection.HttpResult(200, "{}"), INSTANCE, API, 0));
    }

    @Test
    void uncheckedFailureStillAbortsJob() {
        RecordingSender mock = new RecordingSender() {
            @Override
            public SalesforceConnection.HttpResult send(HttpRequest.Builder builder) {
                HttpRequest req = builder.build();
                requests.add(req);
                if ("PUT".equals(req.method())) {
                    throw new RuntimeException("simulated transport failure");
                }
                if ("POST".equals(req.method())) {
                    return new SalesforceConnection.HttpResult(200, "{\"id\":\"750xx\",\"state\":\"Open\"}");
                }
                return new SalesforceConnection.HttpResult(200, "{}"); // PATCH (abort)
            }
        };

        BulkApiClient client = new BulkApiClient(mock, INSTANCE, API, 5);
        assertThrows(RuntimeException.class,
                () -> client.insert("Account", List.of("Name"), List.of(List.of("Acme"))));
        // The compensation abort (a PATCH) must have been attempted despite the unchecked failure.
        assertEquals(1, mock.patchCount(), "unchecked failure must still trigger job abort");
    }

    // ─── F82: partial ALTER reports which actions were already applied ────

    @Test
    void alterTablePartialFailureReportsAppliedActions() {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(201, "{\"id\":\"00Nxx1\"}"); // ADD A succeeds
        mock.enqueue(400, "{\"message\":\"duplicate field B\"}"); // ADD B fails

        ToolingApiClient client = new ToolingApiClient(mock, INSTANCE, API);
        var stmt = new SqlAst.AlterTableStatement("Foo", List.of(
                new SqlAst.AddColumn(new SqlAst.ColumnDefinition("A", "INTEGER", null, null, null, true, null)),
                new SqlAst.AddColumn(new SqlAst.ColumnDefinition("B", "INTEGER", null, null, null, true, null))));

        SQLException ex = assertThrows(SQLException.class, () -> client.alterTable(stmt));
        assertTrue(ex.getMessage().contains("1 of 2"), ex.getMessage());
        assertTrue(ex.getMessage().contains("already applied"), ex.getMessage());
        assertTrue(ex.getMessage().contains("ADD A"), ex.getMessage());
    }

    // ─── helper: run createTable for a single column and return the field POST body ─

    private static String createFieldBody(SqlAst.ColumnDefinition col) throws SQLException {
        RecordingSender mock = new RecordingSender();
        mock.enqueue(201, "{\"id\":\"01Ixx\"}"); // object
        mock.enqueue(201, "{\"id\":\"00Nxx\"}"); // field
        ToolingApiClient client = new ToolingApiClient(mock, INSTANCE, API);
        client.createTable(new SqlAst.CreateTableStatement("T", List.of(col), List.of()));
        return bodyOf(mock.requests.get(1));
    }
}
