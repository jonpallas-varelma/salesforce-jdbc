package com.varelma.salesforce.jdbc.bulk;

import com.varelma.salesforce.jdbc.JsonUtil;
import com.varelma.salesforce.jdbc.SalesforceConnection;
import com.varelma.salesforce.jdbc.sql.SoqlUtil;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Salesforce Bulk API 2.0 ingest client.
 * <p>
 * Manages the full lifecycle: create job → upload CSV → close job → poll status → get results.
 * Uses a functional {@link HttpSender} interface for testability (no live connection needed in tests).
 * <p>
 * Zero external dependencies.
 */
public class BulkApiClient {

    /** Functional interface for sending HTTP requests — decoupled for testability. */
    @FunctionalInterface
    public interface HttpSender {
        SalesforceConnection.HttpResult send(HttpRequest.Builder builder) throws SQLException;
    }

    /** Result of a Bulk API ingest operation. */
    public record BulkResult(int successCount, int failedCount, List<String> errors) {}

    /** Bulk API 2.0 CSV token that explicitly sets a field to null (empty = "leave unchanged"). */
    static final String NULL_SENTINEL = "#N/A";

    private final HttpSender sender;
    private final String instanceUrl;
    // Note: SalesforceConstants.API_VERSION is available as an alternative constant value
    private final String apiVersion;
    private final long pollIntervalMs;
    /** Ceiling on how long {@link #pollUntilComplete} will wait before failing (default 5 min). */
    private long maxPollMillis = 300_000;

    /**
     * @param sender         HTTP request sender (typically {@code connection::sendRequest})
     * @param instanceUrl    Salesforce instance URL (e.g. {@code https://myorg.my.salesforce.com})
     * @param apiVersion     API version (e.g. {@code v62.0})
     * @param pollIntervalMs milliseconds between job status polls (e.g. 2000)
     */
    public BulkApiClient(HttpSender sender, String instanceUrl, String apiVersion, long pollIntervalMs) {
        if (pollIntervalMs < 0) {
            // A negative interval would make Thread.sleep() throw IllegalArgumentException mid-job,
            // bypassing the abort compensation. Fail fast at construction instead. Zero is allowed
            // (Thread.sleep(0) is a legal no-op) so callers can request tight polling.
            throw new IllegalArgumentException("pollIntervalMs must not be negative: " + pollIntervalMs);
        }
        this.sender = sender;
        this.instanceUrl = instanceUrl;
        this.apiVersion = apiVersion;
        this.pollIntervalMs = pollIntervalMs;
    }

    /** Sets the maximum time {@link #pollUntilComplete} waits before throwing a timeout. */
    public void setMaxPollMillis(long maxPollMillis) {
        if (maxPollMillis > 0) this.maxPollMillis = maxPollMillis;
    }

    // ─── Public operations ──────────────────────────────────────────────

    /**
     * Bulk-inserts rows into a Salesforce object.
     *
     * @param objectName Salesforce object API name (e.g. "Account")
     * @param columns    column names for the CSV header
     * @param rows       data rows (each list corresponds to one record)
     * @return result with success/failure counts and error details
     */
    public BulkResult insert(String objectName, List<String> columns, List<List<String>> rows) throws SQLException {
        String csv = CsvWriter.toCsv(columns, rows);
        return executeJob(objectName, "insert", csv);
    }

    /**
     * Bulk-updates rows in a Salesforce object.
     * The columns/rows must include an "Id" column with the record IDs to update.
     *
     * @param objectName Salesforce object API name
     * @param columns    column names (must include "Id")
     * @param rows       data rows with Id + fields to update
     * @return result with success/failure counts and error details
     */
    public BulkResult update(String objectName, List<String> columns, List<List<String>> rows) throws SQLException {
        // On update, an empty CSV field is ignored (field left unchanged); the literal #N/A is
        // required to set a field to null, so map null values to #N/A rather than empty.
        String csv = CsvWriter.toCsv(columns, rows, NULL_SENTINEL);
        return executeJob(objectName, "update", csv);
    }

    /**
     * Bulk-deletes records from a Salesforce object.
     *
     * @param objectName Salesforce object API name
     * @param ids        list of record IDs to delete
     * @return result with success/failure counts and error details
     */
    public BulkResult delete(String objectName, List<String> ids) throws SQLException {
        List<List<String>> rows = new ArrayList<>(ids.size());
        for (String id : ids) {
            rows.add(List.of(id));
        }
        String csv = CsvWriter.toCsv(List.of("Id"), rows);
        return executeJob(objectName, "delete", csv);
    }

    /**
     * Bulk-upserts rows into a Salesforce object using an external ID field.
     * <p>
     * If a record with the given external ID value exists, it is updated.
     * Otherwise, a new record is created.
     *
     * @param objectName     Salesforce object API name (e.g. "Account")
     * @param externalIdField the external ID field name (e.g. "ExternalId__c")
     * @param columns        column names for the CSV header (must include the external ID field)
     * @param rows           data rows (each list corresponds to one record)
     * @return result with success/failure counts and error details
     */
    public BulkResult upsert(String objectName, String externalIdField,
                              List<String> columns, List<List<String>> rows) throws SQLException {
        // Upsert follows the same "empty means unchanged" rule as update — map null to #N/A.
        String csv = CsvWriter.toCsv(columns, rows, NULL_SENTINEL);
        return executeUpsertJob(objectName, externalIdField, csv);
    }

    // ─── Internal lifecycle ─────────────────────────────────────────────

    /**
     * Executes the full Bulk API 2.0 ingest lifecycle.
     */
    private BulkResult executeJob(String objectName, String operation, String csvData) throws SQLException {
        // 1. Create job
        String jobId = createJob(objectName, operation);

        try {
            // 2. Upload CSV data
            uploadCsv(jobId, csvData);

            // 3. Close job (trigger processing)
            closeJob(jobId);

            // 4. Poll until complete
            JobStatus status = pollUntilComplete(jobId);

            // 5. Get failed results if any
            List<String> errors = List.of();
            if (status.numberRecordsFailed > 0) {
                errors = getFailedResults(jobId);
            }

            return new BulkResult(status.numberRecordsProcessed - status.numberRecordsFailed,
                    status.numberRecordsFailed, errors);

        } catch (RuntimeException | SQLException e) {
            // Best-effort abort on failure. Catch RuntimeException too so an unchecked failure
            // (e.g. HTTP/URI layer) does not leave the ingest job open on Salesforce.
            // EXCEPTION: a poll timeout means the job is still processing server-side — aborting it
            // would commit partial data and drop the remainder, so leave it running.
            if (!(e instanceof java.sql.SQLTimeoutException)) {
                try { abortJob(jobId); } catch (Exception ignored) {}
            }
            throw e;
        }
    }

    /**
     * Executes the full Bulk API 2.0 ingest lifecycle for upsert operations.
     * Includes the externalIdFieldName in the job creation.
     */
    private BulkResult executeUpsertJob(String objectName, String externalIdField, String csvData) throws SQLException {
        String jobId = createUpsertJob(objectName, externalIdField);

        try {
            uploadCsv(jobId, csvData);
            closeJob(jobId);
            JobStatus status = pollUntilComplete(jobId);
            List<String> errors = List.of();
            if (status.numberRecordsFailed > 0) {
                errors = getFailedResults(jobId);
            }
            return new BulkResult(status.numberRecordsProcessed - status.numberRecordsFailed,
                    status.numberRecordsFailed, errors);
        } catch (RuntimeException | SQLException e) {
            // See executeJob: abort on failure, but never abort a job that only timed out.
            if (!(e instanceof java.sql.SQLTimeoutException)) {
                try { abortJob(jobId); } catch (Exception ignored) {}
            }
            throw e;
        }
    }

    /**
     * Creates a Bulk API 2.0 upsert job with the external ID field name.
     */
    String createUpsertJob(String objectName, String externalIdField) throws SQLException {
        SoqlUtil.requireValidIdentifier(objectName);
        SoqlUtil.requireValidIdentifier(externalIdField);
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest";
        String body = "{\"object\":\"" + JsonUtil.escapeJsonString(objectName) + "\","
                + "\"operation\":\"upsert\","
                + "\"externalIdFieldName\":\"" + JsonUtil.escapeJsonString(externalIdField) + "\","
                + "\"contentType\":\"CSV\","
                + "\"lineEnding\":\"LF\"}";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));

        SalesforceConnection.HttpResult result = sender.send(req);
        if (result.statusCode() != 200) {
            throw new SQLException("Bulk API: failed to create upsert job (HTTP " + result.statusCode() + "): " + result.body());
        }

        String jobId = extractJsonValue(result.body(), "id");
        if (jobId == null || jobId.isEmpty()) {
            throw new SQLException("Bulk API: no job ID in response: " + result.body());
        }
        return jobId;
    }

    /**
     * Step 1: Create a Bulk API 2.0 ingest job.
     * POST /services/data/vXX.X/jobs/ingest
     */
    String createJob(String objectName, String operation) throws SQLException {
        SoqlUtil.requireValidIdentifier(objectName);
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest";
        String body = "{\"object\":\"" + JsonUtil.escapeJsonString(objectName) + "\","
                + "\"operation\":\"" + JsonUtil.escapeJsonString(operation) + "\","
                + "\"contentType\":\"CSV\","
                + "\"lineEnding\":\"LF\"}";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));

        SalesforceConnection.HttpResult result = sender.send(req);
        if (result.statusCode() != 200) {
            throw new SQLException("Bulk API: failed to create job (HTTP " + result.statusCode() + "): " + result.body());
        }

        String jobId = extractJsonValue(result.body(), "id");
        if (jobId == null || jobId.isEmpty()) {
            throw new SQLException("Bulk API: no job ID in response: " + result.body());
        }
        return jobId;
    }

    /**
     * Step 2: Upload CSV data to the job.
     * PUT /services/data/vXX.X/jobs/ingest/{jobId}/batches
     */
    void uploadCsv(String jobId, String csvData) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest/" + jobId + "/batches";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "text/csv")
                .PUT(HttpRequest.BodyPublishers.ofString(csvData));

        SalesforceConnection.HttpResult result = sender.send(req);
        if (result.statusCode() != 201) {
            throw new SQLException("Bulk API: failed to upload CSV (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    /**
     * Step 3: Close the job to trigger processing.
     * PATCH /services/data/vXX.X/jobs/ingest/{jobId}
     */
    void closeJob(String jobId) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest/" + jobId;
        String body = "{\"state\":\"UploadComplete\"}";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body));

        SalesforceConnection.HttpResult result = sender.send(req);
        if (result.statusCode() != 200) {
            throw new SQLException("Bulk API: failed to close job (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    /**
     * Step 4: Poll job status until it reaches a terminal state.
     * GET /services/data/vXX.X/jobs/ingest/{jobId}
     */
    JobStatus pollUntilComplete(String jobId) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest/" + jobId;
        // Bound the wait so a server-side hang (or an unrecognised state) can't block the JDBC
        // thread forever; previously this was an unconditional while(true) loop.
        long deadline = System.nanoTime() + maxPollMillis * 1_000_000L;

        while (true) {
            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET();

            SalesforceConnection.HttpResult result = sender.send(req);
            if (result.statusCode() != 200) {
                throw new SQLException("Bulk API: failed to poll job status (HTTP " + result.statusCode() + "): " + result.body());
            }

            String state = extractJsonValue(result.body(), "state");
            if ("JobComplete".equals(state)) {
                int processed = parseIntSafe(extractJsonValue(result.body(), "numberRecordsProcessed"));
                int failed = parseIntSafe(extractJsonValue(result.body(), "numberRecordsFailed"));
                return new JobStatus(state, processed, failed);
            }
            if ("Failed".equals(state) || "Aborted".equals(state)) {
                throw new SQLException("Bulk API job " + state + ": " + result.body());
            }

            if (System.nanoTime() >= deadline) {
                throw new java.sql.SQLTimeoutException("Bulk API job " + jobId
                        + " did not complete within " + maxPollMillis + " ms (last state: " + state
                        + "); the job is still running server-side and data may be partially processed"
                        + " — check job " + jobId + " for final status");
            }

            // InProgress or UploadComplete — keep polling
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("Bulk API poll interrupted", e);
            }
        }
    }

    /**
     * Step 5: Retrieve failed record details.
     * GET /services/data/vXX.X/jobs/ingest/{jobId}/failedResults
     */
    List<String> getFailedResults(String jobId) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest/" + jobId + "/failedResults";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET();

        SalesforceConnection.HttpResult result = sender.send(req);
        if (result.statusCode() != 200) {
            return List.of("Failed to retrieve error details (HTTP " + result.statusCode() + ")");
        }

        return parseCsvErrors(result.body());
    }

    /**
     * Abort a job (best-effort, used during error cleanup).
     */
    private void abortJob(String jobId) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/jobs/ingest/" + jobId;
        String body = "{\"state\":\"Aborted\"}";

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body));

        sender.send(req); // ignore result — best effort
    }

    // ─── Helper types ───────────────────────────────────────────────────

    /** Internal record for job polling status. */
    record JobStatus(String state, int numberRecordsProcessed, int numberRecordsFailed) {}

    // ─── JSON / CSV parsing helpers ─────────────────────────────────────

    /**
     * Cheap JSON string value extractor. Finds "key":"value" in a JSON string.
     * Good enough for flat Bulk API responses (no nesting needed).
     */
    static String extractJsonValue(String json, String key) {
        return com.varelma.salesforce.jdbc.JsonUtil.extractJsonValue(json, key);
    }

    /**
     * Parses the Bulk API failed results CSV into error descriptions.
     * Format: CSV with columns like sf__Id, sf__Error, then the original fields.
     * Each non-header row is one failed record.
     */
    static List<String> parseCsvErrors(String csv) {
        if (csv == null || csv.isBlank()) return List.of();

        List<String> errors = new ArrayList<>();
        // Quote-aware record split: a failedResults row echoes the original fields, which may
        // contain embedded newlines inside quotes. Splitting on raw '\n' corrupted such records.
        List<String> lines = splitCsvRecords(csv);
        if (lines.size() <= 1) return List.of(); // header only, no errors

        // Find the sf__Error column index from header
        String[] headers = parseCsvLine(lines.get(0));
        int errorIdx = -1;
        for (int i = 0; i < headers.length; i++) {
            if ("sf__Error".equals(headers[i])) {
                errorIdx = i;
                break;
            }
        }

        for (int row = 1; row < lines.size(); row++) {
            String line = lines.get(row);
            if (line.isBlank()) continue;

            if (errorIdx >= 0) {
                String[] fields = parseCsvLine(line);
                if (errorIdx < fields.length) {
                    errors.add("Row " + row + ": " + fields[errorIdx]);
                } else {
                    errors.add("Row " + row + ": " + line);
                }
            } else {
                errors.add("Row " + row + ": " + line);
            }
        }
        return errors;
    }

    /**
     * Splits a CSV document into logical records (RFC 4180): a record boundary is a newline
     * that occurs <em>outside</em> a quoted field. Doubled quotes ("") inside a quote are
     * preserved for {@link #parseCsvLine}. Handles both {@code \n} and {@code \r\n} endings.
     */
    static List<String> splitCsvRecords(String csv) {
        List<String> records = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (inQuotes) {
                if (c == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    cur.append('"').append('"'); // escaped quote — keep both for the field parser
                    i++;
                } else if (c == '"') {
                    inQuotes = false;
                    cur.append(c);
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
                cur.append(c);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') i++; // \r\n
                records.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) records.add(cur.toString());
        return records;
    }

    /**
     * Simple CSV line parser that handles quoted fields.
     */
    static String[] parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        int i = 0;
        while (i <= line.length()) {
            if (i == line.length()) {
                fields.add("");
                break;
            }
            if (line.charAt(i) == '"') {
                // Quoted field
                StringBuilder sb = new StringBuilder();
                i++; // skip opening quote
                while (i < line.length()) {
                    if (line.charAt(i) == '"') {
                        if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                            sb.append('"');
                            i += 2;
                        } else {
                            i++; // skip closing quote
                            break;
                        }
                    } else {
                        sb.append(line.charAt(i));
                        i++;
                    }
                }
                fields.add(sb.toString());
                if (i < line.length() && line.charAt(i) == ',') i++; // skip comma
            } else {
                // Unquoted field
                int comma = line.indexOf(',', i);
                if (comma < 0) {
                    fields.add(line.substring(i));
                    break;
                } else {
                    fields.add(line.substring(i, comma));
                    i = comma + 1;
                }
            }
        }
        return fields.toArray(new String[0]);
    }

    private static int parseIntSafe(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
