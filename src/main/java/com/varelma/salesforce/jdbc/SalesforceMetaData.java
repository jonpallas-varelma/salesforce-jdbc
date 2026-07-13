package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.sql.SoqlUtil;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.Types;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JDBC DatabaseMetaData implementation for Salesforce.
 * <p>
 * Provides schema information about Salesforce objects (tables), fields (columns),
 * and relationships by querying the Salesforce REST API.
 * </p>
 *
 * <h2>Caching Strategy</h2>
 * The Describe API responses are cached in a thread-safe {@link ConcurrentHashMap}
 * to minimize repeated API calls. The cache is keyed by object name (e.g., "Account").
 * Cache entries are never invalidated during the connection lifetime.
 *
 * <h2>API Requirements</h2>
 * This metadata provider requires the following Salesforce REST API endpoints:
 * <ul>
 *   <li>{@code /services/data/{version}/sobjects/} - List all SObjects</li>
 *   <li>{@code /services/data/{version}/sobjects/{objectName}/describe/} - Field metadata for a single object</li>
 *   <li>{@code /services/data/{version}/limits} - Organization limits and usage</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 * This metadata object is thread-safe. The cache uses {@link ConcurrentHashMap}
 * to safely handle concurrent metadata queries from multiple threads.
 *
 * <h2>Limitations</h2>
 * <ul>
 *   <li>Primary key relationships are not fully represented in {@link #getPrimaryKeys(String, String, String)}</li>
 *   <li>Foreign key relationships are derived from lookup relationships in Salesforce</li>
 *   <li>Indexes are not fully supported</li>
 * </ul>
 *
 * @see SalesforceConnection
 * @see java.sql.DatabaseMetaData
 */
public class SalesforceMetaData implements DatabaseMetaData {

    private static final String API_VERSION = SalesforceConstants.API_VERSION;

    private static final List<String> TABLE_COLUMNS = List.of(
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE", "REMARKS",
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SELF_REFERENCING_COL_NAME", "REF_GENERATION"
    );

    private static final List<String> COLUMN_COLUMNS = List.of(
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME",
            "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH",
            "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE", "REMARKS",
            "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB",
            "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE",
            "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE",
            "IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN"
    );

    private static final List<String> PK_COLUMNS = List.of(
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME",
            "KEY_SEQ", "PK_NAME"
    );

    private static final List<String> FK_COLUMNS = List.of(
            "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME",
            "FKTABLE_CAT", "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME",
            "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "FK_NAME", "PK_NAME",
            "DEFERRABILITY"
    );

    private static final List<String> INDEX_COLUMNS = List.of(
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "NON_UNIQUE",
            "INDEX_QUALIFIER", "INDEX_NAME", "TYPE", "ORDINAL_POSITION",
            "COLUMN_NAME", "ASC_OR_DESC", "CARDINALITY", "PAGES",
            "FILTER_CONDITION"
    );

    private final SalesforceConnection connection;

    /** Cache for Describe API responses: objectName → full JSON body. */
    private final ConcurrentHashMap<String, String> describeCache = new ConcurrentHashMap<>();

    /** Cache for the global /sobjects/ listing JSON body (the same on every call). */
    private volatile String sObjectListJson;

    /**
     * Guards cache publication against the DDL invalidation protocol. Cache writers snapshot
     * {@link #cacheEpoch} before their HTTP fetch and only publish the fetched body if no
     * invalidate() ran in between — otherwise a fetch that began before a concurrent DDL would
     * repopulate the caches with pre-DDL schema, which (the caches having no TTL) would then be
     * served stale for the rest of the connection's life. Cache reads stay lock-free
     * (ConcurrentHashMap / volatile); this lock is only ever held for field updates, never I/O.
     */
    private final Object cacheLock = new Object();
    private long cacheEpoch = 0; // guarded by cacheLock

    /** Snapshot of the invalidation epoch, taken by cache writers before their HTTP fetch. */
    private long epochSnapshot() {
        synchronized (cacheLock) { return cacheEpoch; }
    }

    /** Publishes a fetched describe body unless an invalidation ran during the fetch. */
    private void publishDescribe(String objectName, String body, long epochBeforeFetch) {
        synchronized (cacheLock) {
            if (cacheEpoch == epochBeforeFetch) {
                describeCache.put(objectName, body);
            }
        }
    }

    /**
     * Cache of parsed describe field maps: objectName → (lowercase field name → field JSON object).
     * Populated on first call; reused by subsequent SELECTs on the same object.
     */
    private final ConcurrentHashMap<String, Map<String, String>> fieldMapCache = new ConcurrentHashMap<>();

    public SalesforceMetaData(SalesforceConnection connection) {
        this.connection = connection;
    }

    // ─── Table listing via /sobjects/ API ────────────────────────────

    @Override
    public ResultSet getTables(String catalog, String schemaPattern, String tableNamePattern, String[] types)
            throws SQLException {

        // If types filter is specified, check that "TABLE" is included
        if (types != null) {
            boolean hasTable = false;
            for (String t : types) {
                if ("TABLE".equalsIgnoreCase(t)) { hasTable = true; break; }
            }
            if (!hasTable) {
                return metadataResultSet(TABLE_COLUMNS, new ArrayList<>());
            }
        }

        try {
            // The global /sobjects/ listing is identical on every call, so fetch it once and
            // reuse the cached body — getTables() is called once per getColumns(), which made
            // this an unnecessary HTTP round-trip on every metadata lookup.
            return parseSObjects(fetchSObjectListJson(), tableNamePattern);

        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to list tables: " + e.getMessage(), e);
        }
    }

    /** Fetches the /sobjects/ listing JSON, caching it for the life of the connection. */
    private String fetchSObjectListJson() throws SQLException {
        String cached = sObjectListJson;
        if (cached != null) return cached;

        long epoch = epochSnapshot();
        String instanceUrl = connection.getInstanceUrl();
        String url = instanceUrl + "/services/data/" + API_VERSION + "/sobjects/";
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .GET();

        SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);
        if (result.statusCode() != 200) {
            throw new SQLException("Failed to list sObjects (HTTP " + result.statusCode() + "): "
                    + result.body());
        }
        // Return the local, not a re-read of the field: a concurrent invalidate() may null the
        // field between the store and a re-read (which then NPEd in parseSObjects). Publication
        // is epoch-guarded so a listing fetched before a concurrent DDL is not cached stale.
        String body = result.body();
        synchronized (cacheLock) {
            if (cacheEpoch == epoch) {
                sObjectListJson = body;
            }
        }
        return body;
    }

    /**
     * Parses the /sobjects/ JSON response into a ResultSet matching the JDBC getTables spec.
     * Only includes queryable sObjects. Applies tableNamePattern filter if specified.
     */
    private ResultSet parseSObjects(String json, String tableNamePattern) {
        List<Map<String, String>> rows = new ArrayList<>();

        // Single O(n) pass per sobject entry (parseObjectFields into a reused map) rather than
        // three full re-scans via extractJsonValue plus a per-entry substring allocation.
        Map<String, String> sobj = new HashMap<>();
        JsonUtil.forEachObjectInArrayPositioned(json, "sobjects", (idx, objStart, objEnd) -> {
            sobj.clear();
            JsonUtil.parseObjectFields(json, objStart, objEnd, sobj);
            if (!"true".equals(sobj.get("queryable"))) return true;
            String name = sobj.get("name");
            if (name == null || !matchesPattern(name, tableNamePattern)) return true;
            String label = sobj.get("label");
            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CAT", null);
            row.put("TABLE_SCHEM", null);
            row.put("TABLE_NAME", name);
            row.put("TABLE_TYPE", "TABLE");
            row.put("REMARKS", label);
            row.put("TYPE_CAT", null);
            row.put("TYPE_SCHEM", null);
            row.put("TYPE_NAME", null);
            row.put("SELF_REFERENCING_COL_NAME", null);
            row.put("REF_GENERATION", null);
            rows.add(row);
            return true;
        });

        // Sort by TABLE_NAME for consistent ordering
        rows.sort(Comparator.comparing(r -> r.get("TABLE_NAME")));

        return metadataResultSet(TABLE_COLUMNS, rows);
    }

    /** Cache for compiled SQL LIKE patterns. */
    private final ConcurrentHashMap<String, java.util.regex.Pattern> patternCache = new ConcurrentHashMap<>();

    /**
     * SQL LIKE pattern match. Supports {@code %} and {@code _} wildcards, with backslash as
     * the escape character advertised by {@link #getSearchStringEscape()}. Null or "%" matches
     * all. Every literal character run is regex-quoted so metacharacters in identifiers
     * (e.g. {@code Foo(}) cannot leak into the compiled pattern.
     */
    private boolean matchesPattern(String value, String pattern) {
        if (value == null) return false;
        if (pattern == null || pattern.equals("%")) return true;
        java.util.regex.Pattern compiled =
                patternCache.computeIfAbsent(pattern, SalesforceMetaData::compileLikePattern);
        return compiled.matcher(value).matches();
    }

    /**
     * Translates a SQL LIKE pattern into a case-insensitive regex, honoring backslash escapes
     * ({@code \%}, {@code \_}, {@code \\}) and {@link java.util.regex.Pattern#quote quoting}
     * every literal run so regex metacharacters can never be interpreted.
     */
    private static java.util.regex.Pattern compileLikePattern(String pattern) {
        StringBuilder regex = new StringBuilder("(?i)");
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\' && i + 1 < pattern.length()) {
                literal.append(pattern.charAt(++i)); // next char is taken literally
            } else if (c == '%' || c == '_') {
                if (literal.length() > 0) {
                    regex.append(java.util.regex.Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '%' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (literal.length() > 0) {
            regex.append(java.util.regex.Pattern.quote(literal.toString()));
        }
        return java.util.regex.Pattern.compile(regex.toString());
    }

    /** True if the pattern contains a {@code %} or {@code _} that is not backslash-escaped. */
    private static boolean hasUnescapedWildcard(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\') { i++; continue; }
            if (c == '%' || c == '_') return true;
        }
        return false;
    }

    @Override
    public ResultSet getTableTypes() throws SQLException {
        List<Map<String, String>> rows = List.of(Map.of("TABLE_TYPE", "TABLE"));
        return metadataResultSet(List.of("TABLE_TYPE"), rows);
    }

    @Override
    public ResultSet getSchemas() throws SQLException {
        return metadataResultSet(List.of("TABLE_SCHEM", "TABLE_CATALOG"), new ArrayList<>());
    }

    @Override
    public ResultSet getSchemas(String catalog, String schemaPattern) throws SQLException {
        return getSchemas();
    }

    @Override
    public ResultSet getCatalogs() throws SQLException {
        return metadataResultSet(List.of("TABLE_CAT"), new ArrayList<>());
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connection;
    }

    // ─── Describe API helper (cached) ────────────────────────────────

    /**
     * Calls the Salesforce Describe API for the given sObject.
     * Results are cached in a ConcurrentHashMap to avoid redundant HTTP calls.
     * Returns the full JSON response body.
     */
    private String describeObject(String objectName) throws SQLException {
        // Reject anything that is not a valid API name before it reaches the REST URL path —
        // the tokenizer accepts arbitrary characters inside double-quoted identifiers, which
        // could otherwise inject path segments (/, .., ?, #) into the describe URL.
        SoqlUtil.requireValidIdentifier(objectName);

        // Check cache first
        String cached = describeCache.get(objectName);
        if (cached != null) return cached;

        if (connection.isClosed()) {
            throw new SQLException("Connection is closed");
        }

        long epoch = epochSnapshot();
        try {
            String instanceUrl = connection.getInstanceUrl();
            String url = instanceUrl + "/services/data/" + API_VERSION
                    + "/sobjects/" + objectName + "/describe";

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .GET();

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            if (result.statusCode() != 200) {
                throw new SQLException("Failed to describe " + objectName
                        + " (HTTP " + result.statusCode() + "): " + result.body());
            }

            // Cache the result (skipped if a DDL invalidation ran while the fetch was in flight)
            publishDescribe(objectName, result.body(), epoch);
            return result.body();

        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to describe " + objectName + ": " + e.getMessage(), e);
        }
    }

    /**
     * Public access to the cached describe result.
     * Used by SalesforceStatement.describeFields() to avoid duplicate HTTP calls.
     */
    public String getCachedDescribe(String objectName) throws SQLException {
        return describeObject(objectName);
    }

    /**
     * Returns a map of lowercase field name → field JSON object for the given table.
     * Parses the describe response on first call and caches the parsed result.
     */
    public Map<String, String> getFieldMap(String objectName) throws SQLException {
        Map<String, String> cached = fieldMapCache.get(objectName);
        if (cached != null) return cached;

        long epoch = epochSnapshot();
        String describeJson = getCachedDescribe(objectName);
        if (describeJson == null) return Map.of();

        Map<String, String> map = new LinkedHashMap<>();
        JsonUtil.forEachObjectInArray(describeJson, "fields", (idx, fieldObj) -> {
            String name = JsonUtil.extractJsonValue(fieldObj, "name");
            if (name != null) map.put(name.toLowerCase(), fieldObj);
            return true;
        });
        synchronized (cacheLock) {
            // Publish only if no DDL invalidation ran while the describe was being fetched/parsed.
            if (cacheEpoch == epoch) {
                fieldMapCache.put(objectName, map);
            }
        }
        return map;
    }

    /**
     * Drops every cached describe/field-map entry and the global sObject listing. Called after
     * DDL (CREATE/ALTER/DROP TABLE) executed on this connection so subsequent metadata and
     * {@code SELECT *} expansion see the changed schema instead of stale caches.
     */
    public void invalidateAll() {
        synchronized (cacheLock) {
            cacheEpoch++;
            describeCache.clear();
            fieldMapCache.clear();
            sObjectListJson = null;
        }
    }

    /**
     * Drops the cached describe and field-map entries for a single object (matched
     * case-insensitively, consistent with the rest of this class) and the global sObject
     * listing, so a following CREATE/ALTER/DROP TABLE on that object is reflected immediately.
     */
    public void invalidate(String objectName) {
        if (objectName == null) return;
        synchronized (cacheLock) {
            cacheEpoch++;
            describeCache.keySet().removeIf(k -> k.equalsIgnoreCase(objectName));
            fieldMapCache.keySet().removeIf(k -> k.equalsIgnoreCase(objectName));
            // Any DDL that targets an object also changes the org's sObject catalog (a new/dropped
            // object), so force the /sobjects/ listing to be re-fetched as well.
            sObjectListJson = null;
        }
    }

    /**
     * Returns the SOQL relationship name for a reference field on the given object.
     * For example, getRelationshipName("Contact", "AccountId") returns "Account".
     * Returns null if the field is not a reference type or has no relationship name.
     *
     * <p>Uses the cached Describe API response to avoid redundant HTTP calls.
     */
    public String getRelationshipName(String objectName, String fkFieldName) throws SQLException {
        String json = getCachedDescribe(objectName);
        if (json == null) return null;

        String[] result = {null};
        JsonUtil.forEachObjectInArray(json, "fields", (idx, fieldJson) -> {
            String fieldName = JsonUtil.extractJsonValue(fieldJson, "name");
            if (!fkFieldName.equalsIgnoreCase(fieldName)) return true;
            if (!"reference".equals(JsonUtil.extractJsonValue(fieldJson, "type"))) return true;
            result[0] = JsonUtil.extractJsonValue(fieldJson, "relationshipName");
            return false; // stop iteration
        });
        return result[0];
    }

    /**
     * Returns table names that match the given pattern.
     * Uses the existing getTables() to list sObjects.
     */
    private List<String> getMatchingTableNames(String tableNamePattern) throws SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = getTables(null, null, tableNamePattern, null)) {
            while (rs.next()) {
                names.add(rs.getString("TABLE_NAME"));
            }
        }
        return names;
    }

    // ─── Composite API for batch describe ────────────────────────────

    /**
     * Batch-describes multiple objects in groups of 25 via the Composite API.
     * Stores results in the describe cache. Falls back to sequential on error.
     */
    private void batchDescribeObjects(List<String> objectNames) throws SQLException {
        String instanceUrl = connection.getInstanceUrl();
        String apiBase = "/services/data/" + API_VERSION;

        List<String> uncached = new ArrayList<>();
        for (String name : objectNames) {
            if (!describeCache.containsKey(name)) uncached.add(name);
        }
        if (uncached.isEmpty()) return;

        long epoch = epochSnapshot();
        // Each chunk is processed independently so one bad chunk doesn't abort subsequent
        // chunks, matching the pre-refactor fallback-to-sequential-describes semantic.
        for (int chunkStart = 0; chunkStart < uncached.size(); chunkStart += CompositeApi.CHUNK_SIZE) {
            final int cs = chunkStart;
            final int ce = Math.min(chunkStart + CompositeApi.CHUNK_SIZE, uncached.size());
            try {
                CompositeApi.executeInChunks(connection, instanceUrl, apiBase,
                        ce - cs,
                        i -> "{\"method\":\"GET\",\"url\":\""
                                + apiBase + "/sobjects/" + uncached.get(cs + i) + "/describe\","
                                + "\"referenceId\":\"desc_" + (cs + i) + "\"}",
                        (ignoredStart, ignoredEnd, result) -> {
                            if (result.statusCode() != 200) {
                                fallbackSequentialDescribes(uncached, cs, ce);
                                return;
                            }
                            parseCompositeDescribeResults(result.body(), uncached, cs, ce, epoch);
                        });
            } catch (SQLException e) {
                fallbackSequentialDescribes(uncached, cs, ce);
            }
        }
    }

    private void fallbackSequentialDescribes(List<String> names, int start, int end) {
        for (int i = start; i < end; i++) {
            try { describeObject(names.get(i)); } catch (SQLException ignore) { }
        }
    }

    /**
     * Parses the Composite API response for batch describe requests.
     * Extracts the "body" from each subrequest response and caches it.
     */
    private void parseCompositeDescribeResults(String json, List<String> objectNames,
                                                int chunkStart, int chunkEnd, long epochBeforeFetch) {
        JsonUtil.forEachObjectInArray(json, "compositeResponse", (idx, responseObj) -> {
            int targetIdx = chunkStart + idx;
            if (targetIdx >= chunkEnd) return false;
            if (!"200".equals(JsonUtil.extractJsonValue(responseObj, "httpStatusCode"))) return true;

            // The "body" value is a JSON object — extract it as a substring
            int bodyIdx = responseObj.indexOf("\"body\"");
            if (bodyIdx < 0) return true;
            int bodyObjStart = responseObj.indexOf('{', bodyIdx + 6);
            if (bodyObjStart < 0) return true;
            int bodyObjEnd = JsonUtil.findMatchingBrace(responseObj, bodyObjStart);
            if (bodyObjEnd < 0) return true;

            publishDescribe(objectNames.get(targetIdx),
                    responseObj.substring(bodyObjStart, bodyObjEnd + 1), epochBeforeFetch);
            return true;
        });
    }

    // ─── Type mapping helpers ────────────────────────────────────────

    // Precomputed lowercase-keyed maps: Salesforce describe always returns lowercase type names,
    // but we lowercase the input defensively in case a test or caller passes a mixed-case type.
    private static final Map<String, Integer> SF_TYPE_TO_SQL_TYPE = Map.ofEntries(
            Map.entry("id", Types.VARCHAR),
            Map.entry("reference", Types.VARCHAR),
            Map.entry("string", Types.VARCHAR),
            Map.entry("picklist", Types.VARCHAR),
            Map.entry("multipicklist", Types.VARCHAR),
            Map.entry("combobox", Types.VARCHAR),
            Map.entry("url", Types.VARCHAR),
            Map.entry("email", Types.VARCHAR),
            Map.entry("phone", Types.VARCHAR),
            Map.entry("encryptedstring", Types.VARCHAR),
            Map.entry("textarea", Types.LONGVARCHAR),
            Map.entry("boolean", Types.BOOLEAN),
            Map.entry("int", Types.INTEGER),
            Map.entry("double", Types.DOUBLE),
            Map.entry("percent", Types.DOUBLE),
            Map.entry("currency", Types.DECIMAL),
            Map.entry("date", Types.DATE),
            Map.entry("datetime", Types.TIMESTAMP),
            Map.entry("time", Types.TIME),
            Map.entry("base64", Types.BLOB));

    private static final Set<String> STRING_TYPES = Set.of(
            "id", "reference", "string", "picklist", "multipicklist",
            "combobox", "url", "email", "phone", "encryptedstring", "textarea");

    /** Maps a Salesforce field type to a java.sql.Types constant. */
    static int mapSalesforceTypeToSqlType(String sfType) {
        if (sfType == null) return Types.VARCHAR;
        Integer v = SF_TYPE_TO_SQL_TYPE.get(sfType.toLowerCase());
        return v != null ? v : Types.VARCHAR;
    }

    /**
     * Computes the COLUMN_SIZE for a given Salesforce field type.
     * Uses length for string types and precision for numeric types.
     */
    private int computeColumnSize(String sfType, String length, String precision) {
        if (sfType == null) return 0;
        switch (sfType.toLowerCase()) {
            case "boolean": return 1;
            case "date": return 10;
            case "datetime": return 29;
            case "time": return 8;
            case "int":
                return precision != null ? JsonUtil.parseIntSafe(precision, 0) : 10;
            case "double": case "currency": case "percent":
                return precision != null ? JsonUtil.parseIntSafe(precision, 0) : 18;
            default:
                return length != null ? JsonUtil.parseIntSafe(length, 0) : 0;
        }
    }

    /** Returns true if the Salesforce type is a string/text type. */
    private static boolean isStringType(String sfType) {
        return sfType != null && STRING_TYPES.contains(sfType.toLowerCase());
    }

    /**
     * Extracts string values from a JSON array, e.g. "referenceTo":["Account","Contact"].
     * Returns an empty list if the key is not found or the array is empty.
     */
    private List<String> extractJsonArrayStrings(String json, String key) {
        List<String> result = new ArrayList<>();
        String search = "\"" + key + "\"";
        int keyIdx = json.indexOf(search);
        if (keyIdx < 0) return result;

        int arrStart = json.indexOf('[', keyIdx);
        if (arrStart < 0) return result;

        int arrEnd = JsonUtil.findMatchingBracket(json, arrStart);
        if (arrEnd < 0) return result;

        String arrContent = json.substring(arrStart + 1, arrEnd).trim();
        if (arrContent.isEmpty()) return result;

        // Parse quoted strings from the array
        int pos = 0;
        while (pos < arrContent.length()) {
            int strStart = arrContent.indexOf('"', pos);
            if (strStart < 0) break;
            int strEnd = arrContent.indexOf('"', strStart + 1);
            if (strEnd < 0) break;
            result.add(arrContent.substring(strStart + 1, strEnd));
            pos = strEnd + 1;
        }

        return result;
    }

    // ─── Existing stub methods ───────────────────────────────────────

    @Override public boolean allTablesAreSelectable() throws SQLException { return false; }
    @Override public boolean generatedKeyAlwaysReturned() throws SQLException { return false; }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Not a wrapper for " + iface.getName());
    }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return iface.isInstance(this); }
	@Override
	public boolean allProceduresAreCallable() throws SQLException {
		return true;
	}
	@Override
	public String getURL() throws SQLException {
		return null;
	}
	@Override
	public String getUserName() throws SQLException {
		return null;
	}
	@Override
	public boolean isReadOnly() throws SQLException {
		return false;
	}
	@Override
	public boolean nullsAreSortedHigh() throws SQLException {
		return false;
	}
	@Override
	public boolean nullsAreSortedLow() throws SQLException {
		return false;
	}
	@Override
	public boolean nullsAreSortedAtStart() throws SQLException {
		return false;
	}
	@Override
	public boolean nullsAreSortedAtEnd() throws SQLException {
		return false;
	}
	@Override
	public String getDatabaseProductName() throws SQLException {
		return "Salesforce";
	}
	@Override
	public String getDatabaseProductVersion() throws SQLException {
		return "v62.0";
	}
	@Override
	public String getDriverName() throws SQLException {
		return "salesforce-jdbc";
	}
	@Override
	public String getDriverVersion() throws SQLException {
		return "0.1";
	}
	@Override
	public int getDriverMajorVersion() {
		return 0;
	}
	@Override
	public int getDriverMinorVersion() {
		return 1;
	}
	@Override
	public boolean usesLocalFiles() throws SQLException {
		return false;
	}
	@Override
	public boolean usesLocalFilePerTable() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMixedCaseIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesUpperCaseIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesLowerCaseIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesMixedCaseIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMixedCaseQuotedIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesUpperCaseQuotedIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesLowerCaseQuotedIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public boolean storesMixedCaseQuotedIdentifiers() throws SQLException {
		return false;
	}
	@Override
	public String getIdentifierQuoteString() throws SQLException {
		return "\""; // SQL-92 standard double-quote identifier quoting
	}
	@Override
	public String getSQLKeywords() throws SQLException {
		return "SOQL,SOSL,TYPEOF,USING,SCOPE,DATA,CATEGORY,GROUP,ROLLUP,CUBE,HAVING";
	}
	@Override
	public String getNumericFunctions() throws SQLException {
		return null;
	}
	@Override
	public String getStringFunctions() throws SQLException {
		return null;
	}
	@Override
	public String getSystemFunctions() throws SQLException {
		return null;
	}
	@Override
	public String getTimeDateFunctions() throws SQLException {
		return null;
	}
	@Override
	public String getSearchStringEscape() throws SQLException {
		return "\\";
	}
	@Override
	public String getExtraNameCharacters() throws SQLException {
		return "";
	}
	@Override
	public boolean supportsAlterTableWithAddColumn() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsAlterTableWithDropColumn() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsColumnAliasing() throws SQLException {
		return true;
	}
	@Override
	public boolean nullPlusNonNullIsNull() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsConvert() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsConvert(int fromType, int toType) throws SQLException {
		return false;
	}
	@Override
	public boolean supportsTableCorrelationNames() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsDifferentTableCorrelationNames() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsExpressionsInOrderBy() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsOrderByUnrelated() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsGroupBy() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsGroupByUnrelated() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsGroupByBeyondSelect() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsLikeEscapeClause() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMultipleResultSets() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMultipleTransactions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsNonNullableColumns() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMinimumSQLGrammar() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsCoreSQLGrammar() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsExtendedSQLGrammar() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsANSI92EntryLevelSQL() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsANSI92IntermediateSQL() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsANSI92FullSQL() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsIntegrityEnhancementFacility() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsOuterJoins() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsFullOuterJoins() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsLimitedOuterJoins() throws SQLException {
		return true;
	}
	@Override
	public String getSchemaTerm() throws SQLException {
		return "schema";
	}
	@Override
	public String getProcedureTerm() throws SQLException {
		return "procedure";
	}
	@Override
	public String getCatalogTerm() throws SQLException {
		return "organization";
	}
	@Override
	public boolean isCatalogAtStart() throws SQLException {
		return false;
	}
	@Override
	public String getCatalogSeparator() throws SQLException {
		return null;
	}
	@Override
	public boolean supportsSchemasInDataManipulation() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsSchemasInProcedureCalls() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsSchemasInTableDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsSchemasInIndexDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsSchemasInPrivilegeDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsCatalogsInDataManipulation() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsCatalogsInProcedureCalls() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsCatalogsInTableDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsCatalogsInIndexDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsCatalogsInPrivilegeDefinitions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsPositionedDelete() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsPositionedUpdate() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsSelectForUpdate() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsStoredProcedures() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsSubqueriesInComparisons() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsSubqueriesInExists() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsSubqueriesInIns() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsSubqueriesInQuantifieds() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsCorrelatedSubqueries() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsUnion() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsUnionAll() throws SQLException {
		return true;
	}
	@Override
	public boolean supportsOpenCursorsAcrossCommit() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsOpenCursorsAcrossRollback() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsOpenStatementsAcrossCommit() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsOpenStatementsAcrossRollback() throws SQLException {
		return false;
	}
	@Override
	public int getMaxBinaryLiteralLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxCharLiteralLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnsInGroupBy() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnsInIndex() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnsInOrderBy() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnsInSelect() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxColumnsInTable() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxConnections() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxCursorNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxIndexLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxSchemaNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxProcedureNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxCatalogNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxRowSize() throws SQLException {
		return 0;
	}
	@Override
	public boolean doesMaxRowSizeIncludeBlobs() throws SQLException {
		return false;
	}
	@Override
	public int getMaxStatementLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxStatements() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxTableNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxTablesInSelect() throws SQLException {
		return 0;
	}
	@Override
	public int getMaxUserNameLength() throws SQLException {
		return 0;
	}
	@Override
	public int getDefaultTransactionIsolation() throws SQLException {
		return 0;
	}
	@Override
	public boolean supportsTransactions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsTransactionIsolationLevel(int level) throws SQLException {
		return false;
	}
	@Override
	public boolean supportsDataDefinitionAndDataManipulationTransactions() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsDataManipulationTransactionsOnly() throws SQLException {
		return false;
	}
	@Override
	public boolean dataDefinitionCausesTransactionCommit() throws SQLException {
		return false;
	}
	@Override
	public boolean dataDefinitionIgnoredInTransactions() throws SQLException {
		return false;
	}
	@Override
	public ResultSet getProcedures(String catalog, String schemaPattern, String procedureNamePattern)
			throws SQLException {
		return metadataResultSet(List.of(
				"PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "RESERVED4", "RESERVED5",
				"RESERVED6", "REMARKS", "PROCEDURE_TYPE", "SPECIFIC_NAME"), new ArrayList<>());
	}
	@Override
	public ResultSet getProcedureColumns(String catalog, String schemaPattern, String procedureNamePattern,
			String columnNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "COLUMN_NAME", "COLUMN_TYPE",
				"DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE",
				"REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
				"ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME"), new ArrayList<>());
	}
	// getTables, getSchemas, getCatalogs, getTableTypes implemented above
	@Override
	public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern)
			throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		// Get matching table names
		List<String> tableNames = getMatchingTableNames(tableNamePattern);

		// A non-wildcard pattern names one concrete table; a describe failure there is a real
		// error (permission denied, deleted object) the caller must see — not an empty result.
		boolean singleExplicitTable = tableNamePattern != null
				&& !hasUnescapedWildcard(tableNamePattern);

		// Batch-describe objects via Composite API when there are multiple tables
		if (tableNames.size() > 1) {
			batchDescribeObjects(tableNames);
		}

		for (String tableName : tableNames) {
			try {
				String json = describeObject(tableName);

				// Single O(n) pass per field object (parseObjectFields into a reused map) instead of
				// ~10 full re-scans via extractJsonValue plus a per-field substring allocation.
				Map<String, String> field = new HashMap<>();
				JsonUtil.forEachObjectInArrayPositioned(json, "fields", (idx, objStart, objEnd) -> {
					field.clear();
					JsonUtil.parseObjectFields(json, objStart, objEnd, field);

					String fieldName = field.get("name");
					if (fieldName == null || !matchesPattern(fieldName, columnNamePattern)) return true;

					String fieldType = field.get("type");
					String length = field.get("length");
					String precision = field.get("precision");
					String scale = field.get("scale");
					String nillable = field.get("nillable");

					int sqlType = mapSalesforceTypeToSqlType(fieldType);
					int columnSize = computeColumnSize(fieldType, length, precision);

					Map<String, String> row = new LinkedHashMap<>();
					row.put("TABLE_CAT", null);
					row.put("TABLE_SCHEM", null);
					row.put("TABLE_NAME", tableName);
					row.put("COLUMN_NAME", fieldName);
					row.put("DATA_TYPE", String.valueOf(sqlType));
					row.put("TYPE_NAME", fieldType != null ? fieldType : "string");
					row.put("COLUMN_SIZE", String.valueOf(columnSize));
					row.put("BUFFER_LENGTH", null);
					row.put("DECIMAL_DIGITS", scale);
					row.put("NUM_PREC_RADIX", "10");
					row.put("NULLABLE", "true".equals(nillable)
							? String.valueOf(DatabaseMetaData.columnNullable)
							: String.valueOf(DatabaseMetaData.columnNoNulls));
					row.put("REMARKS", field.get("label"));
					row.put("COLUMN_DEF", field.get("defaultValue"));
					row.put("SQL_DATA_TYPE", null);
					row.put("SQL_DATETIME_SUB", null);
					row.put("CHAR_OCTET_LENGTH", isStringType(fieldType) ? length : null);
					row.put("ORDINAL_POSITION", String.valueOf(idx + 1));
					row.put("IS_NULLABLE", "true".equals(nillable) ? "YES" : "NO");
					row.put("SCOPE_CATALOG", null);
					row.put("SCOPE_SCHEMA", null);
					row.put("SCOPE_TABLE", null);
					row.put("SOURCE_DATA_TYPE", null);
					row.put("IS_AUTOINCREMENT", "true".equals(field.get("autoNumber")) ? "YES" : "NO");
					row.put("IS_GENERATEDCOLUMN", "true".equals(field.get("calculated")) ? "YES" : "NO");
					rows.add(row);
					return true;
				});
			} catch (SQLException e) {
				// For one explicitly-named table, surface the failure; only swallow per-table
				// errors while iterating a wildcard/multi-table list.
				if (singleExplicitTable) {
					throw e;
				}
			}
		}

		return metadataResultSet(COLUMN_COLUMNS, rows);
	}
	@Override
	public ResultSet getColumnPrivileges(String catalog, String schema, String table, String columnNamePattern)
			throws SQLException {
		return metadataResultSet(List.of(
				"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "GRANTOR", "GRANTEE",
				"PRIVILEGE", "IS_GRANTABLE"), new ArrayList<>());
	}
	@Override
	public ResultSet getTablePrivileges(String catalog, String schemaPattern, String tableNamePattern)
			throws SQLException {
		return metadataResultSet(List.of(
				"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "GRANTOR", "GRANTEE",
				"PRIVILEGE", "IS_GRANTABLE"), new ArrayList<>());
	}
	@Override
	public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope, boolean nullable)
			throws SQLException {
		return metadataResultSet(List.of(
				"SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE",
				"BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN"), new ArrayList<>());
	}
	@Override
	public ResultSet getVersionColumns(String catalog, String schema, String table) throws SQLException {
		return metadataResultSet(List.of(
				"SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE",
				"BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN"), new ArrayList<>());
	}
	@Override
	public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		if (table == null || table.isEmpty()) {
			return metadataResultSet(PK_COLUMNS, rows);
		}

		// Every Salesforce sObject has an "Id" primary key
		Map<String, String> row = new LinkedHashMap<>();
		row.put("TABLE_CAT", null);
		row.put("TABLE_SCHEM", null);
		row.put("TABLE_NAME", table);
		row.put("COLUMN_NAME", "Id");
		row.put("KEY_SEQ", "1");
		row.put("PK_NAME", "PK_" + table);
		rows.add(row);

		return metadataResultSet(PK_COLUMNS, rows);
	}
	@Override
	public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		if (table == null || table.isEmpty()) {
			return metadataResultSet(FK_COLUMNS, rows);
		}

		try {
			String json = describeObject(table);

			JsonUtil.forEachObjectInArray(json, "fields", (idx, fieldJson) -> {
				if (!"reference".equals(JsonUtil.extractJsonValue(fieldJson, "type"))) return true;

				List<String> referenceTo = extractJsonArrayStrings(fieldJson, "referenceTo");
				if (referenceTo.isEmpty()) return true;

				String fieldName = JsonUtil.extractJsonValue(fieldJson, "name");
				// Emit one FK row per parent object. Polymorphic lookups (e.g. Task.WhoId →
				// Contact, Lead) reference several parents; reporting only referenceTo[0] hid real
				// relationships and disagreed with getCrossReference, which matches any parent.
				boolean polymorphic = referenceTo.size() > 1;
				for (String refTable : referenceTo) {
					Map<String, String> row = new LinkedHashMap<>();
					row.put("PKTABLE_CAT", null);
					row.put("PKTABLE_SCHEM", null);
					row.put("PKTABLE_NAME", refTable);
					row.put("PKCOLUMN_NAME", "Id");
					row.put("FKTABLE_CAT", null);
					row.put("FKTABLE_SCHEM", null);
					row.put("FKTABLE_NAME", table);
					row.put("FKCOLUMN_NAME", fieldName);
					row.put("KEY_SEQ", "1"); // each Salesforce reference is a single-column FK ⇒ seq 1
					row.put("UPDATE_RULE", String.valueOf(DatabaseMetaData.importedKeyNoAction));
					row.put("DELETE_RULE", String.valueOf(DatabaseMetaData.importedKeySetNull));
					row.put("FK_NAME", polymorphic
							? "FK_" + table + "_" + fieldName + "_" + refTable
							: "FK_" + table + "_" + fieldName);
					row.put("PK_NAME", "PK_" + refTable);
					row.put("DEFERRABILITY", String.valueOf(DatabaseMetaData.importedKeyNotDeferrable));
					rows.add(row);
				}
				return true;
			});
		} catch (SQLException e) {
			// Return what we have so far
		}

		return metadataResultSet(FK_COLUMNS, rows);
	}
	@Override
	public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		if (table == null || table.isEmpty()) {
			return metadataResultSet(FK_COLUMNS, rows);
		}

		try {
			String json = describeObject(table);

			// The "childRelationships" array lists all objects referencing this one
			JsonUtil.forEachObjectInArray(json, "childRelationships", (idx, crJson) -> {
				String childSObject = JsonUtil.extractJsonValue(crJson, "childSObject");
				String field = JsonUtil.extractJsonValue(crJson, "field");
				if (childSObject == null || field == null) return true;
				if ("true".equals(JsonUtil.extractJsonValue(crJson, "deprecatedAndHidden"))) return true;

				Map<String, String> row = new LinkedHashMap<>();
				row.put("PKTABLE_CAT", null);
				row.put("PKTABLE_SCHEM", null);
				row.put("PKTABLE_NAME", table);
				row.put("PKCOLUMN_NAME", "Id");
				row.put("FKTABLE_CAT", null);
				row.put("FKTABLE_SCHEM", null);
				row.put("FKTABLE_NAME", childSObject);
				row.put("FKCOLUMN_NAME", field);
				row.put("KEY_SEQ", "1"); // each Salesforce reference is a single-column FK ⇒ seq 1
				row.put("UPDATE_RULE", String.valueOf(DatabaseMetaData.importedKeyNoAction));
				row.put("DELETE_RULE", String.valueOf(DatabaseMetaData.importedKeySetNull));
				row.put("FK_NAME", "FK_" + childSObject + "_" + field);
				row.put("PK_NAME", "PK_" + table);
				row.put("DEFERRABILITY", String.valueOf(DatabaseMetaData.importedKeyNotDeferrable));
				rows.add(row);
				return true;
			});
		} catch (SQLException e) {
			// Return what we have so far
		}

		// Sort by child table name for consistent ordering
		rows.sort(Comparator.comparing(r -> r.get("FKTABLE_NAME")));

		return metadataResultSet(FK_COLUMNS, rows);
	}
	@Override
	public ResultSet getCrossReference(String parentCatalog, String parentSchema, String parentTable,
			String foreignCatalog, String foreignSchema, String foreignTable) throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		if (parentTable == null || foreignTable == null) {
			return metadataResultSet(FK_COLUMNS, rows);
		}

		try {
			String json = describeObject(foreignTable);

			JsonUtil.forEachObjectInArray(json, "fields", (idx, fieldJson) -> {
				if (!"reference".equals(JsonUtil.extractJsonValue(fieldJson, "type"))) return true;
				List<String> referenceTo = extractJsonArrayStrings(fieldJson, "referenceTo");
				// Salesforce object names are case-insensitive; match accordingly (the rest of the
				// metadata layer already does) and emit the canonical API name from referenceTo
				// rather than echoing the caller's casing.
				String canonicalParent = null;
				for (String ref : referenceTo) {
					if (ref.equalsIgnoreCase(parentTable)) { canonicalParent = ref; break; }
				}
				if (canonicalParent == null) return true;

				String fieldName = JsonUtil.extractJsonValue(fieldJson, "name");
				Map<String, String> row = new LinkedHashMap<>();
				row.put("PKTABLE_CAT", null);
				row.put("PKTABLE_SCHEM", null);
				row.put("PKTABLE_NAME", canonicalParent);
				row.put("PKCOLUMN_NAME", "Id");
				row.put("FKTABLE_CAT", null);
				row.put("FKTABLE_SCHEM", null);
				row.put("FKTABLE_NAME", foreignTable);
				row.put("FKCOLUMN_NAME", fieldName);
				row.put("KEY_SEQ", "1"); // each Salesforce reference is a single-column FK ⇒ seq 1
				row.put("UPDATE_RULE", String.valueOf(DatabaseMetaData.importedKeyNoAction));
				row.put("DELETE_RULE", String.valueOf(DatabaseMetaData.importedKeySetNull));
				row.put("FK_NAME", "FK_" + foreignTable + "_" + fieldName);
				row.put("PK_NAME", "PK_" + canonicalParent);
				row.put("DEFERRABILITY", String.valueOf(DatabaseMetaData.importedKeyNotDeferrable));
				rows.add(row);
				return true;
			});
		} catch (SQLException e) {
			// Return what we have so far
		}

		return metadataResultSet(FK_COLUMNS, rows);
	}
	@Override
	public ResultSet getTypeInfo() throws SQLException {
		// JDBC requires a result set (the 18 fixed columns) describing supported types.
		// Returning null broke tools (DbVisualizer, DataGrip, Hibernate dialect resolution).
		List<String> cols = List.of(
				"TYPE_NAME", "DATA_TYPE", "PRECISION", "LITERAL_PREFIX", "LITERAL_SUFFIX",
				"CREATE_PARAMS", "NULLABLE", "CASE_SENSITIVE", "SEARCHABLE", "UNSIGNED_ATTRIBUTE",
				"FIXED_PREC_SCALE", "AUTO_INCREMENT", "LOCAL_TYPE_NAME", "MINIMUM_SCALE",
				"MAXIMUM_SCALE", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "NUM_PREC_RADIX");
		List<Map<String, String>> rows = new ArrayList<>();
		rows.add(typeInfoRow("VARCHAR", Types.VARCHAR, 255, "'", "'", true));
		rows.add(typeInfoRow("LONGVARCHAR", Types.LONGVARCHAR, 131072, "'", "'", true));
		rows.add(typeInfoRow("BOOLEAN", Types.BOOLEAN, 1, null, null, false));
		rows.add(typeInfoRow("INTEGER", Types.INTEGER, 18, null, null, false));
		rows.add(typeInfoRow("DOUBLE", Types.DOUBLE, 18, null, null, false));
		rows.add(typeInfoRow("DECIMAL", Types.DECIMAL, 18, null, null, false));
		rows.add(typeInfoRow("DATE", Types.DATE, 10, "'", "'", false));
		rows.add(typeInfoRow("TIME", Types.TIME, 8, "'", "'", false));
		rows.add(typeInfoRow("TIMESTAMP", Types.TIMESTAMP, 28, "'", "'", false));
		rows.add(typeInfoRow("BLOB", Types.BLOB, Integer.MAX_VALUE, null, null, false));
		return metadataResultSet(cols, rows);
	}

	private static Map<String, String> typeInfoRow(String name, int dataType, int precision,
			String literalPrefix, String literalSuffix, boolean caseSensitive) {
		Map<String, String> r = new LinkedHashMap<>();
		r.put("TYPE_NAME", name);
		r.put("DATA_TYPE", String.valueOf(dataType));
		r.put("PRECISION", String.valueOf(precision));
		r.put("LITERAL_PREFIX", literalPrefix);
		r.put("LITERAL_SUFFIX", literalSuffix);
		r.put("CREATE_PARAMS", null);
		r.put("NULLABLE", String.valueOf(DatabaseMetaData.typeNullable));
		r.put("CASE_SENSITIVE", String.valueOf(caseSensitive));
		r.put("SEARCHABLE", String.valueOf(DatabaseMetaData.typeSearchable));
		r.put("UNSIGNED_ATTRIBUTE", "false");
		r.put("FIXED_PREC_SCALE", "false");
		r.put("AUTO_INCREMENT", "false");
		r.put("LOCAL_TYPE_NAME", name);
		r.put("MINIMUM_SCALE", "0");
		r.put("MAXIMUM_SCALE", "0");
		r.put("SQL_DATA_TYPE", null);
		r.put("SQL_DATETIME_SUB", null);
		r.put("NUM_PREC_RADIX", "10");
		return r;
	}
	@Override
	public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique, boolean approximate)
			throws SQLException {
		List<Map<String, String>> rows = new ArrayList<>();

		if (table == null || table.isEmpty()) {
			return metadataResultSet(INDEX_COLUMNS, rows);
		}

		try {
			String json = describeObject(table);

			// Single O(n) pass per field object (parseObjectFields into a reused map) instead of
			// six full re-scans via extractJsonValue plus a per-field substring allocation.
			Map<String, String> field = new HashMap<>();
			JsonUtil.forEachObjectInArrayPositioned(json, "fields", (idx, objStart, objEnd) -> {
				field.clear();
				JsonUtil.parseObjectFields(json, objStart, objEnd, field);

				String fieldType = field.get("type");
				String isUnique = field.get("unique");
				String isIdLookup = field.get("idLookup");
				String isExternalId = field.get("externalId");

				boolean isIndexed = "true".equals(isIdLookup) || "true".equals(isExternalId)
						|| "true".equals(isUnique) || "id".equals(fieldType);
				boolean fieldIsUnique = "true".equals(isUnique) || "id".equals(fieldType);

				if (!isIndexed || (unique && !fieldIsUnique)) return true;

				String fieldName = field.get("name");
				Map<String, String> row = new LinkedHashMap<>();
				row.put("TABLE_CAT", null);
				row.put("TABLE_SCHEM", null);
				row.put("TABLE_NAME", table);
				row.put("NON_UNIQUE", fieldIsUnique ? "false" : "true");
				row.put("INDEX_QUALIFIER", null);
				row.put("INDEX_NAME", "IDX_" + table + "_" + fieldName);
				row.put("TYPE", String.valueOf(DatabaseMetaData.tableIndexOther));
				row.put("ORDINAL_POSITION", "1");
				row.put("COLUMN_NAME", fieldName);
				row.put("ASC_OR_DESC", "A");
				row.put("CARDINALITY", "0");
				row.put("PAGES", "0");
				row.put("FILTER_CONDITION", null);
				rows.add(row);
				return true;
			});
		} catch (SQLException e) {
			// Return what we have so far
		}

		return metadataResultSet(INDEX_COLUMNS, rows);
	}
	@Override
	public boolean supportsResultSetType(int type) throws SQLException {
		// The driver hands out TYPE_SCROLL_INSENSITIVE statements and JDBC mandates
		// TYPE_FORWARD_ONLY support for every driver.
		return type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE;
	}
	@Override
	public boolean supportsResultSetConcurrency(int type, int concurrency) throws SQLException {
		return (type == ResultSet.TYPE_FORWARD_ONLY || type == ResultSet.TYPE_SCROLL_INSENSITIVE)
				&& concurrency == ResultSet.CONCUR_READ_ONLY;
	}
	@Override
	public boolean ownUpdatesAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean ownDeletesAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean ownInsertsAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean othersUpdatesAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean othersDeletesAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean othersInsertsAreVisible(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean updatesAreDetected(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean deletesAreDetected(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean insertsAreDetected(int type) throws SQLException {
		return false;
	}
	@Override
	public boolean supportsBatchUpdates() throws SQLException {
		return true;
	}
	@Override
	public ResultSet getUDTs(String catalog, String schemaPattern, String typeNamePattern, int[] types)
			throws SQLException {
		return metadataResultSet(List.of(
				"TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "CLASS_NAME", "DATA_TYPE",
				"REMARKS", "BASE_TYPE"), new ArrayList<>());
	}
	// getConnection() implemented above
	@Override
	public boolean supportsSavepoints() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsNamedParameters() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsMultipleOpenResults() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsGetGeneratedKeys() throws SQLException {
		return false;
	}
	@Override
	public ResultSet getSuperTypes(String catalog, String schemaPattern, String typeNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SUPERTYPE_CAT", "SUPERTYPE_SCHEM",
				"SUPERTYPE_NAME"), new ArrayList<>());
	}
	@Override
	public ResultSet getSuperTables(String catalog, String schemaPattern, String tableNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "SUPERTABLE_NAME"), new ArrayList<>());
	}
	@Override
	public ResultSet getAttributes(String catalog, String schemaPattern, String typeNamePattern,
			String attributeNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "ATTR_NAME", "DATA_TYPE", "ATTR_TYPE_NAME",
				"ATTR_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE", "REMARKS", "ATTR_DEF",
				"SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION",
				"IS_NULLABLE", "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE"),
				new ArrayList<>());
	}
	@Override
	public boolean supportsResultSetHoldability(int holdability) throws SQLException {
		return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT;
	}
	@Override
	public int getResultSetHoldability() throws SQLException {
		return ResultSet.HOLD_CURSORS_OVER_COMMIT;
	}
	@Override
	public int getDatabaseMajorVersion() throws SQLException {
		return 0;
	}
	@Override
	public int getDatabaseMinorVersion() throws SQLException {
		return 0;
	}
	@Override
	public int getJDBCMajorVersion() throws SQLException {
		return 0;
	}
	@Override
	public int getJDBCMinorVersion() throws SQLException {
		return 0;
	}
	@Override
	public int getSQLStateType() throws SQLException {
		return DatabaseMetaData.sqlStateSQL;
	}
	@Override
	public boolean locatorsUpdateCopy() throws SQLException {
		return false;
	}
	@Override
	public boolean supportsStatementPooling() throws SQLException {
		return false;
	}
	@Override
	public RowIdLifetime getRowIdLifetime() throws SQLException {
		return RowIdLifetime.ROWID_UNSUPPORTED;
	}
	// getSchemas(catalog, schemaPattern) implemented above
	@Override
	public boolean supportsStoredFunctionsUsingCallSyntax() throws SQLException {
		return true;
	}
	@Override
	public boolean autoCommitFailureClosesAllResultSets() throws SQLException {
		return false;
	}
	@Override
	public ResultSet getClientInfoProperties() throws SQLException {
		return metadataResultSet(List.of(
				"NAME", "MAX_LEN", "DEFAULT_VALUE", "DESCRIPTION"), new ArrayList<>());
	}
	@Override
	public ResultSet getFunctions(String catalog, String schemaPattern, String functionNamePattern)
			throws SQLException {
		return metadataResultSet(List.of(
				"FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "REMARKS", "FUNCTION_TYPE",
				"SPECIFIC_NAME"), new ArrayList<>());
	}
	@Override
	public ResultSet getFunctionColumns(String catalog, String schemaPattern, String functionNamePattern,
			String columnNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "COLUMN_NAME", "COLUMN_TYPE",
				"DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE",
				"REMARKS", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME"),
				new ArrayList<>());
	}
	@Override
	public ResultSet getPseudoColumns(String catalog, String schemaPattern, String tableNamePattern,
			String columnNamePattern) throws SQLException {
		return metadataResultSet(List.of(
				"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE", "COLUMN_SIZE",
				"DECIMAL_DIGITS", "NUM_PREC_RADIX", "COLUMN_USAGE", "REMARKS", "CHAR_OCTET_LENGTH",
				"IS_NULLABLE"), new ArrayList<>());
	}

    // ─── Typed metadata result sets (M30) ───────────────────────────────

    /**
     * Builds an in-memory DatabaseMetaData result set with JDBC-correct per-column SQL types.
     * The JDBC spec assigns specific types to metadata columns (DATA_TYPE, COLUMN_SIZE, NULLABLE,
     * ORDINAL_POSITION, KEY_SEQ, the *_RULE and boolean flag columns, ...). Reporting them all as
     * VARCHAR is non-compliant for tools that introspect via getColumnType(); values stay strings,
     * only the declared type changes. Unknown column names default to VARCHAR.
     */
    private static SalesforceResultSet metadataResultSet(List<String> columns, List<Map<String, String>> rows) {
        int[] types = new int[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            types[i] = METADATA_COLUMN_TYPES.getOrDefault(columns.get(i), Types.VARCHAR);
        }
        return new SalesforceResultSet(columns, rows, types);
    }

    /** JDBC SQL type per well-known DatabaseMetaData column name (default VARCHAR). */
    private static final Map<String, Integer> METADATA_COLUMN_TYPES = buildMetadataColumnTypes();

    private static Map<String, Integer> buildMetadataColumnTypes() {
        Map<String, Integer> m = new HashMap<>();
        for (String c : new String[]{
                "DATA_TYPE", "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "NUM_PREC_RADIX",
                "NULLABLE", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH",
                "ORDINAL_POSITION", "PRECISION", "CARDINALITY", "PAGES"}) {
            m.put(c, Types.INTEGER);
        }
        for (String c : new String[]{
                "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "DEFERRABILITY", "SOURCE_DATA_TYPE",
                "SEARCHABLE", "MINIMUM_SCALE", "MAXIMUM_SCALE", "TYPE"}) {
            m.put(c, Types.SMALLINT);
        }
        for (String c : new String[]{
                "NON_UNIQUE", "CASE_SENSITIVE", "UNSIGNED_ATTRIBUTE", "FIXED_PREC_SCALE",
                "AUTO_INCREMENT"}) {
            m.put(c, Types.BOOLEAN);
        }
        return m;
    }
}
