package com.varelma.salesforce.jdbc;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * ResultSet backed by rows parsed from a Salesforce REST API query response.
 * Each row is a Map&lt;String, String&gt; (column name → value).
 * Cursor starts before the first row; call next() to advance.
 *
 * <h3>Streaming Support</h3>
 * Supports two modes for handling multi-page result sets:
 * <ul>
 *   <li><b>Buffered mode</b> (default): All fetched pages are kept in memory.
 *       Supports scrolling (previous, absolute, etc.).</li>
 *   <li><b>Streaming mode</b> ({@code streaming=true} connection property):
 *       Previously consumed pages are discarded when the next page is fetched,
 *       keeping memory usage proportional to one page (~2000 rows) regardless
 *       of total result size. Forward-only in streaming mode.</li>
 * </ul>
 *
 * <h3>Fetch Size</h3>
 * {@link #setFetchSize(int)} controls the Salesforce {@code batchSize} header
 * (range: 200–2000, default: 2000). Smaller values reduce per-page memory
 * but increase HTTP round-trips.
 */
public class SalesforceResultSet implements ResultSet {

    private final List<String> columnNames;
    /** Lazily built case-insensitive label → 1-based index map; populated on first findColumn call. */
    private Map<String, Integer> columnIndexByLabel;
    private List<Map<String, String>> rows;
    private int cursor = -1; // before first row
    // volatile: close() is legal from another thread (the Statement/Connection close cascade
    // runs on pool maintenance threads), and the reading thread's checkClosed()/next() must
    // observe it. close() writes nothing but these volatiles, so no lock is needed and the
    // single-threaded read path stays lock-free.
    private volatile boolean closed = false;
    private boolean wasNull = false;

    // Lazy loading fields
    // volatile: nulled by a cross-thread close() so an in-flight next() stops paginating
    // promptly instead of issuing further HTTP page fetches for a closed ResultSet. Readers
    // must copy it to a local before use (it can change between the null-check and the use).
    private volatile String nextRecordsUrl;
    private SalesforceConnection connection;

    // Statement reference
    private Statement owningStatement;

    // Streaming mode fields
    private boolean streamingMode = false;
    private int discardedRowCount = 0; // total rows discarded from earlier pages
    private int fetchSize = 2000;      // Salesforce batchSize (200–2000)

    // Total record count from Salesforce (set from "totalSize" in first page)
    private int totalSize = -1;

    // Tracks how many rows have been consumed so far (for streaming progress)
    private long rowsConsumed = 0;

    // Optional type information from Describe API
    private List<SalesforceResultSetMetaData.ColumnTypeInfo> typeInfos;

    // Optional per-column java.sql.Types for synthetic result sets (e.g. DatabaseMetaData
    // result sets), so getMetaData().getColumnType() is JDBC-compliant. Values remain strings.
    private int[] sqlTypes;

    /**
     * Constructs an empty ResultSet (used when no data is available).
     * <p>
     * Typically used when a query returns no results.
     * </p>
     */
    public SalesforceResultSet() {
        this.columnNames = new ArrayList<>();
        this.rows = new ArrayList<>();
    }

    /**
     * Constructs a ResultSet with all data loaded from a Salesforce query response.
     * <p>
     * The cursor starts before the first row. Call {@link #next()} to advance
     * through the result set.
     * </p>
     *
     * @param columnNames list of column names (keys used in each row map)
     * @param rows list of data rows, each row is a map of column name to string value
     */
    public SalesforceResultSet(List<String> columnNames, List<Map<String, String>> rows) {
        this.columnNames = columnNames;
        this.rows = new ArrayList<>(rows);
    }

    /**
     * Constructs an in-memory ResultSet with explicit per-column {@link java.sql.Types} codes.
     * Used for DatabaseMetaData result sets, whose JDBC-defined columns (e.g. DATA_TYPE,
     * NULLABLE, ORDINAL_POSITION) must report numeric SQL types rather than VARCHAR. Values are
     * still stored and returned as strings; only the declared type changes.
     *
     * @param sqlTypes one {@link java.sql.Types} code per column (parallel to {@code columnNames})
     */
    public SalesforceResultSet(List<String> columnNames, List<Map<String, String>> rows, int[] sqlTypes) {
        this.columnNames = columnNames;
        this.rows = new ArrayList<>(rows);
        this.sqlTypes = sqlTypes;
    }

    /**
     * Constructs a ResultSet with lazy/paginated loading support.
     * <p>
     * Only the first page of results is loaded immediately. Subsequent pages
     * are fetched on demand when {@link #next()} reaches the end of the current rows.
     * This allows handling large result sets without loading all data into memory at once.
     * </p>
     * <p>
     * Pagination behavior depends on the connection's streaming mode setting:
     * <ul>
     *   <li>In buffered mode (default): all fetched pages remain in memory, supporting
     *       scrolling and re-reading of previous rows.</li>
     *   <li>In streaming mode: previously consumed pages are discarded when the next page
     *       is fetched, keeping memory usage constant.</li>
     * </ul>
     * </p>
     *
     * @param columnNames list of column names
     * @param firstPageRows the first page of data rows
     * @param nextRecordsUrl the Salesforce next_records_url for fetching subsequent pages
     * @param connection the parent SalesforceConnection used for fetching additional pages
     */
    public SalesforceResultSet(List<String> columnNames, List<Map<String, String>> firstPageRows,
                               String nextRecordsUrl, SalesforceConnection connection) {
        this.columnNames = columnNames;
        this.rows = new ArrayList<>(firstPageRows);
        this.nextRecordsUrl = nextRecordsUrl;
        this.connection = connection;
    }

    /**
     * Sets type information for columns, enabling accurate type reporting in
     * {@link #getMetaData()}. Called by SalesforceStatement when Describe data is available.
     */
    public void setTypeInfos(List<SalesforceResultSetMetaData.ColumnTypeInfo> typeInfos) {
        this.typeInfos = typeInfos;
    }

    /**
     * Sets a reference to the Statement that created this ResultSet.
     */
    public void setStatement(Statement stmt) {
        this.owningStatement = stmt;
    }

    /**
     * Enables streaming mode: previously consumed pages are discarded when the
     * next page is fetched, keeping memory usage constant regardless of total
     * result size. Forward-only in streaming mode.
     */
    public void setStreamingMode(boolean streaming) {
        this.streamingMode = streaming;
    }

    /** Returns whether streaming mode is enabled. */
    public boolean isStreamingMode() {
        return streamingMode;
    }

    /**
     * Sets the total record count (from the Salesforce "totalSize" field).
     * Called by SalesforceStatement after parsing the first page response.
     */
    public void setTotalSize(int totalSize) {
        this.totalSize = totalSize;
    }

    /**
     * Returns the total number of records matching the query, as reported by
     * Salesforce in the first page response. Returns -1 if unknown.
     */
    public int getTotalSize() {
        return totalSize;
    }

    /**
     * Returns the total number of rows consumed so far (including discarded pages).
     * Useful for progress tracking in streaming mode.
     */
    public long getRowsConsumed() {
        return rowsConsumed;
    }

    /**
     * Returns true if there are more pages to fetch from Salesforce.
     */
    public boolean hasMorePages() {
        return nextRecordsUrl != null;
    }

    // ─── Core navigation & lifecycle ──────────────────────────────────

    @Override public boolean next() throws SQLException {
        checkClosed();
        if (cursor < rows.size() - 1) {
            cursor++;
            rowsConsumed++;
            return true;
        }
        // Try to fetch next page if available (lazy loading / streaming)
        if (nextRecordsUrl != null) {
            fetchNextPage();
            if (cursor < rows.size() - 1) {
                cursor++;
                rowsConsumed++;
                return true;
            }
        }
        return false;
    }

    /**
     * Fetches the next page of results from Salesforce using the nextRecordsUrl.
     * <p>
     * In <b>buffered mode</b> (default): appends new rows to the existing list.
     * <br>
     * In <b>streaming mode</b>: discards all previously consumed rows before
     * appending the new page, keeping memory usage proportional to one page.
     */
    private void fetchNextPage() throws SQLException {
        // Copy to a local: a cross-thread close() nulls the volatile field at any moment.
        String pageUrl = nextRecordsUrl;
        if (pageUrl == null || connection == null) return;

        try {
            String url = connection.getInstanceUrl() + pageUrl;

            // Use configured fetchSize for the batchSize header
            int batchSize = Math.max(200, Math.min(fetchSize, 2000));
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .header("Sforce-Query-Options", "batchSize=" + batchSize)
                    .GET();

            SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

            if (result.statusCode() != 200) {
                nextRecordsUrl = null;
                throw new SQLException("Failed to fetch next page (HTTP " + result.statusCode() + "): "
                        + result.body());
            }

            String json = result.body();

            // Parse records from this page
            List<Map<String, String>> newRows = SalesforceStatement.parseRecords(json, columnNames);

            if (streamingMode) {
                // Streaming mode: discard consumed rows to free memory
                discardedRowCount += rows.size();
                rows = new ArrayList<>(newRows);
                cursor = -1; // reset cursor to before first row of new page
            } else {
                // Buffered mode: append to existing rows
                rows.addAll(newRows);
            }

            // Check for more pages. Store first, then re-check closed: close() writes
            // closed=true before nulling the URL, and both fields are volatile, so in every
            // interleaving a closed ResultSet ends with a null URL (a check-then-store here
            // could instead resurrect the URL after close() and leave pagination stuck on the
            // same page forever). Whichever thread nulls last, the drain loop terminates.
            nextRecordsUrl = SalesforceStatement.extractJsonValue(json, "nextRecordsUrl");
            if (closed) {
                nextRecordsUrl = null;
            }

        } catch (SQLException e) {
            nextRecordsUrl = null; // stop trying on error
            throw e;
        }
    }

    @Override public void close() throws SQLException {
        closed = true;
        // Stop an in-flight next() from paginating further on behalf of a closed ResultSet.
        nextRecordsUrl = null;
    }
    @Override public boolean isClosed() throws SQLException { return closed; }

    @Override public boolean wasNull() throws SQLException {
        checkClosed();
        return wasNull;
    }

    // ─── Column lookup helpers ────────────────────────────────────────

    private String getRawValue(int columnIndex) throws SQLException {
        checkClosed();
        if (cursor < 0 || cursor >= rows.size()) {
            throw new SQLException("Cursor not on a valid row");
        }
        if (columnIndex < 1 || columnIndex > columnNames.size()) {
            throw new SQLException("Invalid column index: " + columnIndex);
        }
        String colName = columnNames.get(columnIndex - 1);
        String val = rows.get(cursor).get(colName);
        wasNull = (val == null);
        return val;
    }

    private String getRawValue(String columnLabel) throws SQLException {
        // Resolve via findColumn so label lookup is case-insensitive (per the JDBC spec) and
        // an unknown label throws 'Column not found' rather than silently returning null.
        // Salesforce preserves field casing, so a direct case-sensitive map.get() previously
        // failed for labels that differed only in case from the JSON field name.
        return getRawValue(findColumn(columnLabel));
    }

    private void checkClosed() throws SQLException {
        if (closed) throw new SQLException("ResultSet is closed");
    }

    private void checkNotStreaming(String operation) throws SQLException {
        if (streamingMode) {
            throw new SQLException(operation + " is not supported in streaming (forward-only) mode");
        }
    }

    /**
     * Drains any remaining pages into the (buffered) row list so scrolling operations
     * (last, afterLast, negative absolute, forward relative/absolute past the loaded window)
     * see the complete result set. Callers must guard against streaming mode first.
     */
    private void drainAllPages() throws SQLException {
        // The closed check stops the drain promptly when another thread closes this ResultSet
        // mid-drain (the close cascade is legal from pool maintenance threads).
        while (!closed && nextRecordsUrl != null) {
            fetchNextPage();
        }
        checkClosed();
    }

    // ─── Numeric / boolean conversion helpers ─────────────────────────
    // JDBC requires conversion failures to surface as SQLException (not the unchecked
    // NumberFormatException the java.lang parsers throw), and out-of-range values must
    // error rather than silently saturate. These helpers centralise that behaviour so
    // the index and label getter variants stay consistent.

    private boolean parseBooleanValue(String v) {
        if (v == null) return false;
        String t = v.trim();
        if ("1".equals(t)) return true;
        if ("0".equals(t)) return false;
        return Boolean.parseBoolean(t);
    }

    private byte parseByteValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Byte.parseByte(v.trim());
        } catch (NumberFormatException e) {
            double d = parseDoubleValue(v);
            if (d < Byte.MIN_VALUE || d > Byte.MAX_VALUE) {
                throw new SQLException("Numeric value out of range for byte: " + v);
            }
            return (byte) d;
        }
    }

    private short parseShortValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Short.parseShort(v.trim());
        } catch (NumberFormatException e) {
            double d = parseDoubleValue(v);
            if (d < Short.MIN_VALUE || d > Short.MAX_VALUE) {
                throw new SQLException("Numeric value out of range for short: " + v);
            }
            return (short) d;
        }
    }

    private int parseIntValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            double d = parseDoubleValue(v);
            if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new SQLException("Numeric value out of range for int: " + v);
            }
            return (int) d;
        }
    }

    private long parseLongValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            double d = parseDoubleValue(v);
            if (d < Long.MIN_VALUE || d > Long.MAX_VALUE) {
                throw new SQLException("Numeric value out of range for long: " + v);
            }
            return (long) d;
        }
    }

    private float parseFloatValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            throw new SQLException("Cannot convert value '" + v + "' to float", e);
        }
    }

    private double parseDoubleValue(String v) throws SQLException {
        if (v == null) return 0;
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            throw new SQLException("Cannot convert value '" + v + "' to double", e);
        }
    }

    private BigDecimal parseBigDecimalValue(String v) throws SQLException {
        if (v == null) return null;
        try {
            return new BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            throw new SQLException("Cannot convert value '" + v + "' to BigDecimal", e);
        }
    }

    // ─── Getters by column index ──────────────────────────────────────

    @Override public String getString(int columnIndex) throws SQLException {
        return getRawValue(columnIndex);
    }

    @Override public boolean getBoolean(int columnIndex) throws SQLException {
        return parseBooleanValue(getRawValue(columnIndex));
    }

    @Override public byte getByte(int columnIndex) throws SQLException {
        return parseByteValue(getRawValue(columnIndex));
    }

    @Override public short getShort(int columnIndex) throws SQLException {
        return parseShortValue(getRawValue(columnIndex));
    }

    @Override public int getInt(int columnIndex) throws SQLException {
        return parseIntValue(getRawValue(columnIndex));
    }

    @Override public long getLong(int columnIndex) throws SQLException {
        return parseLongValue(getRawValue(columnIndex));
    }

    @Override public float getFloat(int columnIndex) throws SQLException {
        return parseFloatValue(getRawValue(columnIndex));
    }

    @Override public double getDouble(int columnIndex) throws SQLException {
        return parseDoubleValue(getRawValue(columnIndex));
    }

    @Override public BigDecimal getBigDecimal(int columnIndex, int scale) throws SQLException {
        String v = getRawValue(columnIndex);
        // The deprecated scaled getter must ROUND to the requested scale; setScale(int) alone
        // throws ArithmeticException when the value has more fractional digits than `scale`.
        return v == null ? null : parseBigDecimalValue(v).setScale(scale, RoundingMode.HALF_UP);
    }

    @Override public BigDecimal getBigDecimal(int columnIndex) throws SQLException {
        return parseBigDecimalValue(getRawValue(columnIndex));
    }

    @Override public byte[] getBytes(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : v.getBytes(StandardCharsets.UTF_8);
    }

    @Override public Date getDate(int columnIndex) throws SQLException {
        return parseSqlDate(getRawValue(columnIndex));
    }

    @Override public Date getDate(int columnIndex, Calendar cal) throws SQLException {
        return parseSqlDate(getRawValue(columnIndex), cal);
    }

    @Override public Time getTime(int columnIndex) throws SQLException {
        return parseSqlTime(getRawValue(columnIndex));
    }

    @Override public Time getTime(int columnIndex, Calendar cal) throws SQLException {
        return parseSqlTime(getRawValue(columnIndex), cal);
    }

    @Override public Timestamp getTimestamp(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : parseIso8601Timestamp(v);
    }

    @Override public Timestamp getTimestamp(int columnIndex, Calendar cal) throws SQLException {
        return parseIso8601Timestamp(getRawValue(columnIndex), cal);
    }

    @Override public Object getObject(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        if (v == null) return null;
        // When Describe-derived type info is present, return the Java type declared by
        // getMetaData().getColumnClassName() (JDBC contract). Synthetic result sets built via
        // the sqlTypes[] constructor leave typeInfos null, so they keep String values by design.
        if (typeInfos != null && columnIndex >= 1 && columnIndex <= typeInfos.size()) {
            switch (typeInfos.get(columnIndex - 1).sqlType()) {
                case Types.TINYINT:  return getByte(columnIndex);
                case Types.SMALLINT: return getShort(columnIndex);
                case Types.INTEGER:  return getInt(columnIndex);
                case Types.BIGINT:   return getLong(columnIndex);
                case Types.REAL:     return getFloat(columnIndex);
                case Types.FLOAT:
                case Types.DOUBLE:   return getDouble(columnIndex);
                case Types.DECIMAL:
                case Types.NUMERIC:  return getBigDecimal(columnIndex);
                case Types.BOOLEAN:
                case Types.BIT:      return getBoolean(columnIndex);
                case Types.DATE:     return getDate(columnIndex);
                case Types.TIMESTAMP: return getTimestamp(columnIndex);
                case Types.TIME:     return getTime(columnIndex);
                default:             return v;
            }
        }
        return v;
    }

    @Override public Object getObject(int columnIndex, Map<String, Class<?>> map) throws SQLException {
        return getObject(columnIndex);
    }

    @Override public <T> T getObject(int columnIndex, Class<T> type) throws SQLException {
        if (type == null) throw new SQLException("Target type must not be null");
        if (getRawValue(columnIndex) == null) return null;
        Object result;
        if (type == String.class)                  result = getString(columnIndex);
        else if (type == Integer.class)            result = getInt(columnIndex);
        else if (type == Long.class)               result = getLong(columnIndex);
        else if (type == Short.class)              result = getShort(columnIndex);
        else if (type == Byte.class)               result = getByte(columnIndex);
        else if (type == Double.class)             result = getDouble(columnIndex);
        else if (type == Float.class)              result = getFloat(columnIndex);
        else if (type == Boolean.class)            result = getBoolean(columnIndex);
        else if (type == BigDecimal.class)         result = getBigDecimal(columnIndex);
        else if (type == byte[].class)             result = getBytes(columnIndex);
        else if (type == java.sql.Timestamp.class) result = getTimestamp(columnIndex);
        else if (type == java.sql.Date.class)      result = getDate(columnIndex);
        else if (type == java.sql.Time.class)      result = getTime(columnIndex);
        else if (type == LocalDate.class)          { Date d = getDate(columnIndex); result = d == null ? null : d.toLocalDate(); }
        else if (type == LocalDateTime.class)      { Timestamp t = getTimestamp(columnIndex); result = t == null ? null : t.toLocalDateTime(); }
        else if (type == LocalTime.class)          { Time t = getTime(columnIndex); result = t == null ? null : t.toLocalTime(); }
        else if (type == Object.class)             result = getObject(columnIndex);
        else throw new SQLException("Unsupported getObject conversion to " + type.getName());
        return type.cast(result);
    }

    @Override public InputStream getAsciiStream(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8));
    }
    @Override public InputStream getUnicodeStream(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8));
    }
    @Override public InputStream getBinaryStream(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8));
    }
    @Override public Reader getCharacterStream(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : new StringReader(v);
    }
    @Override public Reader getNCharacterStream(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        return v == null ? null : new StringReader(v);
    }
    @Override public Ref getRef(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getRef"); }
    @Override public Blob getBlob(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getBlob"); }
    @Override public Clob getClob(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getClob"); }
    @Override public Array getArray(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getArray"); }
    @Override public URL getURL(int columnIndex) throws SQLException {
        String v = getRawValue(columnIndex);
        if (v == null) return null;
        try {
            return new URL(v);
        } catch (MalformedURLException e) {
            throw new SQLException("Cannot convert value '" + v + "' to URL", e);
        }
    }
    @Override public RowId getRowId(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getRowId"); }
    @Override public NClob getNClob(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getNClob"); }
    @Override public SQLXML getSQLXML(int columnIndex) throws SQLException { getRawValue(columnIndex); throw new SQLFeatureNotSupportedException("getSQLXML"); }
    @Override public String getNString(int columnIndex) throws SQLException { return getString(columnIndex); }

    // ─── Getters by column label ──────────────────────────────────────

    @Override public String getString(String columnLabel) throws SQLException {
        return getRawValue(columnLabel);
    }

    @Override public boolean getBoolean(String columnLabel) throws SQLException {
        return parseBooleanValue(getRawValue(columnLabel));
    }

    @Override public byte getByte(String columnLabel) throws SQLException {
        return parseByteValue(getRawValue(columnLabel));
    }

    @Override public short getShort(String columnLabel) throws SQLException {
        return parseShortValue(getRawValue(columnLabel));
    }

    @Override public int getInt(String columnLabel) throws SQLException {
        return parseIntValue(getRawValue(columnLabel));
    }

    @Override public long getLong(String columnLabel) throws SQLException {
        return parseLongValue(getRawValue(columnLabel));
    }

    @Override public float getFloat(String columnLabel) throws SQLException {
        return parseFloatValue(getRawValue(columnLabel));
    }

    @Override public double getDouble(String columnLabel) throws SQLException {
        return parseDoubleValue(getRawValue(columnLabel));
    }

    @Override public BigDecimal getBigDecimal(String columnLabel, int scale) throws SQLException {
        String v = getRawValue(columnLabel);
        return v == null ? null : parseBigDecimalValue(v).setScale(scale, RoundingMode.HALF_UP);
    }

    @Override public BigDecimal getBigDecimal(String columnLabel) throws SQLException {
        return parseBigDecimalValue(getRawValue(columnLabel));
    }

    @Override public byte[] getBytes(String columnLabel) throws SQLException {
        String v = getRawValue(columnLabel);
        return v == null ? null : v.getBytes(StandardCharsets.UTF_8);
    }

    @Override public Date getDate(String columnLabel) throws SQLException {
        return parseSqlDate(getRawValue(columnLabel));
    }

    @Override public Date getDate(String columnLabel, Calendar cal) throws SQLException {
        return parseSqlDate(getRawValue(columnLabel), cal);
    }

    @Override public Time getTime(String columnLabel) throws SQLException {
        return parseSqlTime(getRawValue(columnLabel));
    }

    @Override public Time getTime(String columnLabel, Calendar cal) throws SQLException {
        return parseSqlTime(getRawValue(columnLabel), cal);
    }

    @Override public Timestamp getTimestamp(String columnLabel) throws SQLException {
        String v = getRawValue(columnLabel);
        return v == null ? null : parseIso8601Timestamp(v);
    }

    @Override public Timestamp getTimestamp(String columnLabel, Calendar cal) throws SQLException {
        return parseIso8601Timestamp(getRawValue(columnLabel), cal);
    }

    @Override public Object getObject(String columnLabel) throws SQLException {
        return getObject(findColumn(columnLabel));
    }

    @Override public Object getObject(String columnLabel, Map<String, Class<?>> map) throws SQLException {
        return getObject(findColumn(columnLabel));
    }

    @Override public <T> T getObject(String columnLabel, Class<T> type) throws SQLException {
        return getObject(findColumn(columnLabel), type);
    }

    @Override public InputStream getAsciiStream(String columnLabel) throws SQLException { return getAsciiStream(findColumn(columnLabel)); }
    @Override public InputStream getUnicodeStream(String columnLabel) throws SQLException { return getUnicodeStream(findColumn(columnLabel)); }
    @Override public InputStream getBinaryStream(String columnLabel) throws SQLException { return getBinaryStream(findColumn(columnLabel)); }
    @Override public Reader getCharacterStream(String columnLabel) throws SQLException { return getCharacterStream(findColumn(columnLabel)); }
    @Override public Reader getNCharacterStream(String columnLabel) throws SQLException { return getNCharacterStream(findColumn(columnLabel)); }
    @Override public Ref getRef(String columnLabel) throws SQLException { return getRef(findColumn(columnLabel)); }
    @Override public Blob getBlob(String columnLabel) throws SQLException { return getBlob(findColumn(columnLabel)); }
    @Override public Clob getClob(String columnLabel) throws SQLException { return getClob(findColumn(columnLabel)); }
    @Override public Array getArray(String columnLabel) throws SQLException { return getArray(findColumn(columnLabel)); }
    @Override public URL getURL(String columnLabel) throws SQLException { return getURL(findColumn(columnLabel)); }
    @Override public RowId getRowId(String columnLabel) throws SQLException { return getRowId(findColumn(columnLabel)); }
    @Override public NClob getNClob(String columnLabel) throws SQLException { return getNClob(findColumn(columnLabel)); }
    @Override public SQLXML getSQLXML(String columnLabel) throws SQLException { return getSQLXML(findColumn(columnLabel)); }
    @Override public String getNString(String columnLabel) throws SQLException { return getString(columnLabel); }

    // ─── Cursor positioning ───────────────────────────────────────────

    @Override public boolean isBeforeFirst() throws SQLException { return cursor == -1 && !rows.isEmpty(); }
    // isAfterLast/isLast must account for pages not yet fetched: while nextRecordsUrl != null the
    // loaded window is not the true end of the result set. In streaming mode discardedRowCount>0
    // means we are not really on the first row even though cursor==0 within the current page.
    @Override public boolean isAfterLast() throws SQLException {
        return cursor >= rows.size() && nextRecordsUrl == null && !rows.isEmpty();
    }
    @Override public boolean isFirst() throws SQLException {
        return cursor == 0 && discardedRowCount == 0 && !rows.isEmpty();
    }
    @Override public boolean isLast() throws SQLException {
        return cursor == rows.size() - 1 && nextRecordsUrl == null && !rows.isEmpty();
    }
    @Override public void beforeFirst() throws SQLException {
        checkNotStreaming("beforeFirst");
        cursor = -1;
    }
    @Override public void afterLast() throws SQLException {
        checkNotStreaming("afterLast");
        drainAllPages();
        cursor = rows.size();
    }
    @Override public boolean first() throws SQLException {
        checkNotStreaming("first");
        if (rows.isEmpty()) return false;
        cursor = 0;
        return true;
    }
    @Override public boolean last() throws SQLException {
        checkNotStreaming("last");
        drainAllPages();
        if (rows.isEmpty()) return false;
        cursor = rows.size() - 1;
        return true;
    }
    @Override public boolean absolute(int row) throws SQLException {
        checkNotStreaming("absolute");
        if (row == 0) { cursor = -1; return false; }
        if (row < 0) {
            drainAllPages();              // negative index counts back from the true last row
            cursor = rows.size() + row;
        } else {
            cursor = row - 1;
            if (cursor >= rows.size() && nextRecordsUrl != null) {
                drainAllPages();          // requested row may live in a not-yet-fetched page
            }
        }
        // Clamp out-of-range positions to before-first / after-last (JDBC contract).
        if (cursor < 0) cursor = -1;
        if (cursor > rows.size()) cursor = rows.size();
        return cursor >= 0 && cursor < rows.size();
    }
    @Override public boolean relative(int rowOffset) throws SQLException {
        checkNotStreaming("relative");
        cursor += rowOffset;
        if (cursor >= rows.size() && nextRecordsUrl != null) {
            drainAllPages();              // moving forward past the loaded window: fetch the rest
        }
        // Clamp out-of-range positions to before-first / after-last (JDBC contract).
        if (cursor < 0) cursor = -1;
        if (cursor > rows.size()) cursor = rows.size();
        return cursor >= 0 && cursor < rows.size();
    }
    @Override public boolean previous() throws SQLException {
        checkNotStreaming("previous");
        if (cursor > 0) { cursor--; return true; }
        cursor = -1;
        return false;
    }
    @Override public int getRow() throws SQLException {
        return (cursor >= 0 && cursor < rows.size()) ? discardedRowCount + cursor + 1 : 0;
    }

    // ─── ResultSet properties ─────────────────────────────────────────

    @Override public int findColumn(String columnLabel) throws SQLException {
        if (columnIndexByLabel == null) {
            // Build once, reuse across subsequent calls — saves the O(n) scan per lookup.
            Map<String, Integer> idx = new java.util.HashMap<>(columnNames.size() * 2);
            for (int i = 0; i < columnNames.size(); i++) {
                // Locale.ROOT so the case fold is stable across JVM locales (e.g. Turkish "Id").
                idx.putIfAbsent(columnNames.get(i).toLowerCase(java.util.Locale.ROOT), i + 1);
            }
            columnIndexByLabel = idx;
        }
        Integer v = columnIndexByLabel.get(columnLabel.toLowerCase(java.util.Locale.ROOT));
        if (v == null) throw new SQLException("Column not found: " + columnLabel);
        return v;
    }

    @Override public int getType() throws SQLException {
        return streamingMode ? ResultSet.TYPE_FORWARD_ONLY : ResultSet.TYPE_SCROLL_INSENSITIVE;
    }
    @Override public int getConcurrency() throws SQLException { return ResultSet.CONCUR_READ_ONLY; }
    @Override public int getHoldability() throws SQLException { return ResultSet.HOLD_CURSORS_OVER_COMMIT; }
    @Override public String getCursorName() throws SQLException { return null; }

    @Override public ResultSetMetaData getMetaData() throws SQLException {
        if (typeInfos != null && !typeInfos.isEmpty()) {
            return SalesforceResultSetMetaData.withTypeInfo(typeInfos);
        }
        if (sqlTypes != null) {
            return new SalesforceResultSetMetaData(columnNames, sqlTypes);
        }
        return new SalesforceResultSetMetaData(columnNames);
    }

    @Override public Statement getStatement() throws SQLException { return owningStatement; }
    @Override public SQLWarning getWarnings() throws SQLException { return null; }
    @Override public void clearWarnings() throws SQLException { }
    @Override public void setFetchDirection(int direction) throws SQLException { }
    @Override public int getFetchDirection() throws SQLException { return ResultSet.FETCH_FORWARD; }
    @Override public void setFetchSize(int rows) throws SQLException {
        if (rows > 0) {
            this.fetchSize = Math.max(200, Math.min(rows, 2000));
        }
    }
    @Override public int getFetchSize() throws SQLException { return fetchSize; }

    // ─── Update methods (all no-op for read-only driver) ──────────────

    @Override public boolean rowUpdated() throws SQLException { return false; }
    @Override public boolean rowInserted() throws SQLException { return false; }
    @Override public boolean rowDeleted() throws SQLException { return false; }
    @Override public void insertRow() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateRow() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void deleteRow() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void refreshRow() throws SQLException { }
    @Override public void cancelRowUpdates() throws SQLException { }
    @Override public void moveToInsertRow() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void moveToCurrentRow() throws SQLException { }

    @Override public void updateNull(int columnIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNull(String columnLabel) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBoolean(int columnIndex, boolean x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBoolean(String columnLabel, boolean x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateByte(int columnIndex, byte x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateByte(String columnLabel, byte x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateShort(int columnIndex, short x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateShort(String columnLabel, short x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateInt(int columnIndex, int x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateInt(String columnLabel, int x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateLong(int columnIndex, long x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateLong(String columnLabel, long x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateFloat(int columnIndex, float x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateFloat(String columnLabel, float x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateDouble(int columnIndex, double x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateDouble(String columnLabel, double x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBigDecimal(int columnIndex, BigDecimal x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBigDecimal(String columnLabel, BigDecimal x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateString(int columnIndex, String x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateString(String columnLabel, String x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBytes(int columnIndex, byte[] x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBytes(String columnLabel, byte[] x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateDate(int columnIndex, Date x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateDate(String columnLabel, Date x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateTime(int columnIndex, Time x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateTime(String columnLabel, Time x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateTimestamp(int columnIndex, Timestamp x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateTimestamp(String columnLabel, Timestamp x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateObject(int columnIndex, Object x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateObject(String columnLabel, Object x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateObject(int columnIndex, Object x, int scaleOrLength) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateObject(String columnLabel, Object x, int scaleOrLength) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateAsciiStream(int c, InputStream x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateAsciiStream(String c, InputStream x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateAsciiStream(int c, InputStream x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateAsciiStream(String c, InputStream x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateAsciiStream(int c, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateAsciiStream(String c, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateBinaryStream(int c, InputStream x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBinaryStream(String c, InputStream x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBinaryStream(int c, InputStream x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBinaryStream(String c, InputStream x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBinaryStream(int c, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBinaryStream(String c, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateCharacterStream(int c, Reader x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateCharacterStream(String c, Reader x, int l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateCharacterStream(int c, Reader x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateCharacterStream(String c, Reader x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateCharacterStream(int c, Reader x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateCharacterStream(String c, Reader x) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateNCharacterStream(int c, Reader x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNCharacterStream(String c, Reader x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNCharacterStream(int c, Reader x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNCharacterStream(String c, Reader x, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateNString(int c, String x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNString(String c, String x) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateRef(int c, Ref x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateRef(String c, Ref x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateRowId(int c, RowId x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateRowId(String c, RowId x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateSQLXML(int c, SQLXML x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateSQLXML(String c, SQLXML x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateArray(int c, Array x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateArray(String c, Array x) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateBlob(int c, Blob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBlob(String c, Blob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBlob(int c, InputStream s, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBlob(String c, InputStream s, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBlob(int c, InputStream s) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateBlob(String c, InputStream s) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateClob(int c, Clob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateClob(String c, Clob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateClob(int c, Reader r, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateClob(String c, Reader r, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateClob(int c, Reader r) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateClob(String c, Reader r) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    @Override public void updateNClob(int c, NClob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNClob(String c, NClob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNClob(int c, Reader r, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNClob(String c, Reader r, long l) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNClob(int c, Reader r) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void updateNClob(String c, Reader r) throws SQLException { throw new SQLFeatureNotSupportedException(); }

    // Trailing numeric offset without a colon, e.g. "+0000" or "-0800" — the form
    // Salesforce sends. java.time's ISO parsers require "+00:00", so we insert the colon.
    private static final Pattern OFFSET_NO_COLON = Pattern.compile("([+-]\\d{2})(\\d{2})$");
    // Trailing zone designator on a time-of-day value: Z, +HH:MM, -HH:MM, +HHMM, -HHMM.
    private static final Pattern ZONE_SUFFIX = Pattern.compile("(Z|[+-]\\d{2}:?\\d{2})$");

    /**
     * Parses an ISO-8601 timestamp, including the standard Salesforce wire format
     * {@code 2024-01-15T12:34:56.000+0000} whose offset has no colon. Also accepts a
     * space separator, a {@code Z} designator, and date-only values (parsed at midnight).
     * Returns {@code null} only when the input is null or unparseable.
     */
    private static Timestamp parseIso8601Timestamp(String s) throws SQLException {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;

        // Normalise: use 'T' as the date/time separator and a colon in the zone offset.
        String normalized = s.replace(' ', 'T');
        normalized = OFFSET_NO_COLON.matcher(normalized).replaceAll("$1:$2");

        // date-time with or without an explicit zone
        try {
            TemporalAccessor ta = DateTimeFormatter.ISO_DATE_TIME.parseBest(
                    normalized, OffsetDateTime::from, LocalDateTime::from);
            if (ta instanceof OffsetDateTime odt) return Timestamp.from(odt.toInstant());
            if (ta instanceof LocalDateTime ldt) return Timestamp.valueOf(ldt);
        } catch (DateTimeParseException ignore) {
            // fall through to date-only handling
        }

        // date-only value → midnight
        try {
            return Timestamp.valueOf(LocalDate.parse(normalized).atStartOfDay());
        } catch (DateTimeParseException ignore) {
            // A non-null value that parses as neither a dateTime nor a date is a conversion
            // failure — surface it as SQLException rather than a null that contradicts wasNull().
            throw new SQLException("Cannot parse timestamp value: " + s);
        }
    }

    /**
     * Calendar-aware variant: for zone-less wire values the caller's {@link Calendar} timezone
     * controls interpretation (JDBC contract). Values carrying an explicit offset are unaffected.
     */
    private static Timestamp parseIso8601Timestamp(String s, Calendar cal) throws SQLException {
        if (cal == null) return parseIso8601Timestamp(s);
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        java.time.ZoneId zone = cal.getTimeZone().toZoneId();

        String normalized = t.replace(' ', 'T');
        normalized = OFFSET_NO_COLON.matcher(normalized).replaceAll("$1:$2");
        try {
            TemporalAccessor ta = DateTimeFormatter.ISO_DATE_TIME.parseBest(
                    normalized, OffsetDateTime::from, LocalDateTime::from);
            if (ta instanceof OffsetDateTime odt) return Timestamp.from(odt.toInstant());
            if (ta instanceof LocalDateTime ldt) return Timestamp.from(ldt.atZone(zone).toInstant());
        } catch (DateTimeParseException ignore) {
            // fall through to date-only handling
        }
        try {
            return Timestamp.from(LocalDate.parse(normalized).atStartOfDay(zone).toInstant());
        } catch (DateTimeParseException ignore) {
            throw new SQLException("Cannot parse timestamp value: " + s);
        }
    }

    /**
     * Parses a Salesforce date or dateTime string into a {@link Date}, using the leading
     * {@code yyyy-MM-dd} portion. Handles both plain dates and full timestamps without the
     * {@link Date#valueOf(String)} {@code IllegalArgumentException} that the strict parser
     * threw on dateTime input.
     */
    private static Date parseSqlDate(String v) throws SQLException {
        if (v == null) return null;
        v = v.trim();
        try {
            String datePart = v.length() >= 10 ? v.substring(0, 10) : v;
            return Date.valueOf(LocalDate.parse(datePart));
        } catch (DateTimeParseException e) {
            throw new SQLException("Cannot parse date value: " + v, e);
        }
    }

    /** Calendar-aware variant: the date's midnight instant is anchored in the Calendar's timezone. */
    private static Date parseSqlDate(String v, Calendar cal) throws SQLException {
        if (cal == null) return parseSqlDate(v);
        if (v == null) return null;
        String t = v.trim();
        try {
            String datePart = t.length() >= 10 ? t.substring(0, 10) : t;
            LocalDate ld = LocalDate.parse(datePart);
            return new Date(ld.atStartOfDay(cal.getTimeZone().toZoneId()).toInstant().toEpochMilli());
        } catch (DateTimeParseException e) {
            throw new SQLException("Cannot parse date value: " + v, e);
        }
    }

    /**
     * Parses a Salesforce time or dateTime string into a {@link Time}. Accepts the
     * standard SF time wire format ({@code 12:34:56.000Z}), plain {@code HH:mm:ss},
     * fractional seconds, and dateTime values (the time-of-day is extracted). The strict
     * {@link Time#valueOf(String)} previously threw {@code NumberFormatException} on these.
     */
    private static Time parseSqlTime(String v) throws SQLException {
        if (v == null) return null;
        v = v.trim();
        try {
            String timePart;
            int tIdx = v.indexOf('T');
            if (tIdx >= 0) {
                timePart = v.substring(tIdx + 1);            // dateTime with 'T'
            } else if (v.length() >= 10 && v.charAt(4) == '-' && v.charAt(7) == '-') {
                int sp = v.indexOf(' ', 10);
                timePart = sp >= 0 ? v.substring(sp + 1) : "00:00:00"; // date or date+space+time
            } else {
                timePart = v;                                 // bare time
            }
            timePart = ZONE_SUFFIX.matcher(timePart).replaceAll(""); // drop trailing zone
            return Time.valueOf(LocalTime.parse(timePart).withNano(0));
        } catch (DateTimeParseException e) {
            throw new SQLException("Cannot parse time value: " + v, e);
        }
    }

    /**
     * Calendar-aware variant: for a zone-less time-of-day the caller's {@link Calendar} timezone
     * anchors the instant (on the epoch day). Values carrying an explicit zone keep the wire
     * time-of-day, matching the no-Calendar behaviour.
     */
    private static Time parseSqlTime(String v, Calendar cal) throws SQLException {
        if (cal == null) return parseSqlTime(v);
        if (v == null) return null;
        String s = v.trim();
        try {
            String timePart;
            int tIdx = s.indexOf('T');
            if (tIdx >= 0) {
                timePart = s.substring(tIdx + 1);
            } else if (s.length() >= 10 && s.charAt(4) == '-' && s.charAt(7) == '-') {
                int sp = s.indexOf(' ', 10);
                timePart = sp >= 0 ? s.substring(sp + 1) : "00:00:00";
            } else {
                timePart = s;
            }
            boolean hasZone = ZONE_SUFFIX.matcher(timePart).find();
            timePart = ZONE_SUFFIX.matcher(timePart).replaceAll("");
            LocalTime lt = LocalTime.parse(timePart).withNano(0);
            if (hasZone) {
                return Time.valueOf(lt); // wire value already carried a zone; keep default behaviour
            }
            long millis = lt.atDate(LocalDate.ofEpochDay(0))
                    .atZone(cal.getTimeZone().toZoneId()).toInstant().toEpochMilli();
            return new Time(millis);
        } catch (DateTimeParseException e) {
            throw new SQLException("Cannot parse time value: " + v, e);
        }
    }

    // ─── Wrapper ──────────────────────────────────────────────────────

    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Not a wrapper for " + iface.getName());
    }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this);
    }
}
