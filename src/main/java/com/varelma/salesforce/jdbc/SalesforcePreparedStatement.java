package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.sql.SoqlUtil;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.*;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Calendar;

/**
 * PreparedStatement implementation that delegates to SalesforceStatement.
 * <p>
 * Stores the SQL at construction time and replaces '?' placeholders with
 * bound parameter values before execution. All bound values are escaped for
 * safe inclusion in SOQL queries.
 * </p>
 *
 * <h2>Parameter Binding</h2>
 * <ul>
 *   <li>Parameters are 1-indexed (JDBC convention)</li>
 *   <li>Use {@code setString()}, {@code setInt()}, {@code setBoolean()}, etc. to bind values</li>
 *   <li>All parameters must be bound before calling {@code executeQuery()}, {@code executeUpdate()}, or {@code execute()}</li>
 *   <li>String values are properly escaped and quoted for SOQL</li>
 *   <li>NULL values are supported via {@code setNull()}</li>
 *   <li>Date/timestamp values are converted to SOQL date format</li>
 * </ul>
 *
 * <h2>Compatibility</h2>
 * DBeaver, IntelliJ IDEA, and many JDBC tools use PreparedStatement for all queries,
 * making this class essential for compatibility with modern SQL clients.
 *
 * <h2>Example Usage</h2>
 * <pre>
 * PreparedStatement pstmt = connection.prepareStatement(
 *     "SELECT Id, Name FROM Account WHERE Industry = ? AND Revenue > ?");
 * pstmt.setString(1, "Technology");
 * pstmt.setLong(2, 1000000);
 * ResultSet rs = pstmt.executeQuery();
 * </pre>
 *
 * @see java.sql.PreparedStatement
 * @see SalesforceStatement
 */
public class SalesforcePreparedStatement extends SalesforceStatement implements PreparedStatement {

    private final String sql;
    private final java.util.Map<Integer, String> parameters = new java.util.TreeMap<>();
    private final java.util.Set<Integer> boundParameters = new java.util.HashSet<>();

    public SalesforcePreparedStatement(SalesforceConnection connection, String sql) {
        super(connection);
        this.sql = sql;
    }

    /**
     * Resolves the SQL by replacing '?' placeholders with bound parameter values.
     */
    private String resolveSQL() throws SQLException {
        // Count placeholders. Both this and the substitution loop below must be
        // string-literal AND comment aware, mirroring the downstream SqlTokenizer:
        // a '?' inside a '...' literal, a -- line comment, or a /* ... */ block
        // comment is NOT a bind placeholder and must not consume a parameter index.
        int placeholderCount = 0;
        boolean inString = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (inString) {
                if (c == '\'' && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                } else if (c == '\'') {
                    inString = false;
                }
            } else if (c == '\'') {
                inString = true;
            } else if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                i = skipLineComment(sql, i) - 1;
            } else if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i) - 1;
            } else if (c == '?') {
                placeholderCount++;
            }
        }

        // Validate all placeholders have been bound
        for (int i = 1; i <= placeholderCount; i++) {
            if (!boundParameters.contains(i)) {
                throw new SQLException("Parameter " + i + " has not been set");
            }
        }

        if (parameters.isEmpty() && placeholderCount == 0) return sql;

        // Replace placeholders with bound values
        StringBuilder resolved = new StringBuilder();
        int paramIndex = 1;
        inString = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (inString) {
                resolved.append(c);
                if (c == '\'' && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    resolved.append('\''); // copy the escaped '' through verbatim
                    i++;
                } else if (c == '\'') {
                    inString = false;
                }
            } else if (c == '\'') {
                resolved.append(c);
                inString = true;
            } else if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                int end = skipLineComment(sql, i);
                resolved.append(sql, i, end);
                i = end - 1;
            } else if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = skipBlockComment(sql, i);
                resolved.append(sql, i, end);
                i = end - 1;
            } else if (c == '?') {
                String value = parameters.get(paramIndex++);
                resolved.append(value != null ? value : "NULL");
            } else {
                resolved.append(c);
            }
        }
        return resolved.toString();
    }

    /** Returns the index just past a {@code -- ...} line comment starting at {@code pos}. */
    private static int skipLineComment(String s, int pos) {
        int i = pos + 2;
        while (i < s.length() && s.charAt(i) != '\n') i++;
        if (i < s.length()) i++; // consume the newline too
        return i;
    }

    /** Returns the index just past a {@code /* ... *}{@code /} block comment starting at {@code pos}. */
    private static int skipBlockComment(String s, int pos) {
        int end = s.indexOf("*/", pos + 2);
        return end < 0 ? s.length() : end + 2;
    }

    // ─── PreparedStatement execution methods ──────────────────────

    @Override
    public ResultSet executeQuery() throws SQLException {
        return super.executeQuery(resolveSQL());
    }

    @Override
    public int executeUpdate() throws SQLException {
        return super.executeUpdate(resolveSQL());
    }

    @Override
    public boolean execute() throws SQLException {
        return super.execute(resolveSQL());
    }

    // ─── Parameter setters ─────────────────────────────────────────

    @Override public void setNull(int parameterIndex, int sqlType) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, "NULL");
    }

    @Override public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, x ? "TRUE" : "FALSE");
    }

    @Override public void setInt(int parameterIndex, int x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setLong(int parameterIndex, long x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setFloat(int parameterIndex, float x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setDouble(int parameterIndex, double x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setString(int parameterIndex, String x) throws SQLException {
        boundParameters.add(parameterIndex);
        if (x == null) {
            parameters.put(parameterIndex, "NULL");
        } else {
            parameters.put(parameterIndex, quoteForResolvedSql(x));
        }
    }

    /**
     * Quotes a string value for splicing into the SQL text that {@link #resolveSQL()}
     * produces and {@link SalesforceStatement} then re-tokenizes.
     * <p>
     * For the normal (parsed) path the intermediate SQL is lexed by {@code SqlTokenizer},
     * which understands ONLY {@code ''} quote-doubling and treats backslash as an ordinary
     * character. Using {@code SoqlUtil.quote} (backslash escaping) here let a value's
     * embedded single quote terminate the literal early (SOQL injection), so we escape
     * with {@code ''} doubling to keep the value a single, inert string token. The parser
     * then hands the real value to the SOQL translator, which re-escapes it correctly.
     * <p>
     * For native {@code /* soql *}{@code /} pass-through the value is spliced straight into
     * SOQL (no re-tokenizing), so SOQL's own backslash escaping via {@code SoqlUtil.quote}
     * is used.
     */
    private String quoteForResolvedSql(String x) {
        if (isNativeSoql(sql)) {
            return SoqlUtil.quote(x);
        }
        return "'" + x.replace("'", "''") + "'";
    }

    @Override public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, x != null ? x.toPlainString() : "NULL");
    }

    @Override public void setByte(int parameterIndex, byte x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setShort(int parameterIndex, short x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, String.valueOf(x));
    }

    @Override public void setDate(int parameterIndex, Date x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, x != null ? dateLiteralForResolvedSql(soqlDate(x)) : "NULL");
    }

    @Override public void setTime(int parameterIndex, Time x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, x != null ? dateLiteralForResolvedSql(soqlTime(x)) : "NULL");
    }

    @Override public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        boundParameters.add(parameterIndex);
        parameters.put(parameterIndex, x != null ? dateLiteralForResolvedSql(soqlDateTime(x)) : "NULL");
    }

    /**
     * Wraps a date/time/dateTime literal for the resolved SQL string.
     * <p>
     * On the parsed path the driver's own {@code SqlTokenizer} cannot lex a bare
     * {@code 2024-01-15} (it reads {@code NUMBER MINUS NUMBER}) or a bare time (no rule
     * for {@code :}), so the literal is bound as a quoted string; the SOQL translator's
     * {@code SoqlUtil.literal()} then re-emits date/dateTime-shaped strings unquoted, so
     * this round-trips correctly. Native {@code /* soql *}{@code /} pass-through keeps the
     * unquoted SOQL literal shape.
     */
    private String dateLiteralForResolvedSql(String literal) {
        return isNativeSoql(sql) ? literal : "'" + literal + "'";
    }

    // ─── SOQL date/time literal formatting ─────────────────────────

    private static String soqlDate(Date x) {
        return x.toLocalDate().toString(); // yyyy-MM-dd
    }

    private static String soqlTime(Time x) {
        // SOQL time literals REQUIRE an explicit zone (HH:mm:ss.SSSZ); an unzoned literal is
        // rejected by Salesforce on the native /* soql */ pass-through path, where it is spliced
        // in unquoted. A java.sql.Time carries no zone, so render it as UTC to match
        // soqlDateTime()'s zero-offset rendering.
        java.time.LocalTime t = x.toLocalTime();
        return String.format("%02d:%02d:%02d.000Z", t.getHour(), t.getMinute(), t.getSecond());
    }

    private static String soqlDateTime(Timestamp x) {
        // Truncate to millisecond precision (SOQL accepts up to .SSS) and render in UTC,
        // e.g. 2024-01-15T12:34:56.000Z. ISO_OFFSET_DATE_TIME emits 'Z' for a zero offset.
        return x.toInstant()
                .truncatedTo(ChronoUnit.MILLIS)
                .atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    @Override public void setObject(int parameterIndex, Object x) throws SQLException {
        boundParameters.add(parameterIndex);
        if (x == null) {
            parameters.put(parameterIndex, "NULL");
        } else if (x instanceof String) {
            parameters.put(parameterIndex, quoteForResolvedSql((String) x));
        } else if (x instanceof Integer) {
            parameters.put(parameterIndex, String.valueOf(x));
        } else if (x instanceof Long) {
            parameters.put(parameterIndex, String.valueOf(x));
        } else if (x instanceof Double) {
            parameters.put(parameterIndex, String.valueOf(x));
        } else if (x instanceof Float) {
            parameters.put(parameterIndex, String.valueOf(x));
        } else if (x instanceof Boolean) {
            parameters.put(parameterIndex, ((Boolean) x) ? "TRUE" : "FALSE");
        } else if (x instanceof BigDecimal) {
            parameters.put(parameterIndex, ((BigDecimal) x).toPlainString());
        } else if (x instanceof Timestamp ts) {
            parameters.put(parameterIndex, dateLiteralForResolvedSql(soqlDateTime(ts)));
        } else if (x instanceof Time t) {
            parameters.put(parameterIndex, dateLiteralForResolvedSql(soqlTime(t)));
        } else if (x instanceof Date d) {
            parameters.put(parameterIndex, dateLiteralForResolvedSql(soqlDate(d)));
        } else {
            parameters.put(parameterIndex, quoteForResolvedSql(x.toString()));
        }
    }

    @Override public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        setObject(parameterIndex, x);
    }

    @Override public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength) throws SQLException {
        setObject(parameterIndex, x);
    }

    @Override public void clearParameters() throws SQLException {
        parameters.clear();
        boundParameters.clear();
    }

    // ─── Metadata ──────────────────────────────────────────────────

    @Override public ResultSetMetaData getMetaData() throws SQLException { return null; }
    @Override public ParameterMetaData getParameterMetaData() throws SQLException { throw new SQLFeatureNotSupportedException(); }

    // ─── Unsupported / no-op methods ──────────────────────────────

    @Override public void setBytes(int parameterIndex, byte[] x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @SuppressWarnings("deprecation")
    @Override public void setUnicodeStream(int parameterIndex, InputStream x, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void addBatch() throws SQLException {
        // Resolve the currently-bound parameters into a concrete SQL string and
        // queue it on the inherited batch list. Previously a no-op, which made
        // executeBatch() silently drop every batched write.
        super.addBatch(resolveSQL());
    }

    /**
     * Per the JDBC spec, calling the {@code addBatch(String)} form on a
     * {@code PreparedStatement} is illegal — the SQL is fixed at construction.
     */
    @Override public void addBatch(String sql) throws SQLException {
        throw new SQLException("addBatch(String) cannot be called on a PreparedStatement");
    }
    @Override public void setCharacterStream(int parameterIndex, Reader reader, int length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setRef(int parameterIndex, Ref x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(int parameterIndex, Blob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(int parameterIndex, Clob x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setArray(int parameterIndex, Array x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException { setDate(parameterIndex, x); }
    @Override public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException { setTime(parameterIndex, x); }
    @Override public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException { setTimestamp(parameterIndex, x); }
    @Override public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException { setNull(parameterIndex, sqlType); }
    @Override public void setURL(int parameterIndex, URL x) throws SQLException { setString(parameterIndex, x != null ? x.toString() : null); }
    @Override public void setRowId(int parameterIndex, RowId x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNString(int parameterIndex, String value) throws SQLException { setString(parameterIndex, value); }
    @Override public void setNCharacterStream(int parameterIndex, Reader value, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(int parameterIndex, NClob value) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(int parameterIndex, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(int parameterIndex, InputStream inputStream, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(int parameterIndex, InputStream x, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setCharacterStream(int parameterIndex, Reader reader, long length) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setCharacterStream(int parameterIndex, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setClob(int parameterIndex, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setNClob(int parameterIndex, Reader reader) throws SQLException { throw new SQLFeatureNotSupportedException(); }
}
