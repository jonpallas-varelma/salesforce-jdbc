package com.varelma.salesforce.jdbc;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;
import com.varelma.salesforce.jdbc.bulk.BulkApiClient;
import com.varelma.salesforce.jdbc.ddl.ToolingApiClient;
import com.varelma.salesforce.jdbc.sql.*;
import com.varelma.salesforce.jdbc.sql.JoinTranslator.JoinAnalysis;

/**
 * JDBC Statement that executes SOQL queries against the Salesforce REST API.
 * Uses a SQL parser pipeline: SQL → AST → SOQL translation → REST API.
 * Falls back to client-side execution for features SOQL can't handle (JOINs, UNION, etc.).
 */
public class SalesforceStatement implements Statement {

    static final String API_VERSION = SalesforceConstants.API_VERSION;
    // SoqlTranslator is stateless/thread-safe; a per-instance copy is kept only for locality
    private final SoqlTranslator translator = new SoqlTranslator();
    private static final Logger LOG = Logger.getLogger(SalesforceStatement.class.getName());

    final SalesforceConnection connection;
    // close() may be invoked from another thread than the one executing (watchdogs, and the
    // Connection.close() cascade run by pool maintenance threads), so every transition of the
    // result/batch state below is a cross-thread handoff guarded by this lock. The lock is
    // never held across network I/O: execute paths do their HTTP work unlocked and then
    // install results under the lock, re-checking 'closed' so a concurrent close() cannot
    // orphan a freshly created ResultSet.
    private final Object lock = new Object();
    private String lastInsertedId; // confined to the executing thread (close() never touches it)
    private ResultSet lastResultSet;  // guarded by lock
    private int lastUpdateCount = -1; // guarded by lock
    // volatile: written by cross-thread close(), read by every checkClosed()/isClosed()
    private volatile boolean closed = false;
    // volatile: written by cross-thread cancel(), polled between HTTP round-trips by the
    // executing thread; reset at the start of each new execution.
    private volatile boolean cancelled = false;
    private final List<String> batchStatements = new ArrayList<>(); // guarded by lock

    private BulkApiClient bulkClient;
    private ToolingApiClient toolingClient;
    private int fetchSize = 2000; // maps to Salesforce batchSize header (200–2000)
    private int maxRows = 0;      // 0 = unlimited (JDBC setMaxRows)
    private int queryTimeout = 0; // seconds; 0 = no limit (JDBC setQueryTimeout)

    public SalesforceStatement(SalesforceConnection connection) {
        this.connection = connection;
    }

    /** Throws if this statement has been closed, per the JDBC contract. */
    protected void checkClosed() throws SQLException {
        if (closed) {
            throw new SQLException("Statement is closed");
        }
    }

    /**
     * Throws if cancel() was invoked (from any thread, per the JDBC contract) since the current
     * execution began. Polled between HTTP round-trips — before each SOQL query and each Bulk
     * API call — so a cancelled multi-query execution or bulk poll loop stops within one
     * round-trip instead of running to completion.
     */
    final void checkCancelled() throws SQLException {
        if (cancelled) {
            // Consume the flag as it fires: exactly one delivered cancellation aborts the
            // execution, and compensation I/O that runs while unwinding (e.g. BulkApiClient
            // aborting the server-side job) still goes through this same sender instead of
            // being re-cancelled into oblivion.
            cancelled = false;
            throw new SQLException("Statement was cancelled");
        }
    }

    /**
     * Sets the current result state so getResultSet()/getUpdateCount() stay consistent.
     * Exposed to subclasses (CallableStatement) that execute outside the normal pipeline.
     */
    protected void setResultState(ResultSet rs, int updateCount) {
        synchronized (lock) {
            if (closed) {
                // A cross-thread close() won the race against this execution's I/O: don't
                // resurrect state on the closed statement, and don't leak the fresh ResultSet.
                if (rs != null) {
                    try { rs.close(); } catch (SQLException ignore) { /* best effort */ }
                }
                return;
            }
            this.lastResultSet = rs;
            this.lastUpdateCount = updateCount;
        }
    }

    /**
     * Publishes the outcome of an execution, re-checking 'closed' under the lock so a close()
     * racing the (unlocked) network I/O cannot leave the freshly created ResultSet orphaned:
     * if the statement was closed mid-execute, the new ResultSet is closed here and the JDBC
     * "Statement is closed" error is raised to the executing caller.
     */
    private void installResult(ResultSet rs, int updateCount) throws SQLException {
        synchronized (lock) {
            if (closed) {
                if (rs != null) {
                    try { rs.close(); } catch (SQLException ignore) { /* best effort */ }
                }
                throw new SQLException("Statement is closed");
            }
            this.lastResultSet = rs;
            this.lastUpdateCount = updateCount;
        }
    }

    /**
     * Implicitly closes the statement's current open ResultSet, per the JDBC rule that
     * every execution method and getMoreResults() closes the prior ResultSet. Best-effort.
     */
    private void closeLastResultSet() {
        ResultSet toClose;
        synchronized (lock) {
            toClose = lastResultSet;
            lastResultSet = null;
        }
        if (toClose != null) {
            try { toClose.close(); } catch (SQLException ignore) { /* best effort */ }
        }
    }

    /**
     * Applies setMaxRows() by appending a SOQL {@code LIMIT} when the query has none, so the
     * server returns at most {@code maxRows} rows (and pagination stops). A query that already
     * carries an explicit LIMIT is left untouched.
     */
    String applyMaxRowsLimit(String soql) {
        if (maxRows <= 0 || soql == null) return soql;
        if (soql.toUpperCase(java.util.Locale.ROOT).contains(" LIMIT ")) return soql;
        return soql + " LIMIT " + maxRows;
    }

    /** Returns true if streaming mode is enabled in connection properties. */
    private boolean isStreamingEnabled() {
        return connection != null && "true".equalsIgnoreCase(connection.getProperty("streaming"));
    }

    // ─── Bulk API routing helpers ───────────────────────────────────────

    /** Lazy-initialises the Bulk API 2.0 client. */
    private BulkApiClient getBulkClient() {
        if (bulkClient == null) {
            long pollMs = parseLongSafe(connection.getProperty("bulkPollIntervalMs"), 2000);
            // The sender wrapper polls the cancel flag so a cross-thread cancel() breaks the
            // bulk job's poll loop at its next HTTP call instead of running out the clock
            // (bulk polling can otherwise legitimately take minutes).
            bulkClient = new BulkApiClient(req -> {
                checkCancelled();
                return connection.sendRequest(req);
            }, connection.getInstanceUrl(), API_VERSION, pollMs);
            // Configurable overall poll ceiling (BulkApiClient defaults to 5 min). Large ingest
            // jobs on a busy org routinely exceed 5 minutes; without this a healthy in-progress
            // job would time out and be abandoned. bulkMaxPollMs=0/absent keeps the default.
            long maxPollMs = parseLongSafe(connection.getProperty("bulkMaxPollMs"), 0);
            if (maxPollMs > 0) bulkClient.setMaxPollMillis(maxPollMs);
        }
        return bulkClient;
    }

    /** Returns true if the useBulkApi switch is enabled in connection properties. */
    private boolean isBulkEnabled() {
        return connection != null && "true".equalsIgnoreCase(connection.getProperty("useBulkApi"));
    }

    /** Returns the row-count threshold above which Bulk API is used. */
    private int getBulkThreshold() {
        return (int) parseLongSafe(connection.getProperty("bulkThreshold"), 200);
    }

    /** Returns true if Bulk API should be used for this operation. */
    private boolean shouldUseBulk(int rowCount) {
        return isBulkEnabled() && rowCount > getBulkThreshold();
    }

    private static long parseLongSafe(String s, long defaultVal) {
        if (s == null || s.isEmpty()) return defaultVal;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return defaultVal; }
    }

    // ─── DDL / Tooling API helpers ────────────────────────────────────────

    /** Lazy-initialises the Tooling API client. */
    private ToolingApiClient getToolingClient() {
        if (toolingClient == null) {
            toolingClient = new ToolingApiClient(connection::sendRequest,
                    connection.getInstanceUrl(), API_VERSION);
        }
        return toolingClient;
    }

    // ─── CALL statement execution ─────────────────────────────────────────

    /**
     * Executes a CALL statement by invoking the Apex REST endpoint.
     * CALL procedureName(arg1, arg2) → POST /services/apexrest/procedureName
     */
    private int executeCallStatement(SqlAst.CallStatement call) throws SQLException {
        // Validate before concatenating into the REST URL path — the parser accepts
        // arbitrary chars inside a double-quoted identifier, so an unvalidated name could
        // traverse out of the Apex REST namespace ('/', '..', '?', '#', spaces, ...).
        validateApexProcedureName(call.procedureName());
        String instanceUrl = connection.getInstanceUrl();
        String apexUrl = instanceUrl + "/services/apexrest/" + call.procedureName();

        // Build JSON body from arguments
        String jsonBody;
        if (call.arguments().isEmpty()) {
            jsonBody = "{}";
        } else {
            StringBuilder json = new StringBuilder("{\"args\":[");
            for (int i = 0; i < call.arguments().size(); i++) {
                if (i > 0) json.append(",");
                SqlAst.Expression arg = call.arguments().get(i);
                if (arg instanceof SqlAst.Literal lit) {
                    switch (lit.type()) {
                        case NULL -> json.append("null");
                        case BOOLEAN -> json.append(lit.value());
                        case NUMBER -> json.append(lit.value());
                        case STRING -> json.append("\"").append(escapeJsonString((String) lit.value())).append("\"");
                    }
                } else if (arg instanceof SqlAst.Parameter) {
                    json.append("null"); // placeholder — should be bound via CallableStatement
                } else {
                    json.append("null");
                }
            }
            json.append("]}");
            jsonBody = json.toString();
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(apexUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

        SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

        if (result.statusCode() < 200 || result.statusCode() >= 300) {
            throw new SQLException("Apex REST call to '" + call.procedureName()
                    + "' failed (HTTP " + result.statusCode() + "): " + result.body());
        }

        // Only treat the body as an update count when it is genuinely a bare integer.
        // Apex REST endpoints almost always return JSON (object/array/quoted string), so
        // fabricating a count of 1 reported a wrong number of affected rows. Return 0
        // ("no rows affected / unknown") for non-numeric bodies rather than a made-up count.
        String body = result.body() == null ? "" : result.body().trim();
        try {
            return Integer.parseInt(body);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Validates an Apex REST procedure name for safe inclusion in the URL path.
     * Apex REST mappings may be multi-segment (e.g. {@code parent/child}) and their segments
     * are URL-path tokens rather than Salesforce identifiers — Apex {@code @RestResource}
     * urlMappings routinely use hyphens (e.g. {@code loan-calculator}). Each slash-delimited
     * segment must therefore be a non-empty run of URL-path-safe characters
     * ({@code [A-Za-z0-9_-]}); this rejects path traversal ({@code ..}, since '.' is disallowed),
     * empty segments, and every URL metacharacter ({@code / ? # & space} etc.) that could
     * redirect the request off the Apex REST namespace.
     */
    private static final java.util.regex.Pattern APEX_SEGMENT =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");

    static void validateApexProcedureName(String name) throws SQLException {
        if (name == null || name.isEmpty()) {
            throw new SQLException("Procedure name is empty");
        }
        for (String segment : name.split("/", -1)) {
            if (!APEX_SEGMENT.matcher(segment).matches()) {
                throw new SQLException("Invalid Apex procedure name segment: '" + segment + "'");
            }
        }
    }

    // ─── MERGE / UPSERT execution ────────────────────────────────────────

    /**
     * Executes a MERGE/UPSERT statement using the Salesforce upsert REST endpoint.
     * <pre>
     * UPSERT INTO Account (ExternalId__c, Name, Industry)
     *     VALUES ('EXT001', 'Acme', 'Tech')
     *     ON ExternalId__c
     * </pre>
     * Maps to: {@code PATCH /services/data/v62.0/sobjects/Account/ExternalId__c/EXT001}
     * with JSON body: {@code {"Name":"Acme","Industry":"Tech"}}
     * <p>
     * For multi-row MERGE/UPSERT with Bulk API enabled, routes to Bulk API 2.0
     * upsert operation.
     */
    private int executeMerge(SqlAst.MergeStatement merge) throws SQLException {
        String objectName = merge.table();
        SoqlUtil.requireValidIdentifier(objectName);
        String keyField = merge.keyField();
        // The key field is concatenated into the upsert REST URL path, so it must be a
        // valid identifier (not just present in the column list) — otherwise a quoted
        // identifier carrying '/' or '..' could redirect the PATCH to another record/object.
        SoqlUtil.requireValidIdentifier(keyField);
        List<String> columns = merge.columns();

        // Validate key field is in the column list
        int keyIndex = -1;
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(keyField)) {
                keyIndex = i;
                break;
            }
        }
        if (keyIndex < 0) {
            throw new SQLException("Key field '" + keyField + "' must be present in the column list");
        }

        // Bulk API routing for multi-row MERGE
        if (shouldUseBulk(merge.valueRows().size())) {
            return executeBulkMerge(objectName, keyField, columns, merge.valueRows());
        }

        // Multi-row MERGE below the Bulk threshold: batch via the Composite API instead of
        // one HTTP PATCH per row (N+1). Single-row keeps the direct PATCH below.
        if (merge.valueRows().size() > 1) {
            return executeCompositeMerge(objectName, keyField, keyIndex, columns, merge.valueRows());
        }

        int totalUpserted = 0;
        for (List<SqlAst.Expression> valueRow : merge.valueRows()) {
            if (columns.size() != valueRow.size()) {
                throw new SQLException("Column count (" + columns.size()
                        + ") does not match value count (" + valueRow.size() + ")");
            }

            // Extract key value from the value row
            String keyValue = literalToString(valueRow.get(keyIndex));
            if (keyValue == null) {
                throw new SQLException("Key field value cannot be NULL for MERGE/UPSERT");
            }

            // Build JSON body with all columns EXCEPT the key field
            StringBuilder json = new StringBuilder("{");
            boolean first = true;
            for (int i = 0; i < columns.size(); i++) {
                if (i == keyIndex) continue; // skip key field in the body
                if (!first) json.append(",");
                first = false;
                json.append("\"").append(escapeJsonString(columns.get(i))).append("\":");
                emitJsonValue(json, valueRow.get(i));
            }
            json.append("}");

            // PATCH /services/data/v62.0/sobjects/{Object}/{KeyField}/{KeyValue}
            String instanceUrl = connection.getInstanceUrl();
            String upsertUrl = instanceUrl + "/services/data/" + API_VERSION
                    + "/sobjects/" + objectName + "/" + keyField + "/" + URLEncoder.encode(keyValue, StandardCharsets.UTF_8);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(upsertUrl))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json.toString()));

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            // 200 = updated, 201 = created, 204 = updated (no content)
            if (result.statusCode() == 200 || result.statusCode() == 201 || result.statusCode() == 204) {
                if (result.statusCode() == 201) {
                    lastInsertedId = extractJsonValue(result.body(), "id");
                }
                totalUpserted++;
            } else {
                throw new SQLException("Salesforce UPSERT failed (HTTP " + result.statusCode() + "): "
                        + result.body());
            }
        }

        return totalUpserted;
    }

    /**
     * Executes a multi-row MERGE/UPSERT via Bulk API 2.0 upsert operation.
     */
    private int executeBulkMerge(String objectName, String keyField,
                                  List<String> columns, List<List<SqlAst.Expression>> valueRows) throws SQLException {
        List<List<String>> csvRows = new ArrayList<>(valueRows.size());
        for (List<SqlAst.Expression> valueRow : valueRows) {
            List<String> row = new ArrayList<>(valueRow.size());
            for (SqlAst.Expression expr : valueRow) {
                row.add(literalToString(expr));
            }
            csvRows.add(row);
        }
        BulkApiClient.BulkResult result = getBulkClient().upsert(objectName, keyField, columns, csvRows);
        if (result.failedCount() > 0 && !result.errors().isEmpty()) {
            throw new SQLException("Bulk MERGE/UPSERT: " + result.failedCount() + " records failed. "
                    + "First error: " + result.errors().get(0));
        }
        return result.successCount();
    }

    /**
     * Executes a multi-row MERGE/UPSERT via the Composite API (25 subrequests/call) rather
     * than one PATCH per row. Each subrequest is an upsert PATCH keyed on {@code keyField}.
     */
    private int executeCompositeMerge(String objectName, String keyField, int keyIndex,
                                      List<String> columns, List<List<SqlAst.Expression>> valueRows) throws SQLException {
        // Pre-build the per-row upsert paths and bodies (validating arity/keys up front).
        List<String> urls = new ArrayList<>(valueRows.size());
        List<String> bodies = new ArrayList<>(valueRows.size());
        String apiBase = "/services/data/" + API_VERSION;
        for (List<SqlAst.Expression> valueRow : valueRows) {
            if (columns.size() != valueRow.size()) {
                throw new SQLException("Column count (" + columns.size()
                        + ") does not match value count (" + valueRow.size() + ")");
            }
            String keyValue = literalToString(valueRow.get(keyIndex));
            if (keyValue == null) {
                throw new SQLException("Key field value cannot be NULL for MERGE/UPSERT");
            }
            urls.add(apiBase + "/sobjects/" + objectName + "/" + keyField + "/"
                    + URLEncoder.encode(keyValue, StandardCharsets.UTF_8));

            StringBuilder json = new StringBuilder("{");
            boolean first = true;
            for (int i = 0; i < columns.size(); i++) {
                if (i == keyIndex) continue;
                if (!first) json.append(",");
                first = false;
                json.append("\"").append(escapeJsonString(columns.get(i))).append("\":");
                emitJsonValue(json, valueRow.get(i));
            }
            json.append("}");
            bodies.add(json.toString());
        }

        String instanceUrl = connection.getInstanceUrl();
        int[] upserted = {0};
        CompositeApi.executeInChunks(connection, instanceUrl, apiBase, urls.size(),
                i -> {
                    checkCancelled(); // polled between composite chunks so cancel() can stop a large UPSERT
                    return "{\"method\":\"PATCH\",\"url\":\"" + urls.get(i) + "\","
                            + "\"referenceId\":\"ups_" + i + "\","
                            + "\"body\":" + bodies.get(i) + "}";
                },
                (cs, ce, result) -> {
                    if (result.statusCode() != 200) {
                        throw new SQLException("Composite UPSERT failed (HTTP " + result.statusCode() + "): "
                                + result.body());
                    }
                    int failures = countCompositeFailures(result.body());
                    if (failures > 0) {
                        throw new SQLException("UPSERT failed for " + failures + " row(s): " + result.body());
                    }
                    upserted[0] += countCompositeSuccesses(result.body());
                });
        return upserted[0];
    }

    /**
     * Checks if the SQL string uses the native SOQL pass-through prefix.
     * Supported prefixes: "/* soql * /" and "/*soql* /" (with or without spaces).
     */
    static boolean isNativeSoql(String sql) {
        if (sql == null) return false;
        String trimmed = sql.trim();
        return trimmed.startsWith("/* soql */") || trimmed.startsWith("/*soql*/");
    }

    /**
     * Extracts the native SOQL query from a pass-through string.
     * Strips the /* soql * / prefix and returns the remaining SOQL.
     * Returns null if the input is not a native SOQL pass-through.
     */
    static String extractNativeSoql(String sql) {
        if (!isNativeSoql(sql)) return null;
        String trimmed = sql.trim();
        return trimmed.substring(trimmed.indexOf("*/") + 2).trim();
    }

    @Override public ResultSet executeQuery(String sql) throws SQLException {
        checkClosed();
        cancelled = false; // a cancel() only affects the execution it interrupts
        lastInsertedId = null; // generated keys belong to the most recent INSERT only
        closeLastResultSet(); // JDBC: an execution method implicitly closes the prior ResultSet
        ResultSet rs = doExecuteQuery(sql);
        // Keep getResultSet()/getUpdateCount() consistent with the most recent execution.
        installResult(rs, -1);
        return rs;
    }

    private ResultSet doExecuteQuery(String sql) throws SQLException {
        try {
            // Native SOQL pass-through: /* soql */ prefix bypasses the SQL parser entirely
            if (isNativeSoql(sql)) {
                String nativeSoql = extractNativeSoql(sql);
                if (nativeSoql == null || nativeSoql.isEmpty()) {
                    throw new SQLException("Empty SOQL after /* soql */ prefix");
                }
                return executeSoqlQuery(nativeSoql);
            }

            // Intercept INFORMATION_SCHEMA queries before parsing
            String trimmedSql = sql.trim();
            String upperSql = trimmedSql.toUpperCase(java.util.Locale.ROOT);
            if (upperSql.contains("INFORMATION_SCHEMA")) {
                return handleInformationSchema(sql);
            }

            // Parse SQL through the parser pipeline
            SqlAst.Statement stmt = parseSql(sql);
            SoqlTranslator.TranslationResult translation = translator.translate(stmt);

            // If client-side execution needed (JOINs, UNION, etc.), try JOIN-to-SOQL first
            if (translation.needsClientSide()) {
                // Try JOIN-to-SOQL translation (child-to-parent dot notation)
                if (stmt instanceof SqlAst.SelectStatement sel
                        && sel.from() != null && sel.from().joins().size() == 1) {
                    ResultSet joinResult = tryJoinTranslation(sel);
                    if (joinResult != null) return joinResult;
                }
                // Fallback to client-side QueryExecutor. The field expander lets a client-side
                // SELECT * / alias.* fetch the real field list (via describe) instead of Id-only.
                QueryExecutor executor = new QueryExecutor(this::executeSoqlQuery, this::describeFields);
                return executor.execute(stmt);
            }

            // Handle SELECT * expansion
            String soql = translation.soql();
            if (translation.hasWildcard() && translation.tableName() != null) {
                soql = expandWildcard(soql, translation.tableName());
            }

            // Honour setMaxRows() by bounding the query server-side (only in this user-facing
            // SELECT path — internal id-discovery queries must not be capped).
            ResultSet rs = executeSoqlQuery(applyMaxRowsLimit(soql));

            // Enrich ResultSet with type info from Describe API when table name is known
            if (translation.tableName() != null && rs instanceof SalesforceResultSet sfrs) {
                enrichWithTypeInfo(sfrs, translation.tableName());
            }

            return rs;

        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to execute query: " + e.getMessage(), e);
        }
    }

    /**
     * Enriches a ResultSet with column type information from the Describe API.
     * If the describe data is not available (e.g., describe fails), falls back
     * to the default VARCHAR typing — this is a best-effort enhancement.
     */
    private void enrichWithTypeInfo(SalesforceResultSet rs, String tableName) {
        try {
            SalesforceMetaData metaData = (SalesforceMetaData) connection.getMetaData();
            Map<String, String> fieldMap = metaData.getFieldMap(tableName);
            if (fieldMap.isEmpty()) return;

            java.sql.ResultSetMetaData rsMeta = rs.getMetaData();
            int colCount = rsMeta.getColumnCount();
            List<SalesforceResultSetMetaData.ColumnTypeInfo> typeInfos = new ArrayList<>(colCount);
            for (int i = 1; i <= colCount; i++) {
                String colName = rsMeta.getColumnName(i);
                String fieldJson = fieldMap.get(colName.toLowerCase());
                if (fieldJson != null) {
                    typeInfos.add(buildColumnTypeInfo(fieldJson, colName, tableName));
                } else {
                    typeInfos.add(new SalesforceResultSetMetaData.ColumnTypeInfo(
                            colName, java.sql.Types.VARCHAR, "VARCHAR", 255, 0, 0, true, tableName));
                }
            }

            rs.setTypeInfos(typeInfos);
        } catch (Exception e) {
            LOG.fine("Failed to enrich type info: " + e.getMessage());
        }
    }

    /**
     * Builds a ColumnTypeInfo from a Describe API field JSON object.
     */
    private SalesforceResultSetMetaData.ColumnTypeInfo buildColumnTypeInfo(
            String fieldJson, String columnName, String tableName) {
        String sfType = extractJsonValue(fieldJson, "type");
        int sqlType = SalesforceMetaData.mapSalesforceTypeToSqlType(sfType);
        String typeName = sfType != null ? sfType : "string";

        String lengthStr = extractJsonValue(fieldJson, "length");
        String precisionStr = extractJsonValue(fieldJson, "precision");
        String scaleStr = extractJsonValue(fieldJson, "scale");
        String nillable = extractJsonValue(fieldJson, "nillable");

        int length = JsonUtil.parseIntSafe(lengthStr, 255);
        int precision = JsonUtil.parseIntSafe(precisionStr, 0);
        int scale = JsonUtil.parseIntSafe(scaleStr, 0);
        boolean nullable = !"false".equals(nillable);

        // Compute display size based on type
        int displaySize = switch (sqlType) {
            case java.sql.Types.BOOLEAN -> 5;
            case java.sql.Types.INTEGER -> precision > 0 ? precision : 10;
            case java.sql.Types.DOUBLE, java.sql.Types.DECIMAL -> precision > 0 ? precision + 2 : 20;
            case java.sql.Types.DATE -> 10;
            case java.sql.Types.TIMESTAMP -> 29;
            case java.sql.Types.TIME -> 8;
            default -> length > 0 ? length : 255;
        };

        return new SalesforceResultSetMetaData.ColumnTypeInfo(
                columnName, sqlType, typeName, displaySize, precision, scale, nullable, tableName);
    }

    /**
     * Executes a SOQL query against the Salesforce /query endpoint.
     * Returns a streaming-capable ResultSet with the first page of results.
     * <p>
     * Streaming behaviour is controlled by two properties:
     * <ul>
     *   <li>{@code streaming=true} — enables page discarding (constant memory)</li>
     *   <li>{@code setFetchSize(n)} — controls the Salesforce {@code batchSize}
     *       header (200–2000, default 2000)</li>
     * </ul>
     */
    ResultSet executeSoqlQuery(String soql) throws SQLException {
        // Every SOQL round-trip funnels through here (including QueryExecutor's client-side
        // table fetches and JOIN/UNION branches), making it the natural poll point for a
        // cross-thread cancel() to stop a multi-query execution.
        checkCancelled();
        LOG.fine(() -> "SOQL: " + soql);

        String instanceUrl = connection.getInstanceUrl();

        String queryUrl = instanceUrl + "/services/data/" + API_VERSION + "/query?q="
                + URLEncoder.encode(soql, StandardCharsets.UTF_8);

        int batchSize = Math.max(200, Math.min(fetchSize, 2000));
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(queryUrl))
                .header("Accept", "application/json")
                .header("Sforce-Query-Options", "batchSize=" + batchSize)
                .GET();

        SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

        if (result.statusCode() != 200) {
            throw new SQLException("Salesforce query failed (HTTP " + result.statusCode() + "): "
                    + result.body() + "\n  SOQL sent: " + soql);
        }

        String json = result.body();

        // Parse first page only — lazy loading / streaming fetches subsequent pages on demand
        List<String> columnNames = parseColumnNames(json);
        List<Map<String, String>> firstPageRows = parseRecords(json, columnNames);
        String nextRecordsUrl = extractJsonValue(json, "nextRecordsUrl");

        SalesforceResultSet rs = new SalesforceResultSet(columnNames, firstPageRows, nextRecordsUrl, connection);

        // Parse total record count from Salesforce response
        String totalSizeStr = extractJsonValue(json, "totalSize");
        if (totalSizeStr != null) {
            try { rs.setTotalSize(Integer.parseInt(totalSizeStr.trim())); }
            catch (NumberFormatException e) { /* ignore */ }
        }

        // Enable streaming mode if configured
        if (isStreamingEnabled()) {
            rs.setStreamingMode(true);
        }

        // Propagate fetch size to ResultSet for subsequent page fetches
        rs.setFetchSize(batchSize);

        return rs;
    }

    // ─── JOIN-to-SOQL translation ──────────────────────────────────────

    /**
     * Attempts to translate a 2-table JOIN query to a SOQL child-to-parent
     * relationship query using dot notation.
     * Returns null if the query cannot be translated (caller should fall back
     * to client-side QueryExecutor).
     */
    private ResultSet tryJoinTranslation(SqlAst.SelectStatement sel) {
        try {
            SalesforceMetaData metaData = (SalesforceMetaData) connection.getMetaData();

            // Create resolver backed by Describe API metadata cache
            JoinTranslator.RelationshipResolver resolver = metaData::getRelationshipName;

            // Analyze whether this JOIN can be translated
            JoinAnalysis analysis = JoinTranslator.analyze(sel, resolver);
            if (analysis == null) return null;

            // Generate SOQL with relationship dot notation
            String soql = JoinTranslator.toSoql(sel, analysis);

            // Execute the SOQL query
            String instanceUrl = connection.getInstanceUrl();
            int batchSize = Math.max(200, Math.min(fetchSize, 2000));
            String queryUrl = instanceUrl + "/services/data/" + API_VERSION + "/query?q="
                    + URLEncoder.encode(soql, StandardCharsets.UTF_8);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(queryUrl))
                    .header("Accept", "application/json")
                    .header("Sforce-Query-Options", "batchSize=" + batchSize)
                    .GET();

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            if (result.statusCode() != 200) {
                // SOQL failed — fall back to client-side
                return null;
            }

            String json = result.body();

            // Build the SOQL column names (e.g., "Account.Name", "FirstName")
            List<String> soqlColumns = JoinTranslator.buildSoqlColumnNames(sel.columns(), analysis);

            // Parse response with relationship-aware flattening
            List<Map<String, String>> rows = JoinTranslator.parseRelationshipRecords(
                    json, soqlColumns, analysis.relationshipName());

            // Build output column names matching the SQL aliases
            List<String> outputColumns = JoinTranslator.buildOutputColumnNames(sel.columns(), analysis);

            // Map SOQL column values to output column names
            List<Map<String, String>> outputRows = new ArrayList<>();
            for (Map<String, String> row : rows) {
                Map<String, String> outputRow = new LinkedHashMap<>();
                for (int i = 0; i < Math.min(soqlColumns.size(), outputColumns.size()); i++) {
                    outputRow.put(outputColumns.get(i), row.get(soqlColumns.get(i)));
                }
                outputRows.add(outputRow);
            }

            String nextRecordsUrl = extractJsonValue(json, "nextRecordsUrl");
            SalesforceResultSet rs = new SalesforceResultSet(outputColumns, outputRows, nextRecordsUrl, connection);

            // Parse total record count
            String totalSizeStr = extractJsonValue(json, "totalSize");
            if (totalSizeStr != null) {
                try { rs.setTotalSize(Integer.parseInt(totalSizeStr.trim())); }
                catch (NumberFormatException e) { /* ignore */ }
            }

            if (isStreamingEnabled()) {
                rs.setStreamingMode(true);
            }
            rs.setFetchSize(batchSize);

            return rs;

        } catch (Exception e) {
            // Any failure → fall back to client-side QueryExecutor
            return null;
        }
    }

    // ─── INFORMATION_SCHEMA handling ──────────────────────────────────

    /**
     * Handles queries against INFORMATION_SCHEMA virtual views.
     * Delegates to InformationSchemaHandler.
     */
    private ResultSet handleInformationSchema(String sql) throws SQLException {
        try {
            var handler = new com.varelma.salesforce.jdbc.schema.InformationSchemaHandler(connection);
            return handler.execute(sql);
        } catch (Exception e) {
            throw new SQLException("INFORMATION_SCHEMA query failed: " + e.getMessage(), e);
        }
    }

    // ─── SQL Parser pipeline ──────────────────────────────────────────

    /**
     * Parses a SQL string into an AST using the tokenizer + parser.
     * Returns null for non-parseable statements (SET, COMMIT, etc.) so they can be silently ignored.
     */
    private SqlAst.Statement parseSql(String sql) throws SQLException {
        try {
            List<SqlToken> tokens = new SqlTokenizer(translateJdbcEscapes(sql)).tokenize();
            return new SqlParser(tokens).parse();
        } catch (SqlParseException e) {
            throw new SQLException("SQL parse error: " + e.getMessage(), e);
        }
    }

    /**
     * Attempts to parse SQL; returns null if it's not a recognized DML statement.
     * Used by executeUpdate to silently ignore SET, COMMIT, etc.
     */
    private SqlAst.Statement tryParseSql(String sql) {
        try {
            List<SqlToken> tokens = new SqlTokenizer(translateJdbcEscapes(sql)).tokenize();
            return new SqlParser(tokens).parse();
        } catch (SqlParseException e) {
            return null;
        }
    }

    // ─── JDBC escape-clause processing ────────────────────────────────
    //
    // The tokenizer has no rule for '{', so the standard JDBC portability escapes
    // ({call ...}, {?= call ...}, {d/t/ts '...'}, {fn ...}, {oj ...}, {escape '...'})
    // must be rewritten to plain SQL before parsing. This is string-literal aware so
    // braces inside quoted values are left alone.

    /** Rewrites JDBC escape clauses in a SQL string to plain SQL the parser understands. */
    static String translateJdbcEscapes(String sql) {
        if (sql == null || sql.indexOf('{') < 0) return sql;
        StringBuilder out = new StringBuilder(sql.length());
        boolean inString = false;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\'') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') { out.append('\''); i += 2; continue; }
                    inString = false;
                }
                i++;
                continue;
            }
            if (c == '\'') { inString = true; out.append(c); i++; continue; }
            if (c == '{') {
                int close = findMatchingCurly(sql, i);
                if (close < 0) { out.append(c); i++; continue; }
                // Recurse so nested escapes (e.g. {fn ... {d '...'} ...}) are handled too.
                out.append(translateEscapeBody(translateJdbcEscapes(sql.substring(i + 1, close)).trim()));
                i = close + 1;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** Finds the '}' matching the '{' at {@code open}, honouring string literals. */
    private static int findMatchingCurly(String s, int open) {
        int depth = 0;
        boolean inStr = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') { i++; continue; }
                    inStr = false;
                }
                continue;
            }
            if (c == '\'') { inStr = true; continue; }
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    /** Rewrites the body of a single {@code { ... }} escape (braces already stripped). */
    private static String translateEscapeBody(String inner) {
        String lower = inner.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("?=")) {
            inner = inner.substring(2).trim();
            lower = inner.toLowerCase(java.util.Locale.ROOT);
        }
        if (lower.startsWith("call")) {
            return "CALL " + inner.substring(4).trim();
        }
        // {d 'v'} / {t 'v'} / {ts 'v'} → the quoted literal itself.
        if (lower.startsWith("ts ")) return inner.substring(3).trim();
        if (lower.startsWith("d ") || lower.startsWith("t ")) return inner.substring(2).trim();
        // {fn F(...)}, {oj ...}, {escape 'v'} → the payload without the keyword.
        if (lower.startsWith("fn ")) return inner.substring(3).trim();
        if (lower.startsWith("oj ")) return inner.substring(3).trim();
        if (lower.startsWith("escape ")) return inner.substring(7).trim();
        return inner;
    }

    // ─── SELECT * expansion ───────────────────────────────────────────

    /**
     * Expands SELECT * in a SOQL string by replacing * with the actual field list
     * from the Describe API.
     */
    private String expandWildcard(String soql, String objectName) throws SQLException {
        List<String> fieldNames = describeFields(objectName);
        if (fieldNames.isEmpty()) {
            throw new SQLException("No fields found for sObject: " + objectName);
        }
        String fieldList = String.join(", ", fieldNames);
        // Replace the first occurrence of * with the field list
        return soql.replaceFirst("\\*", fieldList);
    }

    /**
     * Calls the Salesforce Describe API for the given sObject and returns
     * a list of all queryable field API names.
     * Delegates to MetaData's cached describe to avoid redundant HTTP calls.
     */
    List<String> describeFields(String objectName) throws SQLException {
        try {
            SalesforceMetaData metaData = (SalesforceMetaData) connection.getMetaData();
            String json = metaData.getCachedDescribe(objectName);
            return parseFieldNames(json);
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException(
                    "Failed to describe sObject " + objectName + ": " + e.getMessage(), e);
        }
    }

    /**
     * Parses field names from a Salesforce Describe API JSON response.
     * Skips compound fields (address, location) that cause SOQL errors when queried directly.
     */
    List<String> parseFieldNames(String json) {
        List<String> fields = new ArrayList<>();
        JsonUtil.forEachObjectInArray(json, "fields", (idx, fieldObj) -> {
            String fieldType = JsonUtil.extractJsonValue(fieldObj, "type");
            if ("address".equals(fieldType) || "location".equals(fieldType)) return true;
            String name = JsonUtil.extractJsonValue(fieldObj, "name");
            if (name != null && !name.isEmpty()) fields.add(name);
            return true;
        });
        return fields;
    }

    // ─── JSON parsing (lightweight, no external deps) ─────────────────

    /**
     * Extracts column names from the first record in the query response.
     * Skips the "attributes" sub-object that Salesforce includes in every record.
     */
    static List<String> parseColumnNames(String json) {
        List<String> cols = new ArrayList<>();
        // Find the first record object in the "records" array
        int recordsIdx = json.indexOf("\"records\"");
        if (recordsIdx < 0) return cols;

        // Find the first '{' after "records":[ which is the first record
        int arrStart = json.indexOf('[', recordsIdx);
        if (arrStart < 0) return cols;

        int firstObj = json.indexOf('{', arrStart + 1);
        if (firstObj < 0) return cols;

        // Find matching closing brace for first record (handle nested objects)
        int firstObjEnd = findMatchingBrace(json, firstObj);
        if (firstObjEnd < 0) return cols;

        String record = json.substring(firstObj, firstObjEnd + 1);

        // Extract top-level keys from the record, skipping "attributes"
        int pos = 0;
        while (pos < record.length()) {
            int keyStart = record.indexOf('"', pos);
            if (keyStart < 0) break;
            int keyEnd = record.indexOf('"', keyStart + 1);
            if (keyEnd < 0) break;
            String key = record.substring(keyStart + 1, keyEnd);

            // Find the colon after the key
            int colon = record.indexOf(':', keyEnd + 1);
            if (colon < 0) break;

            // Skip whitespace after colon
            int valStart = colon + 1;
            while (valStart < record.length() && Character.isWhitespace(record.charAt(valStart))) {
                valStart++;
            }

            if (valStart >= record.length()) break;

            // Determine value type and skip past it
            char ch = record.charAt(valStart);
            if (ch == '{') {
                // Nested object (like "attributes") — skip it, don't add as column
                int objEnd = findMatchingBrace(record, valStart);
                pos = objEnd + 1;
            } else if (ch == '"') {
                // String value — escape-aware skip
                int strEnd = valStart + 1;
                while (strEnd < record.length()) {
                    char sc = record.charAt(strEnd);
                    if (sc == '\\') { strEnd += 2; continue; }
                    if (sc == '"') break;
                    strEnd++;
                }
                pos = strEnd + 1;
                if (!"attributes".equals(key)) {
                    cols.add(key);
                }
            } else {
                // Number, boolean, null — find next comma or closing brace
                int nextComma = record.indexOf(',', valStart);
                int nextBrace = record.indexOf('}', valStart);
                if (nextComma >= 0 && (nextBrace < 0 || nextComma < nextBrace)) {
                    pos = nextComma + 1;
                } else if (nextBrace >= 0) {
                    pos = nextBrace;
                } else {
                    break;
                }
                if (!"attributes".equals(key)) {
                    cols.add(key);
                }
            }
        }

        return cols;
    }

    /**
     * Parses all record objects from the "records" JSON array.
     * Returns each record as a Map of column name → string value.
     * Package-private static so ResultSet can reuse for lazy loading.
     *
     * <p>Hot path: single-pass parse per record (no per-record substring allocation,
     * no indexOf-per-column). The returned map is keyed by the JSON-encounter order,
     * which doesn't matter for lookup semantics — callers index by name.
     */
    static List<Map<String, String>> parseRecords(String json, List<String> columnNames) {
        List<Map<String, String>> rows = new ArrayList<>();
        // columnNames.size() gives a reasonable initial capacity to avoid resizes
        int capacity = Math.max(columnNames.size(), 8);
        JsonUtil.forEachObjectInArrayPositioned(json, "records", (idx, objStart, objEnd) -> {
            Map<String, String> row = new LinkedHashMap<>(capacity * 2);
            JsonUtil.parseObjectFields(json, objStart, objEnd, row);
            rows.add(row);
            return true;
        });
        return rows;
    }

    public static int findMatchingBrace(String json, int openPos) {
        return JsonUtil.findMatchingBrace(json, openPos);
    }

    public static int findMatchingBracket(String json, int openPos) {
        return JsonUtil.findMatchingBracket(json, openPos);
    }

    // Delegates to JsonUtil for backward compatibility
    public static String extractJsonValue(String json, String key) {
        return JsonUtil.extractJsonValue(json, key);
    }

    static String unescapeJsonString(String s) {
        return JsonUtil.unescapeJsonString(s);
    }

    // ─── INSERT support ────────────────────────────────────────────────

    /**
     * Executes an INSERT statement using the parsed AST.
     * POST /services/data/v62.0/sobjects/{ObjectName}/ with JSON body.
     * Supports INSERT ... VALUES (single and multi-row) and INSERT ... SELECT.
     *
     * @return number of records created
     */
    private int executeInsert(SqlAst.InsertStatement ins) throws SQLException {
        // INSERT INTO ... SELECT — execute SELECT, then batch-insert results
        if (ins.selectSource() != null) {
            return executeInsertSelect(ins);
        }

        String objectName = ins.table();
        SoqlUtil.requireValidIdentifier(objectName);

        // Bulk API routing: if enabled and row count exceeds threshold
        if (shouldUseBulk(ins.valueRows().size())) {
            return executeBulkInsert(objectName, ins.columns(), ins.valueRows());
        }

        // Multi-row INSERT below the Bulk threshold: batch via the Composite API instead of
        // one HTTP POST per row (N+1). Single-row keeps the direct POST below (and preserves
        // getGeneratedKeys() for the common single-insert case).
        if (ins.valueRows().size() > 1) {
            return executeCompositeInsert(objectName, ins.columns(), ins.valueRows());
        }

        int totalInserted = 0;

        for (List<SqlAst.Expression> valueRow : ins.valueRows()) {
            if (ins.columns().size() != valueRow.size()) {
                throw new SQLException("Column count (" + ins.columns().size()
                        + ") does not match value count (" + valueRow.size() + ")");
            }

            String jsonBody = buildInsertJsonFromAst(ins.columns(), valueRow);

            try {
                String instanceUrl = connection.getInstanceUrl();
                String insertUrl = instanceUrl + "/services/data/" + API_VERSION
                        + "/sobjects/" + objectName + "/";

                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                        .uri(URI.create(insertUrl))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

                SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

                if (result.statusCode() == 201) {
                    lastInsertedId = extractJsonValue(result.body(), "id");
                    totalInserted++;
                } else {
                    throw new SQLException("Salesforce INSERT failed (HTTP " + result.statusCode() + "): "
                            + result.body());
                }
            } catch (SQLException e) {
                throw e;
            } catch (Exception e) {
                throw new SQLException("Failed to execute INSERT: " + e.getMessage(), e);
            }
        }

        return totalInserted;
    }

    /** Executes a multi-row INSERT via Bulk API 2.0. */
    private int executeBulkInsert(String objectName, List<String> columns,
                                  List<List<SqlAst.Expression>> valueRows) throws SQLException {
        List<List<String>> csvRows = new ArrayList<>(valueRows.size());
        for (List<SqlAst.Expression> valueRow : valueRows) {
            List<String> row = new ArrayList<>(valueRow.size());
            for (SqlAst.Expression expr : valueRow) {
                row.add(literalToString(expr));
            }
            csvRows.add(row);
        }
        BulkApiClient.BulkResult result = getBulkClient().insert(objectName, columns, csvRows);
        if (result.failedCount() > 0 && !result.errors().isEmpty()) {
            throw new SQLException("Bulk INSERT: " + result.failedCount() + " records failed. "
                    + "First error: " + result.errors().get(0));
        }
        return result.successCount();
    }

    /** Executes a multi-row INSERT ... VALUES via the Composite API (25 subrequests/call). */
    private int executeCompositeInsert(String objectName, List<String> columns,
                                       List<List<SqlAst.Expression>> valueRows) throws SQLException {
        List<String> bodies = new ArrayList<>(valueRows.size());
        for (List<SqlAst.Expression> valueRow : valueRows) {
            if (columns.size() != valueRow.size()) {
                throw new SQLException("Column count (" + columns.size()
                        + ") does not match value count (" + valueRow.size() + ")");
            }
            bodies.add(buildInsertJsonFromAst(columns, valueRow));
        }
        return executeCompositeInsertBodies(objectName, bodies);
    }

    /**
     * POSTs the given pre-built record JSON bodies to the same sObject via the Composite API,
     * one subrequest per body (chunked at 25). Throws if any subrequest fails so that failed
     * rows are surfaced rather than silently dropped.
     */
    private int executeCompositeInsertBodies(String objectName, List<String> bodies) throws SQLException {
        String instanceUrl = connection.getInstanceUrl();
        String apiBase = "/services/data/" + API_VERSION;
        int[] created = {0};
        CompositeApi.executeInChunks(connection, instanceUrl, apiBase, bodies.size(),
                i -> {
                    checkCancelled(); // polled between composite chunks so cancel() can stop a large INSERT
                    return "{\"method\":\"POST\",\"url\":\"" + apiBase + "/sobjects/" + objectName + "/\","
                            + "\"referenceId\":\"ins_" + i + "\","
                            + "\"body\":" + bodies.get(i) + "}";
                },
                (cs, ce, result) -> {
                    if (result.statusCode() != 200) {
                        throw new SQLException("Composite INSERT failed (HTTP " + result.statusCode() + "): "
                                + result.body());
                    }
                    int failures = countCompositeFailures(result.body());
                    if (failures > 0) {
                        throw new SQLException("INSERT failed for " + failures + " row(s): " + result.body());
                    }
                    created[0] += countCompositeSuccesses(result.body());
                    // Preserve getGeneratedKeys(): record the last successfully-created id, matching
                    // the single-row POST path (which sets lastInsertedId on each 201).
                    String id = lastCompositeCreatedId(result.body());
                    if (id != null) lastInsertedId = id;
                });
        return created[0];
    }

    /** Converts an AST expression (expected to be a Literal) to its string value. */
    private static String literalToString(SqlAst.Expression expr) {
        if (expr instanceof SqlAst.Literal lit) {
            if (lit.type() == SqlAst.LiteralType.NULL) return null;
            return String.valueOf(lit.value());
        }
        return expr.toString();
    }

    /**
     * Executes INSERT INTO ... SELECT by running the SELECT, then batch-inserting results.
     * If Bulk API is enabled and row count exceeds threshold, uses Bulk API 2.0.
     */
    private int executeInsertSelect(SqlAst.InsertStatement ins) throws SQLException {
        SoqlUtil.requireValidIdentifier(ins.table());
        SoqlTranslator.TranslationResult selResult = translator.translate(ins.selectSource());
        ResultSet rs;
        if (selResult.needsClientSide()) {
            QueryExecutor executor = new QueryExecutor(this::executeSoqlQuery, this::describeFields);
            rs = executor.execute(ins.selectSource());
        } else {
            String soql = selResult.soql();
            if (selResult.hasWildcard() && selResult.tableName() != null) {
                soql = expandWildcard(soql, selResult.tableName());
            }
            rs = executeSoqlQuery(soql);
        }

        try {
            // Collect all rows from the SELECT result
            List<List<String>> collectedRows = new ArrayList<>();
            while (rs.next()) {
                List<String> row = new ArrayList<>(ins.columns().size());
                for (int i = 0; i < ins.columns().size(); i++) {
                    row.add(rs.getString(i + 1));
                }
                collectedRows.add(row);
            }

            if (collectedRows.isEmpty()) return 0;

            // Bulk API routing
            if (shouldUseBulk(collectedRows.size())) {
                BulkApiClient.BulkResult bulkResult = getBulkClient().insert(
                        ins.table(), ins.columns(), collectedRows);
                if (bulkResult.failedCount() > 0 && !bulkResult.errors().isEmpty()) {
                    throw new SQLException("Bulk INSERT SELECT: " + bulkResult.failedCount()
                            + " records failed. First error: " + bulkResult.errors().get(0));
                }
                return bulkResult.successCount();
            }

            // Interactive API path: batch through the Composite API (25 subrequests/call)
            // rather than one POST per collected row. executeCompositeInsertBodies throws on
            // any per-row failure, so validation-rule/required-field errors are surfaced
            // instead of being silently dropped from the count.
            List<String> bodies = new ArrayList<>(collectedRows.size());
            for (List<String> row : collectedRows) {
                StringBuilder json = new StringBuilder("{");
                for (int i = 0; i < ins.columns().size(); i++) {
                    if (i > 0) json.append(",");
                    json.append("\"").append(escapeJsonString(ins.columns().get(i))).append("\":");
                    String val = row.get(i);
                    if (val == null) {
                        json.append("null");
                    } else {
                        json.append("\"").append(escapeJsonString(val)).append("\"");
                    }
                }
                json.append("}");
                bodies.add(json.toString());
            }
            return executeCompositeInsertBodies(ins.table(), bodies);
        } finally {
            rs.close();
        }
    }

    /**
     * Builds a JSON object from AST column names and expression values.
     */
    private String buildInsertJsonFromAst(List<String> columns, List<SqlAst.Expression> values) throws SQLException {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) json.append(",");
            json.append("\"").append(escapeJsonString(columns.get(i))).append("\":");
            emitJsonValue(json, values.get(i));
        }
        json.append("}");
        return json.toString();
    }

    /** Emits a JSON value from an AST expression literal. */
    private void emitJsonValue(StringBuilder json, SqlAst.Expression expr) throws SQLException {
        if (expr instanceof SqlAst.Literal lit) {
            switch (lit.type()) {
                case NULL -> json.append("null");
                case BOOLEAN -> json.append(lit.value().toString());
                case NUMBER -> json.append(lit.value());
                case STRING -> json.append("\"").append(escapeJsonString((String) lit.value())).append("\"");
            }
        } else if (expr instanceof SqlAst.UnaryExpr un && "-".equals(un.op())
                && un.operand() instanceof SqlAst.Literal numLit && numLit.type() == SqlAst.LiteralType.NUMBER) {
            json.append("-").append(numLit.value());
        } else {
            throw new SQLException("INSERT VALUES must contain literal values, got: " + expr.getClass().getSimpleName());
        }
    }

    public static String escapeJsonString(String s) {
        return JsonUtil.escapeJsonString(s);
    }

    // ─── UPDATE support ──────────────────────────────────────────────

    /**
     * Executes an UPDATE statement using the parsed AST.
     * If WHERE is a simple Id = 'xxx', does a single PATCH.
     * If WHERE is complex, queries matching record IDs first, then batch-updates via Composite API.
     *
     * @return number of records updated
     */
    private int executeUpdateRecord(SqlAst.UpdateStatement upd) throws SQLException {
        if (upd.where() == null) {
            throw new SQLException("UPDATE without WHERE is not supported (would affect all records)");
        }

        String objectName = upd.table();
        SoqlUtil.requireValidIdentifier(objectName);
        String jsonBody = buildUpdateJsonFromAst(upd.setClauses());

        // Check if WHERE is simple Id = 'xxx'
        String simpleId = extractSimpleIdFromWhere(upd.where());
        if (simpleId != null) {
            return executeSingleUpdate(objectName, simpleId, jsonBody);
        }

        // Complex WHERE: query matching IDs first, then batch update
        return executeComplexUpdate(objectName, upd.where(), jsonBody);
    }

    /** Executes a single PATCH for a known record ID. */
    private int executeSingleUpdate(String objectName, String recordId, String jsonBody) throws SQLException {
        SoqlUtil.requireValidIdentifier(objectName);
        SoqlUtil.requireValidSalesforceId(recordId);
        try {
            String instanceUrl = connection.getInstanceUrl();
            String updateUrl = instanceUrl + "/services/data/" + API_VERSION
                    + "/sobjects/" + objectName + "/" + recordId;

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(updateUrl))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(jsonBody));

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            if (result.statusCode() == 204) {
                return 1;
            }
            throw new SQLException("Salesforce UPDATE failed (HTTP " + result.statusCode() + "): " + result.body());
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to execute UPDATE: " + e.getMessage(), e);
        }
    }

    /** Queries matching record IDs and batch-updates them via Composite API. */
    private int executeComplexUpdate(String objectName, SqlAst.Expression where, String jsonBody) throws SQLException {
        // Build SOQL to find matching IDs
        StringBuilder soql = new StringBuilder("SELECT Id FROM ").append(objectName).append(" WHERE ");
        SoqlTranslator tempTranslator = new SoqlTranslator();
        // We need to emit the WHERE expression as SOQL
        SqlAst.SelectStatement idQuery = new SqlAst.SelectStatement(
                false,
                List.of(new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, "Id"), null)),
                new SqlAst.FromClause(new SqlAst.TableRef(objectName, null), List.of()),
                where, null, null, null, null, null);
        SoqlTranslator.TranslationResult tr = tempTranslator.translate(idQuery);
        if (tr.needsClientSide() || tr.soql() == null) {
            throw new SQLException("UPDATE WHERE clause too complex for Salesforce");
        }

        ResultSet rs = executeSoqlQuery(tr.soql());
        List<String> ids = new ArrayList<>();
        while (rs.next()) {
            ids.add(rs.getString("Id"));
        }
        rs.close();

        if (ids.isEmpty()) return 0;

        // Bulk API routing
        if (shouldUseBulk(ids.size())) {
            return executeBulkUpdate(objectName, ids, jsonBody);
        }

        // Batch update via Composite API
        return batchUpdateIds(objectName, ids, jsonBody);
    }

    /** Executes a complex UPDATE via Bulk API 2.0. */
    private int executeBulkUpdate(String objectName, List<String> ids, String jsonBody) throws SQLException {
        // Parse the JSON body to extract field names and values for CSV
        // jsonBody is like: {"Industry":"Tech","Name":"Acme"}
        List<String> fieldNames = new ArrayList<>();
        List<String> fieldValues = new ArrayList<>();
        parseJsonFields(jsonBody, fieldNames, fieldValues);

        // Build columns: Id + field names
        List<String> columns = new ArrayList<>();
        columns.add("Id");
        columns.addAll(fieldNames);

        // Build rows: each ID + same field values
        List<List<String>> rows = new ArrayList<>(ids.size());
        for (String id : ids) {
            List<String> row = new ArrayList<>();
            row.add(id);
            row.addAll(fieldValues);
            rows.add(row);
        }

        BulkApiClient.BulkResult result = getBulkClient().update(objectName, columns, rows);
        if (result.failedCount() > 0 && !result.errors().isEmpty()) {
            throw new SQLException("Bulk UPDATE: " + result.failedCount() + " records failed. "
                    + "First error: " + result.errors().get(0));
        }
        return result.successCount();
    }

    /**
     * Parses a simple JSON object like {"field":"value","field2":"value2"} into parallel lists.
     * Handles string values, numeric values, boolean values, and null.
     */
    private static void parseJsonFields(String json, List<String> names, List<String> values) {
        String s = json.trim();
        if (s.startsWith("{")) s = s.substring(1);
        if (s.endsWith("}")) s = s.substring(0, s.length() - 1);

        int pos = 0;
        while (pos < s.length()) {
            // Skip whitespace and commas
            while (pos < s.length() && (s.charAt(pos) == ',' || Character.isWhitespace(s.charAt(pos)))) pos++;
            if (pos >= s.length()) break;

            // Extract key (quoted string)
            if (s.charAt(pos) != '"') break;
            int keyStart = pos + 1;
            int keyEnd = s.indexOf('"', keyStart);
            if (keyEnd < 0) break;
            names.add(s.substring(keyStart, keyEnd));
            pos = keyEnd + 1;

            // Skip colon
            while (pos < s.length() && (s.charAt(pos) == ':' || Character.isWhitespace(s.charAt(pos)))) pos++;
            if (pos >= s.length()) break;

            // Extract value
            if (s.charAt(pos) == '"') {
                // String value
                int valStart = pos + 1;
                int valEnd = valStart;
                while (valEnd < s.length()) {
                    if (s.charAt(valEnd) == '\\') { valEnd += 2; continue; }
                    if (s.charAt(valEnd) == '"') break;
                    valEnd++;
                }
                values.add(s.substring(valStart, valEnd));
                pos = valEnd + 1;
            } else if (s.startsWith("null", pos)) {
                values.add(null);
                pos += 4;
            } else {
                // Numeric or boolean value
                int valStart = pos;
                while (pos < s.length() && s.charAt(pos) != ',' && s.charAt(pos) != '}') pos++;
                values.add(s.substring(valStart, pos).trim());
            }
        }
    }

    /**
     * Batch-updates a list of record IDs using the sObject Collections API
     * (PATCH /composite/sobjects), which accepts 200 records per call — 8x fewer
     * round-trips than the 25-per-call /composite endpoint. The homogeneous
     * same-object same-fields shape here is exactly what Collections supports.
     */
    private int batchUpdateIds(String objectName, List<String> ids, String jsonBody) throws SQLException {
        String instanceUrl = connection.getInstanceUrl();
        String url = instanceUrl + "/services/data/" + API_VERSION + "/composite/sobjects";
        // Reuse the raw field JSON (preserves numeric/boolean/null types) by splicing its
        // inner "field":value pairs into each record alongside attributes.type and Id.
        String innerFields = stripOuterBraces(jsonBody);
        final int COLLECTIONS_CHUNK = 200;
        int updated = 0;

        for (int start = 0; start < ids.size(); start += COLLECTIONS_CHUNK) {
            int end = Math.min(start + COLLECTIONS_CHUNK, ids.size());
            StringBuilder body = new StringBuilder("{\"allOrNone\":false,\"records\":[");
            for (int i = start; i < end; i++) {
                if (i > start) body.append(",");
                body.append("{\"attributes\":{\"type\":\"").append(escapeJsonString(objectName)).append("\"},")
                        .append("\"Id\":\"").append(escapeJsonString(ids.get(i))).append("\"");
                if (!innerFields.isEmpty()) body.append(",").append(innerFields);
                body.append("}");
            }
            body.append("]}");

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString()));

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);
            if (result.statusCode() < 200 || result.statusCode() >= 300) {
                throw new SQLException("Collections UPDATE failed (HTTP " + result.statusCode() + "): "
                        + result.body());
            }
            updated += countJsonSuccessTrue(result.body());
        }
        return updated;
    }

    /** Strips the outer {@code { }} from a JSON object, returning its inner field text. */
    static String stripOuterBraces(String jsonObject) {
        String s = jsonObject.trim();
        if (s.startsWith("{")) s = s.substring(1);
        if (s.endsWith("}")) s = s.substring(0, s.length() - 1);
        return s.trim();
    }

    /** Builds a JSON body from AST SET clauses. */
    private String buildUpdateJsonFromAst(List<SqlAst.SetClause> setClauses) throws SQLException {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < setClauses.size(); i++) {
            if (i > 0) json.append(",");
            SqlAst.SetClause sc = setClauses.get(i);
            json.append("\"").append(escapeJsonString(sc.column())).append("\":");
            emitJsonValue(json, sc.value());
        }
        json.append("}");
        return json.toString();
    }

    /**
     * Extracts a simple record ID from a WHERE clause of the form: Id = 'xxx'
     * Returns null if the WHERE is more complex.
     */
    private String extractSimpleIdFromWhere(SqlAst.Expression where) {
        if (where instanceof SqlAst.BinaryExpr bin
                && "=".equals(bin.op())
                && bin.left() instanceof SqlAst.ColumnRef col
                && "Id".equalsIgnoreCase(col.column())
                && col.table() == null
                && bin.right() instanceof SqlAst.Literal lit
                && lit.type() == SqlAst.LiteralType.STRING) {
            return (String) lit.value();
        }
        return null;
    }

    // ─── DELETE support ──────────────────────────────────────────────

    /**
     * Executes a DELETE statement using the parsed AST.
     * If WHERE is simple Id = 'xxx', does a single DELETE.
     * If WHERE is complex, queries matching record IDs first, then batch-deletes via Composite API.
     *
     * @return number of records deleted
     */
    private int executeDeleteRecord(SqlAst.DeleteStatement del) throws SQLException {
        if (del.where() == null) {
            throw new SQLException("DELETE without WHERE is not supported (would delete all records)");
        }

        String objectName = del.table();
        SoqlUtil.requireValidIdentifier(objectName);

        // Check if WHERE is simple Id = 'xxx'
        String simpleId = extractSimpleIdFromWhere(del.where());
        if (simpleId != null) {
            return executeSingleDelete(objectName, simpleId);
        }

        // Complex WHERE: query matching IDs first, then batch delete
        return executeComplexDelete(objectName, del.where());
    }

    /** Executes a single DELETE for a known record ID. */
    private int executeSingleDelete(String objectName, String recordId) throws SQLException {
        SoqlUtil.requireValidIdentifier(objectName);
        SoqlUtil.requireValidSalesforceId(recordId);
        try {
            String instanceUrl = connection.getInstanceUrl();
            String deleteUrl = instanceUrl + "/services/data/" + API_VERSION
                    + "/sobjects/" + objectName + "/" + recordId;

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(deleteUrl))
                    .DELETE();

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            if (result.statusCode() == 204) return 1;
            throw new SQLException("Salesforce DELETE failed (HTTP " + result.statusCode() + "): " + result.body());
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to execute DELETE: " + e.getMessage(), e);
        }
    }

    /** Queries matching record IDs and batch-deletes them via Composite API. */
    private int executeComplexDelete(String objectName, SqlAst.Expression where) throws SQLException {
        SqlAst.SelectStatement idQuery = new SqlAst.SelectStatement(
                false,
                List.of(new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, "Id"), null)),
                new SqlAst.FromClause(new SqlAst.TableRef(objectName, null), List.of()),
                where, null, null, null, null, null);
        SoqlTranslator tempTranslator = new SoqlTranslator();
        SoqlTranslator.TranslationResult tr = tempTranslator.translate(idQuery);
        if (tr.needsClientSide() || tr.soql() == null) {
            throw new SQLException("DELETE WHERE clause too complex for Salesforce");
        }

        ResultSet rs = executeSoqlQuery(tr.soql());
        List<String> ids = new ArrayList<>();
        while (rs.next()) {
            ids.add(rs.getString("Id"));
        }
        rs.close();

        if (ids.isEmpty()) return 0;

        // Bulk API routing
        if (shouldUseBulk(ids.size())) {
            BulkApiClient.BulkResult result = getBulkClient().delete(objectName, ids);
            if (result.failedCount() > 0 && !result.errors().isEmpty()) {
                throw new SQLException("Bulk DELETE: " + result.failedCount() + " records failed. "
                        + "First error: " + result.errors().get(0));
            }
            return result.successCount();
        }

        // Batch delete via Composite API
        return batchDeleteIds(objectName, ids);
    }

    /**
     * Batch-deletes a list of record IDs using the sObject Collections API
     * (DELETE /composite/sobjects?ids=...), which accepts 200 IDs per call — 8x fewer
     * round-trips than the 25-per-call /composite endpoint.
     */
    private int batchDeleteIds(String objectName, List<String> ids) throws SQLException {
        String instanceUrl = connection.getInstanceUrl();
        final int COLLECTIONS_CHUNK = 200;
        int deleted = 0;

        for (int start = 0; start < ids.size(); start += COLLECTIONS_CHUNK) {
            int end = Math.min(start + COLLECTIONS_CHUNK, ids.size());
            String idList = String.join(",", ids.subList(start, end));
            String url = instanceUrl + "/services/data/" + API_VERSION
                    + "/composite/sobjects?ids=" + URLEncoder.encode(idList, StandardCharsets.UTF_8)
                    + "&allOrNone=false";

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .DELETE();

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);
            if (result.statusCode() < 200 || result.statusCode() >= 300) {
                throw new SQLException("Collections DELETE failed (HTTP " + result.statusCode() + "): "
                        + result.body());
            }
            deleted += countJsonSuccessTrue(result.body());
        }
        return deleted;
    }

    /** Counts successful responses (2xx) in a Composite API response. */
    private int countCompositeSuccesses(String json) {
        int[] count = {0};
        JsonUtil.forEachObjectInArray(json, "compositeResponse", (idx, responseObj) -> {
            String httpStatusCode = JsonUtil.extractJsonValue(responseObj, "httpStatusCode");
            try {
                int sc = Integer.parseInt(httpStatusCode);
                if (sc >= 200 && sc < 300) count[0]++;
            } catch (Exception e) { /* ignore */ }
            return true;
        });
        return count[0];
    }

    /**
     * Returns the created record id of the last successful (2xx) subrequest in a Composite API
     * response, or null if none. Used to keep getGeneratedKeys() working for multi-row INSERTs;
     * the id lives in each subrequest's nested {@code body} object.
     */
    private String lastCompositeCreatedId(String json) {
        String[] last = {null};
        JsonUtil.forEachObjectInArray(json, "compositeResponse", (idx, responseObj) -> {
            String httpStatusCode = JsonUtil.extractJsonValue(responseObj, "httpStatusCode");
            try {
                int sc = Integer.parseInt(httpStatusCode);
                if (sc >= 200 && sc < 300) {
                    String id = JsonUtil.extractJsonValue(responseObj, "id");
                    if (id != null && !id.isEmpty()) last[0] = id;
                }
            } catch (Exception e) { /* ignore */ }
            return true;
        });
        return last[0];
    }

    /** Counts failed responses (non-2xx) in a Composite API response. */
    private int countCompositeFailures(String json) {
        int[] count = {0};
        JsonUtil.forEachObjectInArray(json, "compositeResponse", (idx, responseObj) -> {
            String httpStatusCode = JsonUtil.extractJsonValue(responseObj, "httpStatusCode");
            try {
                int sc = Integer.parseInt(httpStatusCode);
                if (sc < 200 || sc >= 300) count[0]++;
            } catch (Exception e) { /* a missing/unparseable status is treated as a failure */
                count[0]++;
            }
            return true;
        });
        return count[0];
    }

    /** Counts objects in a bare JSON result array whose {@code "success":true}. */
    static int countJsonSuccessTrue(String json) {
        if (json == null) return 0;
        String needle = "\"success\":true";
        int count = 0;
        int idx = 0;
        while ((idx = json.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    // ─── Batch DML via Composite API ─────────────────────────────────

    /**
     * Builds a Composite API subrequest for an INSERT statement using the parser.
     */
    private String buildInsertSubrequest(String sql, String refId, String apiBase) throws SQLException {
        SqlAst.Statement stmt = parseSql(sql);
        if (!(stmt instanceof SqlAst.InsertStatement ins)) {
            throw new SQLException("Invalid INSERT in batch: " + sql);
        }
        // Only single-row VALUES supported in batch (no INSERT...SELECT)
        if (ins.selectSource() != null || ins.valueRows().size() != 1) {
            throw new SQLException("Batch INSERT must be single-row VALUES: " + sql);
        }

        String objectName = ins.table();
        SoqlUtil.requireValidIdentifier(objectName);
        String jsonBody = buildInsertJsonFromAst(ins.columns(), ins.valueRows().get(0));

        return "{\"method\":\"POST\",\"url\":\"" + apiBase + "/sobjects/" + objectName + "/\","
                + "\"referenceId\":\"" + refId + "\","
                + "\"body\":" + jsonBody + "}";
    }

    /**
     * Builds a Composite API subrequest for an UPDATE statement using the parser.
     */
    private String buildUpdateSubrequest(String sql, String refId, String apiBase) throws SQLException {
        SqlAst.Statement stmt = parseSql(sql);
        if (!(stmt instanceof SqlAst.UpdateStatement upd)) {
            throw new SQLException("Invalid UPDATE in batch: " + sql);
        }

        String objectName = upd.table();
        String recordId = extractSimpleIdFromWhere(upd.where());
        if (recordId == null) {
            throw new SQLException("UPDATE in batch requires WHERE Id = 'recordId'");
        }
        SoqlUtil.requireValidIdentifier(objectName);
        SoqlUtil.requireValidSalesforceId(recordId);

        String jsonBody = buildUpdateJsonFromAst(upd.setClauses());

        return "{\"method\":\"PATCH\",\"url\":\"" + apiBase + "/sobjects/" + objectName + "/" + recordId + "\","
                + "\"referenceId\":\"" + refId + "\","
                + "\"body\":" + jsonBody + "}";
    }

    /**
     * Builds a Composite API subrequest for a DELETE statement using the parser.
     */
    private String buildDeleteSubrequest(String sql, String refId, String apiBase) throws SQLException {
        SqlAst.Statement stmt = parseSql(sql);
        if (!(stmt instanceof SqlAst.DeleteStatement del)) {
            throw new SQLException("Invalid DELETE in batch: " + sql);
        }

        String objectName = del.table();
        String recordId = extractSimpleIdFromWhere(del.where());
        if (recordId == null) {
            throw new SQLException("DELETE in batch requires WHERE Id = 'recordId'");
        }
        SoqlUtil.requireValidIdentifier(objectName);
        SoqlUtil.requireValidSalesforceId(recordId);

        return "{\"method\":\"DELETE\",\"url\":\"" + apiBase + "/sobjects/" + objectName + "/" + recordId + "\","
                + "\"referenceId\":\"" + refId + "\"}";
    }

    /**
     * Parses the Composite API response and populates the results array.
     * Each subrequest result has an "httpStatusCode" field indicating success/failure.
     */
    private void parseCompositeResults(String json, int[] results, int chunkStart, int chunkEnd) {
        JsonUtil.forEachObjectInArray(json, "compositeResponse", (idx, responseObj) -> {
            int target = chunkStart + idx;
            if (target >= chunkEnd) return false;
            int statusCode = 0;
            try {
                statusCode = Integer.parseInt(JsonUtil.extractJsonValue(responseObj, "httpStatusCode"));
            } catch (Exception e) { /* ignore */ }
            results[target] = (statusCode >= 200 && statusCode < 300) ? 1 : Statement.EXECUTE_FAILED;
            return true;
        });
    }

    // ─── Standard Statement methods ───────────────────────────────────

    @Override public int executeUpdate(String sql) throws SQLException {
        checkClosed();
        if (sql == null || sql.trim().isEmpty()) {
            throw new SQLException("SQL statement cannot be null or empty");
        }
        cancelled = false; // a cancel() only affects the execution it interrupts
        lastInsertedId = null; // generated keys belong to the most recent INSERT only
        closeLastResultSet();  // JDBC: an execution method implicitly closes the prior ResultSet
        int count = doExecuteUpdate(sql);
        // Per JDBC, after an update getResultSet() is null and getUpdateCount() is the count.
        installResult(null, count);
        return count;
    }

    private int doExecuteUpdate(String sql) throws SQLException {
        // Accept the session/transaction statements that tools like DBeaver send as no-ops,
        // but only via an explicit allowlist — everything else is parsed for real so that
        // genuinely malformed DML surfaces as an error instead of a fake success of 0.
        if (isIgnorableSessionStatement(sql)) {
            return 0;
        }

        SqlAst.Statement stmt = parseSql(sql);

        if (stmt instanceof SqlAst.InsertStatement ins) {
            return executeInsert(ins);
        } else if (stmt instanceof SqlAst.UpdateStatement upd) {
            return executeUpdateRecord(upd);
        } else if (stmt instanceof SqlAst.DeleteStatement del) {
            return executeDeleteRecord(del);
        } else if (stmt instanceof SqlAst.CreateTableStatement create) {
            getToolingClient().createTable(create);
            invalidateMetadataCache(create.table());
            return 0;
        } else if (stmt instanceof SqlAst.AlterTableStatement alter) {
            int r = getToolingClient().alterTable(alter);
            invalidateMetadataCache(alter.table());
            return r;
        } else if (stmt instanceof SqlAst.DropTableStatement drop) {
            getToolingClient().dropTable(drop);
            invalidateMetadataCache(drop.table());
            return 0;
        } else if (stmt instanceof SqlAst.CallStatement call) {
            return executeCallStatement(call);
        } else if (stmt instanceof SqlAst.MergeStatement merge) {
            return executeMerge(merge);
        } else if (stmt instanceof SqlAst.SelectStatement) {
            throw new SQLException("executeUpdate() cannot execute a SELECT statement; use executeQuery()");
        }

        return 0;
    }

    /**
     * Invalidates the connection's cached describe/field metadata for an object after a
     * successful CREATE/ALTER/DROP TABLE, so subsequent queries see the new schema instead
     * of stale cached describes. Best-effort: metadata errors must not fail the DDL.
     */
    private void invalidateMetadataCache(String objectName) {
        try {
            if (connection == null) return;
            if (connection.getMetaData() instanceof SalesforceMetaData md) {
                if (objectName != null && !objectName.isEmpty()) {
                    md.invalidate(objectName);
                } else {
                    md.invalidateAll();
                }
            }
        } catch (SQLException ignore) { /* best effort */ }
    }

    /**
     * Recognises the small set of session/transaction statements that JDBC tools emit and
     * that this driver treats as no-ops (Salesforce has no transactions/sessions to set).
     */
    private static boolean isIgnorableSessionStatement(String sql) {
        String u = sql.trim().toUpperCase(java.util.Locale.ROOT);
        return u.startsWith("SET ") || u.equals("SET")
                || u.startsWith("COMMIT") || u.startsWith("ROLLBACK")
                || u.startsWith("BEGIN") || u.startsWith("START TRANSACTION")
                || u.startsWith("ALTER SESSION") || u.startsWith("USE ");
    }

    /**
     * Strips leading whitespace, line/block comments and wrapping '(' from a SQL string so a
     * statement's real leading keyword can be identified for execute() dispatch.
     */
    static String stripLeadingNoise(String sql) {
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') { i++; continue; }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                if (nl < 0) return "";
                i = nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) return "";
                i = end + 2;
                continue;
            }
            break;
        }
        return sql.substring(Math.min(i, n));
    }

    @Override public void close() throws SQLException {
        ResultSet toClose;
        synchronized (lock) {
            // Atomic check-then-act: two concurrent closers (app thread + the connection-close
            // cascade) must not both run the cleanup body.
            if (closed) return;
            closed = true;
            toClose = lastResultSet;
            lastResultSet = null;
            batchStatements.clear();
        }
        if (toClose != null) {
            try { toClose.close(); } catch (SQLException ignore) { /* best effort */ }
        }
        // Prune ourselves from the connection's tracking list so a long-lived pooled connection
        // doesn't retain every statement it ever created (the list is otherwise only drained when
        // the connection itself closes). Outside the lock: untrack takes the connection's
        // statements monitor, and no lock ordering with the statement lock should be created.
        if (connection != null) {
            connection.untrack(this);
        }
    }
    @Override public int getMaxFieldSize() throws SQLException { return 0; }
    @Override public void setMaxFieldSize(int max) throws SQLException { }
    @Override public int getMaxRows() throws SQLException { return maxRows; }
    @Override public void setMaxRows(int max) throws SQLException {
        if (max < 0) throw new SQLException("maxRows must be >= 0: " + max);
        this.maxRows = max;
    }
    @Override public void setEscapeProcessing(boolean enable) throws SQLException { }
    @Override public int getQueryTimeout() throws SQLException { return queryTimeout; }
    @Override public void setQueryTimeout(int seconds) throws SQLException {
        if (seconds < 0) throw new SQLException("queryTimeout must be >= 0: " + seconds);
        this.queryTimeout = seconds;
    }
    @Override public void cancel() throws SQLException {
        checkClosed();
        // Best-effort cancellation: the executing thread polls this flag between HTTP
        // round-trips (see checkCancelled), which is the finest granularity available —
        // an individual in-flight HTTP request cannot be aborted.
        cancelled = true;
    }
    @Override public SQLWarning getWarnings() throws SQLException { return null; }
    @Override public void clearWarnings() throws SQLException { }
    @Override public void setCursorName(String name) throws SQLException { }
    @Override public boolean execute(String sql) throws SQLException {
        checkClosed();
        if (sql == null || sql.trim().isEmpty()) {
            throw new SQLException("SQL statement cannot be null or empty");
        }
        // Native SOQL pass-through: /* soql */ prefix always routes to executeQuery.
        // executeQuery()/executeUpdate() install the result state (under the statement lock)
        // themselves, so no direct field writes happen here.
        if (isNativeSoql(sql)) {
            executeQuery(sql);
            return true;
        }
        // Strip leading comments/parentheses before the keyword check so a SELECT preceded
        // by a hint comment ("/* ... */ SELECT") or wrapped in parentheses is routed to the
        // query path (the parser accepts these; only this dispatch heuristic misread them).
        String trimmedUpper = stripLeadingNoise(sql).toUpperCase(java.util.Locale.ROOT);
        if (trimmedUpper.startsWith("SELECT")) {
            executeQuery(sql);
            return true;  // true = result is a ResultSet
        } else if (trimmedUpper.startsWith("CALL") || trimmedUpper.startsWith("{CALL")
                || trimmedUpper.startsWith("{?=")) {
            // CALL might return a ResultSet or an update count
            executeUpdate(sql);
            return false;
        } else {
            executeUpdate(sql);
            return false; // false = result is an update count
        }
    }
    @Override public boolean execute(String sql, int autoGeneratedKeys) throws SQLException { return execute(sql); }
    @Override public boolean execute(String sql, int[] columnIndexes) throws SQLException { return execute(sql); }
    @Override public boolean execute(String sql, String[] columnNames) throws SQLException { return execute(sql); }
    @Override public ResultSet getResultSet() throws SQLException { synchronized (lock) { return lastResultSet; } }
    @Override public int getUpdateCount() throws SQLException { synchronized (lock) { return lastUpdateCount; } }
    @Override public boolean getMoreResults() throws SQLException {
        // This driver never produces multiple results. Per the Statement contract, move past
        // the current result: close the open ResultSet and set the update count to -1 so the
        // standard termination test (getMoreResults()==false && getUpdateCount()==-1) is
        // reachable instead of looping forever on a stale count.
        closeLastResultSet();
        synchronized (lock) { lastUpdateCount = -1; }
        return false;
    }
    @Override public boolean getMoreResults(int current) throws SQLException {
        if (current != KEEP_CURRENT_RESULT) {
            closeLastResultSet();
        } else {
            synchronized (lock) { lastResultSet = null; } // keep it open, but stop tracking it as the current result
        }
        synchronized (lock) { lastUpdateCount = -1; }
        return false;
    }
    @Override public void setFetchDirection(int direction) throws SQLException { }
    @Override public int getFetchDirection() throws SQLException { return ResultSet.FETCH_FORWARD; }
    @Override public void setFetchSize(int rows) throws SQLException {
        if (rows < 0) throw new SQLException("fetchSize must be >= 0: " + rows);
        if (rows > 0) {
            this.fetchSize = Math.max(200, Math.min(rows, 2000));
        }
    }
    @Override public int getFetchSize() throws SQLException { return fetchSize; }
    @Override public int getResultSetType() throws SQLException {
        return isStreamingEnabled() ? ResultSet.TYPE_FORWARD_ONLY : ResultSet.TYPE_SCROLL_INSENSITIVE;
    }
    @Override public int getResultSetConcurrency() throws SQLException { return ResultSet.CONCUR_READ_ONLY; }
    @Override public int getResultSetHoldability() throws SQLException { return ResultSet.HOLD_CURSORS_OVER_COMMIT; }
    @Override public void addBatch(String sql) throws SQLException {
        checkClosed();
        synchronized (lock) { batchStatements.add(sql); }
    }
    @Override public void clearBatch() throws SQLException {
        checkClosed();
        synchronized (lock) { batchStatements.clear(); }
    }
    @Override public int[] executeBatch() throws SQLException {
        checkClosed();
        cancelled = false; // a cancel() only affects the execution it interrupts
        // Snapshot under the lock: a cross-thread close() clears batchStatements, and the
        // composite build below interleaves list reads with HTTP round-trips, so the in-flight
        // batch must iterate a private copy that a concurrent close() cannot mutate.
        final List<String> batch;
        synchronized (lock) { batch = new ArrayList<>(batchStatements); }
        if (batch.isEmpty()) return new int[0];

        // Per JDBC, every command must report a status. Start all at EXECUTE_FAILED so any
        // sub-request the Composite response does not confirm as successful is reported as
        // failed rather than as a misleading 0.
        int[] results = new int[batch.size()];
        Arrays.fill(results, Statement.EXECUTE_FAILED);
        String instanceUrl = connection.getInstanceUrl();
        String apiBase = "/services/data/" + API_VERSION;

        try {
            CompositeApi.executeInChunks(connection, instanceUrl, apiBase, batch.size(),
                    i -> {
                        checkCancelled(); // polled between composite chunks so cancel() can stop a large batch
                        String batchSql = batch.get(i).trim();
                        String upperBatchSql = batchSql.toUpperCase(java.util.Locale.ROOT);
                        String refId = "ref" + i;
                        if (upperBatchSql.startsWith("INSERT")) return buildInsertSubrequest(batchSql, refId, apiBase);
                        if (upperBatchSql.startsWith("UPDATE")) return buildUpdateSubrequest(batchSql, refId, apiBase);
                        if (upperBatchSql.startsWith("DELETE")) return buildDeleteSubrequest(batchSql, refId, apiBase);
                        throw new SQLException("Unsupported batch statement: " + batchSql);
                    },
                    (cs, ce, result) -> {
                        if (result.statusCode() != 200) {
                            throw new SQLException("Composite batch failed (HTTP " + result.statusCode() + "): "
                                    + result.body());
                        }
                        parseCompositeResults(result.body(), results, cs, ce);
                    });
        } finally {
            synchronized (lock) { batchStatements.clear(); }
        }

        // Surface partial failures the JDBC way: BatchUpdateException carrying the counts.
        for (int r : results) {
            if (r == Statement.EXECUTE_FAILED) {
                throw new BatchUpdateException("Batch execution had failures", results);
            }
        }
        return results;
    }
    @Override public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException { return executeUpdate(sql); }
    @Override public int executeUpdate(String sql, int[] columnIndexes) throws SQLException { return executeUpdate(sql); }
    @Override public int executeUpdate(String sql, String[] columnNames) throws SQLException { return executeUpdate(sql); }
    @Override public Connection getConnection() throws SQLException { return connection; }
    @Override public ResultSet getGeneratedKeys() throws SQLException {
        if (lastInsertedId == null) {
            return new SalesforceResultSet();
        }
        return new SalesforceResultSet(List.of("Id"), List.of(Map.of("Id", lastInsertedId)));
    }
    @Override public void setPoolable(boolean poolable) throws SQLException { }
    @Override public boolean isPoolable() throws SQLException { return false; }
    @Override public void closeOnCompletion() throws SQLException { }
    @Override public boolean isCloseOnCompletion() throws SQLException { return false; }
    @Override public boolean isClosed() throws SQLException { return closed; }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Not a wrapper for " + iface.getName());
    }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return iface.isInstance(this); }
}
