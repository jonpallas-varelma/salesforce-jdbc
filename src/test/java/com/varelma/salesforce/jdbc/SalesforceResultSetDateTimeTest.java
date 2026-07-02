package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for date/time getters against the Salesforce wire formats.
 * Salesforce returns dateTimes like {@code 2024-01-15T12:34:56.000+0000} (note the
 * offset with no colon), times like {@code 12:34:56.000Z}, and dates like
 * {@code 2024-01-15}. The strict {@code Timestamp.valueOf}/{@code Time.valueOf}/
 * {@code Date.valueOf} parsers used previously returned null or threw on these.
 */
@DisplayName("SalesforceResultSet date/time parsing")
class SalesforceResultSetDateTimeTest {

    private ResultSet rsWith(String value) throws Exception {
        SalesforceResultSet rs = new SalesforceResultSet(
                List.of("V"), List.of(Map.of("V", value)));
        assertTrue(rs.next());
        return rs;
    }

    @Test
    @DisplayName("getTimestamp parses the SF dateTime format with +0000 offset (was returning null)")
    void timestampWithNonColonOffset() throws Exception {
        ResultSet rs = rsWith("2024-01-15T12:34:56.000+0000");
        Timestamp ts = rs.getTimestamp("V");
        assertNotNull(ts, "getTimestamp must not return null for the standard SF wire format");
        assertEquals(Timestamp.from(
                LocalDateTime.of(2024, 1, 15, 12, 34, 56).toInstant(java.time.ZoneOffset.UTC)), ts);
    }

    @Test
    @DisplayName("getTimestamp parses Z and offset-with-colon forms")
    void timestampOtherZones() throws Exception {
        assertNotNull(rsWith("2024-01-15T12:34:56Z").getTimestamp(1));
        assertNotNull(rsWith("2024-01-15T12:34:56.000+00:00").getTimestamp(1));
        assertNotNull(rsWith("2024-01-15T04:34:56-0800").getTimestamp(1));
    }

    @Test
    @DisplayName("getTimestamp parses date-only and space-separated values")
    void timestampDateOnly() throws Exception {
        assertEquals(Timestamp.valueOf("2024-01-15 00:00:00"), rsWith("2024-01-15").getTimestamp(1));
        assertEquals(Timestamp.valueOf("2024-01-15 12:34:56"), rsWith("2024-01-15 12:34:56").getTimestamp(1));
    }

    @Test
    @DisplayName("getDate parses both date and dateTime values (was throwing on dateTime)")
    void dateFromVariousInputs() throws Exception {
        assertEquals(Date.valueOf(LocalDate.of(2024, 1, 15)), rsWith("2024-01-15").getDate(1));
        assertEquals(Date.valueOf(LocalDate.of(2024, 1, 15)),
                rsWith("2024-01-15T12:34:56.000+0000").getDate("V"));
    }

    @Test
    @DisplayName("getTime parses the SF time format with trailing Z (was throwing NumberFormatException)")
    void timeFromSalesforceFormat() throws Exception {
        assertEquals(Time.valueOf("12:34:56"), rsWith("12:34:56.000Z").getTime(1));
        assertEquals(Time.valueOf("12:34:56"), rsWith("12:34:56").getTime(1));
        assertEquals(Time.valueOf("12:34:56"), rsWith("2024-01-15T12:34:56.000+0000").getTime("V"));
    }

    @Test
    @DisplayName("getObject(col, Class) dispatches to typed conversions instead of ClassCastException")
    void getObjectTyped() throws Exception {
        ResultSet rs = new SalesforceResultSet(
                List.of("N", "B", "D"),
                List.of(new java.util.LinkedHashMap<>(Map.of("N", "42", "B", "true", "D", "2024-01-15"))));
        assertTrue(rs.next());
        assertEquals(Integer.valueOf(42), rs.getObject("N", Integer.class));
        assertEquals(Long.valueOf(42), rs.getObject(1, Long.class));
        assertEquals(Boolean.TRUE, rs.getObject("B", Boolean.class));
        assertEquals(LocalDate.of(2024, 1, 15), rs.getObject("D", LocalDate.class));
        assertEquals("42", rs.getObject("N", String.class));
    }

    @Test
    @DisplayName("null values return null, not exceptions")
    void nullsAreNull() throws Exception {
        SalesforceResultSet rs = new SalesforceResultSet(
                List.of("V"), List.of(new java.util.HashMap<>() {{ put("V", null); }}));
        assertTrue(rs.next());
        assertNull(rs.getTimestamp(1));
        assertNull(rs.getDate(1));
        assertNull(rs.getTime(1));
        assertNull(rs.getObject(1, Integer.class));
    }
}
