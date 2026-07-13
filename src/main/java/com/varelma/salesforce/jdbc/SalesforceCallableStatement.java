package com.varelma.salesforce.jdbc;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.*;
import com.varelma.salesforce.jdbc.JsonUtil;

/**
 * CallableStatement implementation that maps SQL CALL syntax to Salesforce
 * Apex REST endpoints.
 * <p>
 * {@code CALL procedureName(arg1, arg2)} maps to:
 * {@code POST /services/apexrest/procedureName} with a JSON body containing
 * the arguments.
 * <p>
 * OUT parameters are parsed from the JSON response body.
 */
public class SalesforceCallableStatement extends SalesforcePreparedStatement implements CallableStatement {

    private final String procedureName;
    private final Map<Integer, Object> inParams = new TreeMap<>();
    private final Map<Integer, Object> outParams = new TreeMap<>();
    /** OUT parameters keyed by their JSON field name, for the getXxx(String) accessors. */
    private final Map<String, String> outParamsByName = new LinkedHashMap<>();
    private String lastResponseBody;
    private boolean lastExecuteWasQuery;
    private boolean lastWasNull;

    public SalesforceCallableStatement(SalesforceConnection connection, String sql) throws SQLException {
        super(connection, sql);
        this.procedureName = extractProcedureName(sql);
        validateProcedureName(this.procedureName);
    }

    /**
     * Extracts the procedure name from a CALL statement or {call proc()} syntax.
     * Supports: CALL procName(...), {call procName(...)}, {?= call procName(...)}
     */
    static String extractProcedureName(String sql) {
        String s = sql.trim();
        // Strip JDBC escape syntax: { [?= ] call ... }
        if (s.startsWith("{")) {
            s = s.substring(1);
            if (s.endsWith("}")) s = s.substring(0, s.length() - 1);
            s = s.trim();
            // Handle optional ?= for function return value
            if (s.startsWith("?")) {
                s = s.substring(1).trim();
                if (s.startsWith("=")) s = s.substring(1).trim();
            }
            // Strip CALL keyword
            if (s.toUpperCase(Locale.ROOT).startsWith("CALL")) {
                s = s.substring(4).trim();
            }
        } else if (s.toUpperCase(Locale.ROOT).startsWith("CALL")) {
            s = s.substring(4).trim();
        }
        // Extract procedure name (up to first '(' or end)
        int parenIdx = s.indexOf('(');
        if (parenIdx >= 0) {
            s = s.substring(0, parenIdx).trim();
        }
        // Remove trailing semicolons
        if (s.endsWith(";")) s = s.substring(0, s.length() - 1).trim();
        return s;
    }

    /**
     * Validates that the procedure name contains only safe characters.
     * Rejects names with characters that could be used in injection attacks.
     *
     * @param name the procedure name to validate
     * @throws SQLException if the name is empty or contains unsafe characters
     */
    private static void validateProcedureName(String name) throws SQLException {
        if (name == null || name.isEmpty()) {
            throw new SQLException("Procedure name is empty");
        }
        if (!name.matches("[a-zA-Z][a-zA-Z0-9_/]*")) {
            throw new SQLException("Invalid procedure name: '" + name + "'. Only alphanumeric, underscore, and forward slash characters are allowed.");
        }
    }

    // ─── Execute methods ──────────────────────────────────────────────

    @Override
    public boolean execute() throws SQLException {
        checkClosed();
        executeApexRest();
        // Determine if result is a query (JSON array) or update
        lastExecuteWasQuery = lastResponseBody != null
                && lastResponseBody.trim().startsWith("[");
        // Keep the inherited getResultSet()/getUpdateCount() consistent with this execution.
        if (lastExecuteWasQuery) {
            setResultState(parseJsonArrayToResultSet(lastResponseBody), -1);
        } else {
            setResultState(null, computeUpdateCount());
        }
        return lastExecuteWasQuery;
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        checkClosed();
        executeApexRest();
        lastExecuteWasQuery = true;
        ResultSet rs = parseJsonArrayToResultSet(lastResponseBody);
        setResultState(rs, -1);
        return rs;
    }

    @Override
    public int executeUpdate() throws SQLException {
        checkClosed();
        executeApexRest();
        lastExecuteWasQuery = false;
        int count = computeUpdateCount();
        setResultState(null, count);
        return count;
    }

    /** Derives an update count from the Apex REST response body (bare integer, else 1/0). */
    private int computeUpdateCount() {
        if (lastResponseBody != null) {
            String trimmed = lastResponseBody.trim();
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException e) {
                // Non-numeric response — treat a successful non-array call as 1 affected row.
                return 1;
            }
        }
        return 0;
    }

    @Override
    public ResultSet getResultSet() throws SQLException {
        if (lastExecuteWasQuery && lastResponseBody != null) {
            return parseJsonArrayToResultSet(lastResponseBody);
        }
        return null;
    }

    /**
     * Invokes the Apex REST endpoint.
     * POST /services/apexrest/{procedureName} with JSON body {"args":[...]}
     */
    private void executeApexRest() throws SQLException {
        String instanceUrl = connection.getInstanceUrl();
        String apexUrl = instanceUrl + "/services/apexrest/" + procedureName;

        // Build JSON body from IN parameters
        String jsonBody = buildApexRequestBody();

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(apexUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

        SalesforceConnection.HttpResult result = connection.sendRequest(reqBuilder);

        if (result.statusCode() < 200 || result.statusCode() >= 300) {
            throw new SQLException("Apex REST call to '" + procedureName
                    + "' failed (HTTP " + result.statusCode() + "): " + result.body());
        }

        lastResponseBody = result.body();
        parseOutParameters(lastResponseBody);
    }

    /**
     * Builds the JSON request body from bound IN parameters.
     * Produces {"args":[value1, value2, ...]} for non-empty params,
     * or {} for no params.
     */
    private String buildApexRequestBody() {
        if (inParams.isEmpty()) return "{}";

        StringBuilder json = new StringBuilder("{\"args\":[");
        int maxIdx = inParams.keySet().stream().mapToInt(i -> i).max().orElse(0);
        for (int i = 1; i <= maxIdx; i++) {
            if (i > 1) json.append(",");
            Object val = inParams.get(i);
            emitJsonValue(json, val);
        }
        json.append("]}");
        return json.toString();
    }

    private void emitJsonValue(StringBuilder json, Object val) {
        if (val == null) {
            json.append("null");
        } else if (val instanceof Number) {
            json.append(val);
        } else if (val instanceof Boolean) {
            json.append(val);
        } else {
            json.append("\"").append(JsonUtil.escapeJsonString(val.toString())).append("\"");
        }
    }

    /**
     * Parses OUT parameter values from the JSON response.
     * If the response is a JSON object with numeric keys or named keys,
     * maps them to parameter indices.
     */
    private void parseOutParameters(String json) {
        outParams.clear();
        outParamsByName.clear();
        if (json == null || json.trim().isEmpty()) return;
        String trimmed = json.trim();

        // If response is a simple value (string or number), store as param 1
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                outParams.put(1, trimmed.substring(1, trimmed.length() - 1));
            } else {
                outParams.put(1, trimmed);
            }
            return;
        }

        // If JSON object, parse it ONCE into a name→value map (reusing the shared parser so the
        // bespoke scanner here can't drift), then expose values both by name (getXxx(String))
        // and by 1-based insertion order (getXxx(int)).
        if (trimmed.startsWith("{")) {
            Map<String, String> fields = new LinkedHashMap<>();
            JsonUtil.parseObjectFields(trimmed, 0, trimmed.length() - 1, fields);
            int idx = 1;
            for (Map.Entry<String, String> e : fields.entrySet()) {
                outParamsByName.put(e.getKey(), e.getValue());
                outParams.put(idx++, e.getValue());
            }
        }
    }

    /**
     * Parses a JSON array response into a ResultSet.
     */
    private ResultSet parseJsonArrayToResultSet(String json) throws SQLException {
        if (json == null || !json.trim().startsWith("[")) {
            // Single value — return as single-row, single-column result
            List<String> cols = List.of("result");
            String value = json != null ? json.trim() : "";
            if (value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            return new SalesforceResultSet(cols, List.of(Map.of("result", value)));
        }

        // Parse JSON array of objects
        String trimmed = json.trim();
        // Simple approach: extract objects from array
        List<Map<String, String>> rows = new ArrayList<>();
        List<String> columnNames = null;

        int pos = 1; // skip [
        while (pos < trimmed.length()) {
            while (pos < trimmed.length() && Character.isWhitespace(trimmed.charAt(pos))) pos++;
            if (pos >= trimmed.length() || trimmed.charAt(pos) == ']') break;

            if (trimmed.charAt(pos) == '{') {
                int objEnd = JsonUtil.findMatchingBrace(trimmed, pos);
                if (objEnd < 0) break;
                String obj = trimmed.substring(pos, objEnd + 1);
                Map<String, String> row = parseSimpleJsonObject(obj);
                if (columnNames == null) {
                    columnNames = new ArrayList<>(row.keySet());
                }
                rows.add(row);
                pos = objEnd + 1;
            } else {
                pos++;
            }
        }

        if (columnNames == null) columnNames = List.of("result");
        return new SalesforceResultSet(columnNames, rows);
    }

    private Map<String, String> parseSimpleJsonObject(String json) {
        // Delegate to the shared, nesting-aware object parser (same one used for OUT params)
        // so that nested object/array values are balanced rather than truncated at the first
        // '}' or ']', which previously produced phantom columns and dropped later fields.
        Map<String, String> map = new LinkedHashMap<>();
        if (json == null || json.isEmpty()) return map;
        JsonUtil.parseObjectFields(json, 0, json.length() - 1, map);
        return map;
    }


    // ─── IN parameter setters ─────────────────────────────────────────

    @Override public void setString(int parameterIndex, String x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setString(parameterIndex, x);
    }
    @Override public void setInt(int parameterIndex, int x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setInt(parameterIndex, x);
    }
    @Override public void setLong(int parameterIndex, long x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setLong(parameterIndex, x);
    }
    @Override public void setDouble(int parameterIndex, double x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setDouble(parameterIndex, x);
    }
    @Override public void setFloat(int parameterIndex, float x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setFloat(parameterIndex, x);
    }
    @Override public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setBoolean(parameterIndex, x);
    }
    @Override public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setBigDecimal(parameterIndex, x);
    }
    @Override public void setNull(int parameterIndex, int sqlType) throws SQLException {
        inParams.put(parameterIndex, null);
        super.setNull(parameterIndex, sqlType);
    }
    @Override public void setObject(int parameterIndex, Object x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setObject(parameterIndex, x);
    }
    @Override public void setByte(int parameterIndex, byte x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setByte(parameterIndex, x);
    }
    @Override public void setShort(int parameterIndex, short x) throws SQLException {
        inParams.put(parameterIndex, x);
        super.setShort(parameterIndex, x);
    }
    @Override public void setDate(int parameterIndex, java.sql.Date x) throws SQLException {
        // Record an ISO-8601 string in the Apex REST body (JSON has no date type).
        inParams.put(parameterIndex, x != null ? x.toLocalDate().toString() : null);
        super.setDate(parameterIndex, x);
    }
    @Override public void setTime(int parameterIndex, Time x) throws SQLException {
        inParams.put(parameterIndex, x != null ? x.toLocalTime().toString() : null);
        super.setTime(parameterIndex, x);
    }
    @Override public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        inParams.put(parameterIndex, x != null ? x.toInstant().toString() : null);
        super.setTimestamp(parameterIndex, x);
    }

    // ─── OUT parameter getters ────────────────────────────────────────

    /** Fetches an OUT parameter by index and records whether it was SQL NULL (for wasNull()). */
    private String outByIndex(int parameterIndex) {
        Object val = outParams.get(parameterIndex);
        lastWasNull = (val == null);
        return val != null ? val.toString() : null;
    }

    @Override public String getString(int parameterIndex) throws SQLException {
        return outByIndex(parameterIndex);
    }
    @Override public boolean getBoolean(int parameterIndex) throws SQLException {
        return "true".equalsIgnoreCase(outByIndex(parameterIndex));
    }
    @Override public int getInt(int parameterIndex) throws SQLException {
        String val = outByIndex(parameterIndex);
        if (val == null) return 0;
        try { return Integer.parseInt(val.trim()); }
        catch (NumberFormatException e) { throw new SQLException("Cannot convert value '" + val + "' to int", e); }
    }
    @Override public long getLong(int parameterIndex) throws SQLException {
        String val = outByIndex(parameterIndex);
        if (val == null) return 0;
        try { return Long.parseLong(val.trim()); }
        catch (NumberFormatException e) { throw new SQLException("Cannot convert value '" + val + "' to long", e); }
    }
    @Override public float getFloat(int parameterIndex) throws SQLException {
        String val = outByIndex(parameterIndex);
        if (val == null) return 0;
        try { return Float.parseFloat(val.trim()); }
        catch (NumberFormatException e) { throw new SQLException("Cannot convert value '" + val + "' to float", e); }
    }
    @Override public double getDouble(int parameterIndex) throws SQLException {
        String val = outByIndex(parameterIndex);
        if (val == null) return 0;
        try { return Double.parseDouble(val.trim()); }
        catch (NumberFormatException e) { throw new SQLException("Cannot convert value '" + val + "' to double", e); }
    }
    @Override public BigDecimal getBigDecimal(int parameterIndex) throws SQLException {
        String val = outByIndex(parameterIndex);
        if (val == null) return null;
        try { return new BigDecimal(val.trim()); } catch (NumberFormatException e) { return null; }
    }
    @Override public Object getObject(int parameterIndex) throws SQLException {
        Object val = outParams.get(parameterIndex);
        lastWasNull = (val == null);
        return val;
    }

    // ─── OUT parameter registration (no-op for Apex REST) ─────────────

    @Override public void registerOutParameter(int parameterIndex, int sqlType) throws SQLException { }
    @Override public void registerOutParameter(int parameterIndex, int sqlType, int scale) throws SQLException { }
    @Override public void registerOutParameter(int parameterIndex, int sqlType, String typeName) throws SQLException { }
    @Override public void registerOutParameter(String parameterName, int sqlType) throws SQLException { }
    @Override public void registerOutParameter(String parameterName, int sqlType, int scale) throws SQLException { }
    @Override public void registerOutParameter(String parameterName, int sqlType, String typeName) throws SQLException { }

    // ─── Named parameter getters ──────────────────────────────────────

    /** Fetches an OUT parameter by JSON field name and records whether it was SQL NULL. */
    private String outByName(String parameterName) {
        String val = outParamsByName.get(parameterName);
        lastWasNull = (val == null);
        return val;
    }

    @Override public String getString(String parameterName) throws SQLException {
        return outByName(parameterName);
    }
    @Override public boolean getBoolean(String parameterName) throws SQLException {
        return "true".equalsIgnoreCase(outByName(parameterName));
    }
    @Override public int getInt(String parameterName) throws SQLException {
        String v = outByName(parameterName);
        try { return Integer.parseInt(v != null ? v.trim() : "0"); } catch (NumberFormatException e) { return 0; }
    }
    @Override public long getLong(String parameterName) throws SQLException {
        String v = outByName(parameterName);
        try { return Long.parseLong(v != null ? v.trim() : "0"); } catch (NumberFormatException e) { return 0; }
    }
    @Override public float getFloat(String parameterName) throws SQLException {
        String v = outByName(parameterName);
        try { return Float.parseFloat(v != null ? v.trim() : "0"); } catch (NumberFormatException e) { return 0; }
    }
    @Override public double getDouble(String parameterName) throws SQLException {
        String v = outByName(parameterName);
        try { return Double.parseDouble(v != null ? v.trim() : "0"); } catch (NumberFormatException e) { return 0; }
    }
    @Override public BigDecimal getBigDecimal(String parameterName) throws SQLException {
        String v = outByName(parameterName);
        try { return new BigDecimal(v != null ? v.trim() : "0"); } catch (NumberFormatException e) { return null; }
    }
    @Override public Object getObject(String parameterName) throws SQLException {
        return outByName(parameterName);
    }

    // ─── Named parameter setters ──────────────────────────────────────

    // Named parameters do not map onto the positional {"args":[...]} Apex REST body, so
    // rather than silently discard bound values these setters reject the call per the
    // JDBC contract (SQLFeatureNotSupportedException) instead of pretending to succeed.
    @Override public void setString(String parameterName, String x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setInt(String parameterName, int x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setLong(String parameterName, long x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setFloat(String parameterName, float x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setDouble(String parameterName, double x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setBoolean(String parameterName, boolean x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setBigDecimal(String parameterName, BigDecimal x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setNull(String parameterName, int sqlType) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setObject(String parameterName, Object x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setObject(String parameterName, Object x, int targetSqlType) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setObject(String parameterName, Object x, int targetSqlType, int scale) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }

    // ─── Unsupported methods ──────────────────────────────────────────

    @SuppressWarnings("deprecation")
    @Override public BigDecimal getBigDecimal(int parameterIndex, int scale) throws SQLException { return getBigDecimal(parameterIndex); }
    @Override public byte[] getBytes(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public java.sql.Date getDate(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Time getTime(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Timestamp getTimestamp(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public byte getByte(int parameterIndex) throws SQLException { return (byte) getInt(parameterIndex); }
    @Override public short getShort(int parameterIndex) throws SQLException { return (short) getInt(parameterIndex); }
    @Override public byte[] getBytes(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public java.sql.Date getDate(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Time getTime(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Timestamp getTimestamp(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public byte getByte(String parameterName) throws SQLException { return (byte) getInt(parameterName); }
    @Override public short getShort(String parameterName) throws SQLException { return (short) getInt(parameterName); }
    @Override public boolean wasNull() throws SQLException { return lastWasNull; }
    @Override public java.sql.Date getDate(int parameterIndex, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Time getTime(int parameterIndex, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Timestamp getTimestamp(int parameterIndex, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public java.sql.Date getDate(String parameterName, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Time getTime(String parameterName, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Timestamp getTimestamp(String parameterName, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public URL getURL(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public URL getURL(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Ref getRef(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Blob getBlob(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Clob getClob(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Array getArray(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Ref getRef(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Blob getBlob(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Clob getClob(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Array getArray(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Object getObject(int parameterIndex, Map<String, Class<?>> map) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Object getObject(String parameterName, Map<String, Class<?>> map) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public <T> T getObject(int parameterIndex, Class<T> type) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public <T> T getObject(String parameterName, Class<T> type) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public NClob getNClob(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public NClob getNClob(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public SQLXML getSQLXML(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public SQLXML getSQLXML(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public String getNString(int parameterIndex) throws SQLException { return getString(parameterIndex); }
    @Override public String getNString(String parameterName) throws SQLException { return getString(parameterName); }
    @Override public Reader getNCharacterStream(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Reader getNCharacterStream(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Reader getCharacterStream(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Reader getCharacterStream(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public RowId getRowId(int parameterIndex) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public RowId getRowId(String parameterName) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setRowId(String parameterName, RowId x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNString(String parameterName, String value) throws SQLException { setString(parameterName, value); }
    @Override public void setNCharacterStream(String parameterName, Reader value, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(String parameterName, NClob value) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(String parameterName, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(String parameterName, InputStream inputStream, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(String parameterName, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setSQLXML(String parameterName, SQLXML xmlObject) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(String parameterName, Blob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(String parameterName, Clob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setDate(String parameterName, java.sql.Date x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setTime(String parameterName, Time x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setTimestamp(String parameterName, Timestamp x) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setDate(String parameterName, java.sql.Date x, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setTime(String parameterName, Time x, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setTimestamp(String parameterName, Timestamp x, Calendar cal) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setNull(String parameterName, int sqlType, String typeName) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setURL(String parameterName, URL val) throws SQLException { throw new SQLFeatureNotSupportedException("Named parameters are not supported; use positional (int index) setters"); }
    @Override public void setBytes(String parameterName, byte[] x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(String parameterName, InputStream x, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(String parameterName, InputStream x, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setCharacterStream(String parameterName, Reader reader, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(String parameterName, InputStream x, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(String parameterName, InputStream x, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setCharacterStream(String parameterName, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(String parameterName, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(String parameterName, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setCharacterStream(String parameterName, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNCharacterStream(String parameterName, Reader value) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(String parameterName, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(String parameterName, InputStream inputStream) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(String parameterName, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setByte(String parameterName, byte x) throws SQLException { setInt(parameterName, x); }
    @Override public void setShort(String parameterName, short x) throws SQLException { setInt(parameterName, x); }

}
