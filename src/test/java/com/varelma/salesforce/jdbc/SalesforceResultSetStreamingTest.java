package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for streaming ResultSet features:
 * - Streaming mode (page discarding for memory efficiency)
 * - Configurable fetch size
 * - Total size tracking
 * - Progress monitoring
 */
class SalesforceResultSetStreamingTest {

    // ═══════════════════════════════════════════════════════════════════
    // Helper methods
    // ═══════════════════════════════════════════════════════════════════

    private List<Map<String, String>> makeRows(int count, String prefix) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("Id", prefix + i);
            row.put("Name", "Name" + i);
            rows.add(row);
        }
        return rows;
    }

    private SalesforceResultSet createResultSet(int rowCount) {
        List<String> cols = List.of("Id", "Name");
        return new SalesforceResultSet(cols, makeRows(rowCount, ""));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Streaming mode flags
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class StreamingModeTests {

        @Test
        void streamingModeDefaultFalse() {
            SalesforceResultSet rs = createResultSet(5);
            assertFalse(rs.isStreamingMode());
        }

        @Test
        void enableStreamingMode() {
            SalesforceResultSet rs = createResultSet(5);
            rs.setStreamingMode(true);
            assertTrue(rs.isStreamingMode());
        }

        @Test
        void disableStreamingMode() {
            SalesforceResultSet rs = createResultSet(5);
            rs.setStreamingMode(true);
            rs.setStreamingMode(false);
            assertFalse(rs.isStreamingMode());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Total size tracking
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class TotalSizeTests {

        @Test
        void totalSizeDefaultMinusOne() {
            SalesforceResultSet rs = createResultSet(5);
            assertEquals(-1, rs.getTotalSize());
        }

        @Test
        void setAndGetTotalSize() {
            SalesforceResultSet rs = createResultSet(5);
            rs.setTotalSize(50000);
            assertEquals(50000, rs.getTotalSize());
        }

        @Test
        void totalSizeWithLargeDataset() {
            SalesforceResultSet rs = createResultSet(1);
            rs.setTotalSize(1000000);
            assertEquals(1000000, rs.getTotalSize());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Fetch size configuration
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class FetchSizeTests {

        @Test
        void defaultFetchSize() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            assertEquals(2000, rs.getFetchSize());
        }

        @Test
        void setFetchSizeInRange() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(500);
            assertEquals(500, rs.getFetchSize());
        }

        @Test
        void setFetchSizeBelowMinimum() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(50);
            assertEquals(200, rs.getFetchSize()); // clamped to 200
        }

        @Test
        void setFetchSizeAboveMaximum() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(5000);
            assertEquals(2000, rs.getFetchSize()); // clamped to 2000
        }

        @Test
        void setFetchSizeExactMinimum() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(200);
            assertEquals(200, rs.getFetchSize());
        }

        @Test
        void setFetchSizeExactMaximum() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(2000);
            assertEquals(2000, rs.getFetchSize());
        }

        @Test
        void setFetchSizeZeroIgnored() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(500);
            rs.setFetchSize(0);  // should be ignored
            assertEquals(500, rs.getFetchSize());
        }

        @Test
        void negativeFetchSizeIgnored() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setFetchSize(500);
            rs.setFetchSize(-1);  // should be ignored
            assertEquals(500, rs.getFetchSize());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Progress tracking
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ProgressTests {

        @Test
        void rowsConsumedInitiallyZero() {
            SalesforceResultSet rs = createResultSet(5);
            assertEquals(0, rs.getRowsConsumed());
        }

        @Test
        void rowsConsumedAfterIteration() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.next();
            assertEquals(1, rs.getRowsConsumed());
            rs.next();
            assertEquals(2, rs.getRowsConsumed());
        }

        @Test
        void rowsConsumedAfterFullIteration() throws SQLException {
            SalesforceResultSet rs = createResultSet(3);
            while (rs.next()) {
                // consume all rows
            }
            assertEquals(3, rs.getRowsConsumed());
        }

        @Test
        void hasMorePagesDefaultFalse() {
            SalesforceResultSet rs = createResultSet(5);
            assertFalse(rs.hasMorePages());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Row number tracking (accounts for discarded rows in streaming mode)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class RowNumberTests {

        @Test
        void getRowInBufferedMode() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.next();
            assertEquals(1, rs.getRow());
            rs.next();
            assertEquals(2, rs.getRow());
        }

        @Test
        void getRowBeforeFirst() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            assertEquals(0, rs.getRow());
        }

        @Test
        void getRowAtLastRow() throws SQLException {
            SalesforceResultSet rs = createResultSet(2);
            rs.next();
            rs.next();
            assertEquals(2, rs.getRow());
            // next() returns false but cursor stays at last valid position
            assertFalse(rs.next());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Basic navigation (buffered mode)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class BufferedNavigationTests {

        @Test
        void iterateAllRows() throws SQLException {
            SalesforceResultSet rs = createResultSet(3);
            assertTrue(rs.next());
            assertEquals("1", rs.getString("Id"));
            assertTrue(rs.next());
            assertEquals("2", rs.getString("Id"));
            assertTrue(rs.next());
            assertEquals("3", rs.getString("Id"));
            assertFalse(rs.next());
        }

        @Test
        void emptyResultSet() throws SQLException {
            List<String> cols = List.of("Id", "Name");
            SalesforceResultSet rs = new SalesforceResultSet(cols, List.of());
            assertFalse(rs.next());
        }

        @Test
        void singleRow() throws SQLException {
            SalesforceResultSet rs = createResultSet(1);
            assertTrue(rs.next());
            assertEquals("1", rs.getString("Id"));
            assertFalse(rs.next());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Column access with streaming metadata
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class StreamingMetadataTests {

        @Test
        void totalSizeAndRowsConsumedCombo() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setTotalSize(5);
            rs.next();
            rs.next();
            assertEquals(5, rs.getTotalSize());
            assertEquals(2, rs.getRowsConsumed());
        }

        @Test
        void streamingModeWithFetchSize() throws SQLException {
            SalesforceResultSet rs = createResultSet(5);
            rs.setStreamingMode(true);
            rs.setFetchSize(500);
            assertTrue(rs.isStreamingMode());
            assertEquals(500, rs.getFetchSize());
        }
    }
}
