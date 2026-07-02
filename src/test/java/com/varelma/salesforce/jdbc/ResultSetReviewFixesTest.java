package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.Reader;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the 2026-07 code-review fixes on SalesforceResultSet /
 * SalesforceResultSetMetaData (group g4_resultset). Every test runs fully in-memory
 * — no live Salesforce org or network required.
 */
@DisplayName("SalesforceResultSet review fixes")
class ResultSetReviewFixesTest {

    // ── construction helpers ──────────────────────────────────────────

    private SalesforceResultSet rs(String col, String val) throws SQLException {
        Map<String, String> row = new LinkedHashMap<>();
        row.put(col, val);
        SalesforceResultSet rs = new SalesforceResultSet(List.of(col), List.of(row));
        rs.next();
        return rs;
    }

    private SalesforceResultSet multiRow(String col, String... vals) throws SQLException {
        List<Map<String, String>> rows = new ArrayList<>();
        for (String v : vals) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put(col, v);
            rows.add(row);
        }
        return new SalesforceResultSet(List.of(col), rows);
    }

    // ── F8: numeric overflow must error, not saturate ─────────────────

    @Test
    @DisplayName("F8 getInt throws on out-of-range value instead of saturating to MAX_VALUE")
    void getIntOutOfRangeThrows() throws SQLException {
        SQLException ex = assertThrows(SQLException.class, () -> rs("N", "3000000000").getInt(1));
        assertTrue(ex.getMessage().contains("out of range"));
        // negative out of range
        assertThrows(SQLException.class, () -> rs("N", "-3000000000").getInt("N"));
    }

    @Test
    @DisplayName("F8 getLong throws on out-of-range value beyond long range")
    void getLongOutOfRangeThrows() throws SQLException {
        assertThrows(SQLException.class, () -> rs("N", "99999999999999999999").getLong(1));
    }

    @Test
    @DisplayName("F8 in-range decimal fallback still works")
    void getIntDecimalFallback() throws SQLException {
        assertEquals(42, rs("N", "42.0").getInt(1));
        assertEquals(42L, rs("N", "42.9").getLong(1));
    }

    // ── F35: conversion failures surface as SQLException ──────────────

    @Test
    @DisplayName("F35 non-numeric numeric getters throw SQLException, not NumberFormatException")
    void nonNumericThrowsSqlException() throws SQLException {
        assertThrows(SQLException.class, () -> rs("N", "abc").getInt(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getLong(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getDouble(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getFloat(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getShort(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getByte(1));
        assertThrows(SQLException.class, () -> rs("N", "abc").getBigDecimal(1));
    }

    @Test
    @DisplayName("F35 getByte/getShort get the same decimal fallback as getInt")
    void byteShortDecimalFallback() throws SQLException {
        assertEquals((byte) 42, rs("N", "42.0").getByte(1));
        assertEquals((short) 42, rs("N", "42.0").getShort(1));
    }

    // ── F73: getBoolean honours "1"/"0" ───────────────────────────────

    @Test
    @DisplayName("F73 getBoolean maps 1->true, 0->false, keeps true/false literals")
    void booleanNumericTruthy() throws SQLException {
        assertTrue(rs("B", "1").getBoolean(1));
        assertFalse(rs("B", "0").getBoolean(1));
        assertTrue(rs("B", "true").getBoolean("B"));
        assertFalse(rs("B", "false").getBoolean("B"));
        assertFalse(rs("B", null).getBoolean(1));
    }

    // ── F75: getBytes is UTF-8 deterministic ──────────────────────────

    @Test
    @DisplayName("F75 getBytes uses UTF-8 regardless of platform default charset")
    void getBytesIsUtf8() throws SQLException {
        byte[] expected = "日本語".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertArrayEquals(expected, rs("Name", "日本語").getBytes(1));
        assertArrayEquals(expected, rs("Name", "日本語").getBytes("Name"));
    }

    // ── F7: getObject returns the declared Java type ──────────────────

    private SalesforceResultSet typedRs() throws SQLException {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("I", "42");
        row.put("D", "1000000.5");
        row.put("M", "12.34");
        row.put("B", "true");
        SalesforceResultSet rs = new SalesforceResultSet(
                List.of("I", "D", "M", "B"), List.of(row));
        List<SalesforceResultSetMetaData.ColumnTypeInfo> infos = List.of(
                new SalesforceResultSetMetaData.ColumnTypeInfo("I", Types.INTEGER, "INTEGER", 0, 0, 0, true, ""),
                new SalesforceResultSetMetaData.ColumnTypeInfo("D", Types.DOUBLE, "DOUBLE", 0, 0, 0, true, ""),
                new SalesforceResultSetMetaData.ColumnTypeInfo("M", Types.DECIMAL, "DECIMAL", 0, 0, 2, true, ""),
                new SalesforceResultSetMetaData.ColumnTypeInfo("B", Types.BOOLEAN, "BOOLEAN", 0, 0, 0, true, ""));
        rs.setTypeInfos(infos);
        rs.next();
        return rs;
    }

    @Test
    @DisplayName("F7 getObject returns typed values matching getColumnClassName when typeInfos present")
    void getObjectTypedByMetadata() throws SQLException {
        SalesforceResultSet rs = typedRs();
        assertEquals(Integer.valueOf(42), rs.getObject(1));
        assertEquals(Double.valueOf(1000000.5), rs.getObject("D"));
        assertEquals(new BigDecimal("12.34"), rs.getObject("M"));
        assertEquals(Boolean.TRUE, rs.getObject(4));
    }

    @Test
    @DisplayName("F7 getObject stays String when no typeInfos (by-design metadata result sets)")
    void getObjectStringWhenNoTypeInfo() throws SQLException {
        assertEquals("42", rs("N", "42").getObject(1));
        assertTrue(rs("N", "42").getObject(1) instanceof String);
    }

    @Test
    @DisplayName("F7 getColumnClassName maps DECIMAL to BigDecimal")
    void decimalClassNameIsBigDecimal() throws SQLException {
        List<SalesforceResultSetMetaData.ColumnTypeInfo> infos = List.of(
                new SalesforceResultSetMetaData.ColumnTypeInfo("M", Types.DECIMAL, "DECIMAL", 0, 0, 2, true, ""));
        ResultSetMetaData md = SalesforceResultSetMetaData.withTypeInfo(infos);
        assertEquals(BigDecimal.class.getName(), md.getColumnClassName(1));
    }

    // ── F9: single-page cursor position contract ──────────────────────

    @Test
    @DisplayName("F9 isLast/isAfterLast honoured on a fully-loaded (no pending pages) result set")
    void isLastNoPendingPages() throws SQLException {
        SalesforceResultSet rs = multiRow("N", "a", "b", "c");
        assertTrue(rs.last());
        assertEquals(3, rs.getRow());
        assertTrue(rs.isLast());
        assertFalse(rs.next());          // next() past the true last row returns false
    }

    @Test
    @DisplayName("F9 afterLast then next() returns false")
    void afterLastThenNext() throws SQLException {
        SalesforceResultSet rs = multiRow("N", "a", "b");
        rs.afterLast();
        assertTrue(rs.isAfterLast());
        assertFalse(rs.next());
    }

    // ── F36: relative/absolute clamp to the boundaries ────────────────

    @Test
    @DisplayName("F36 relative overshoot clamps; subsequent next() lands on a valid row")
    void relativeClampsBelowFirst() throws SQLException {
        SalesforceResultSet rs = multiRow("N", "a", "b", "c");
        assertTrue(rs.absolute(2));
        assertFalse(rs.relative(-5));    // cursor clamps to before-first
        assertTrue(rs.isBeforeFirst());
        assertTrue(rs.next());           // valid row again
        assertEquals("a", rs.getString(1));
    }

    @Test
    @DisplayName("F36 absolute overshoot clamps to after-last; previous() lands on last row")
    void absoluteClampsAboveLast() throws SQLException {
        SalesforceResultSet rs = multiRow("N", "a", "b", "c");
        assertFalse(rs.absolute(1000));
        assertTrue(rs.isAfterLast());
        assertTrue(rs.previous());
        assertEquals("c", rs.getString(1));
    }

    // ── F37: findColumn is locale-independent ─────────────────────────

    @Test
    @DisplayName("F37 findColumn works under the Turkish locale for the 'Id' column")
    void findColumnTurkishLocale() throws SQLException {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            SalesforceResultSet rs = rs("Id", "001XX");
            assertEquals("001XX", rs.getString("id"));
            assertEquals(1, rs.findColumn("ID"));
        } finally {
            Locale.setDefault(original);
        }
    }

    // ── F39: unparseable timestamp errors instead of null ─────────────

    @Test
    @DisplayName("F39 getTimestamp on an unparseable non-null value throws instead of returning null")
    void unparseableTimestampThrows() throws SQLException {
        assertThrows(SQLException.class, () -> rs("D", "13/01/2024 10:00").getTimestamp(1));
    }

    // ── F38: stream/LOB/URL getters ───────────────────────────────────

    @Test
    @DisplayName("F38 getCharacterStream returns the value; wasNull reflects the read column")
    void characterStreamReturnsData() throws Exception {
        SalesforceResultSet rs = rs("Body", "hello world");
        Reader r = rs.getCharacterStream(1);
        assertNotNull(r);
        char[] buf = new char[11];
        assertEquals(11, r.read(buf));
        assertEquals("hello world", new String(buf));
        assertFalse(rs.wasNull());
    }

    @Test
    @DisplayName("F38 getCharacterStream on a null column returns null and sets wasNull")
    void characterStreamNull() throws Exception {
        SalesforceResultSet rs = rs("Body", null);
        assertNull(rs.getCharacterStream(1));
        assertTrue(rs.wasNull());
    }

    @Test
    @DisplayName("F38 unsupported LOB getters throw SQLFeatureNotSupportedException")
    void unsupportedLobsThrow() throws SQLException {
        assertThrows(SQLFeatureNotSupportedException.class, () -> rs("B", "x").getBlob(1));
        assertThrows(SQLFeatureNotSupportedException.class, () -> rs("B", "x").getClob(1));
        assertThrows(SQLFeatureNotSupportedException.class, () -> rs("B", "x").getArray("B"));
    }

    @Test
    @DisplayName("F38 getURL parses a valid URL and throws on a malformed one")
    void urlGetter() throws Exception {
        assertEquals("https://example.com", rs("U", "https://example.com").getURL(1).toString());
        assertThrows(SQLException.class, () -> rs("U", "not a url").getURL(1));
    }

    // ── F74: Calendar overloads honour the timezone ───────────────────

    @Test
    @DisplayName("F74 getTimestamp(col, Calendar) interprets zone-less values in the Calendar's zone")
    void timestampWithCalendarZone() throws SQLException {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        Timestamp ts = rs("D", "2024-01-15 12:34:56").getTimestamp(1, utc);
        Timestamp expected = Timestamp.from(
                LocalDateTime.of(2024, 1, 15, 12, 34, 56).toInstant(ZoneOffset.UTC));
        assertEquals(expected, ts);

        // A different Calendar zone yields a different instant, proving the Calendar is honoured.
        Calendar plusFive = Calendar.getInstance(TimeZone.getTimeZone("GMT+05:00"));
        Timestamp other = rs("D", "2024-01-15 12:34:56").getTimestamp(1, plusFive);
        assertNotEquals(expected, other);
    }

    @Test
    @DisplayName("F74 explicit-offset values ignore the Calendar (instant is already fixed)")
    void timestampWithExplicitOffsetIgnoresCalendar() throws SQLException {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        Timestamp ts = rs("D", "2024-01-15T12:34:56.000+0000").getTimestamp(1, utc);
        assertEquals(Timestamp.from(
                LocalDateTime.of(2024, 1, 15, 12, 34, 56).toInstant(ZoneOffset.UTC)), ts);
    }

    // ── F30: Wrapper contract ─────────────────────────────────────────

    @Test
    @DisplayName("F30 unwrap/isWrapperFor honour implemented interfaces")
    void wrapperContract() throws SQLException {
        SalesforceResultSet rs = rs("N", "1");
        assertTrue(rs.isWrapperFor(ResultSet.class));
        assertSame(rs, rs.unwrap(ResultSet.class));
        assertFalse(rs.isWrapperFor(String.class));
        assertThrows(SQLException.class, () -> rs.unwrap(String.class));
    }
}
