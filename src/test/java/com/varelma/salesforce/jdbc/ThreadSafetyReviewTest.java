package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic tests for the cross-thread close semantics added in the thread-safety pass.
 */
class ThreadSafetyReviewTest {

    @Nested
    @DisplayName("SalesforceResultSet cross-thread close")
    class ResultSetClose {

        private SalesforceResultSet paginatedResultSet() {
            // connection == null: fetchNextPage() bails out before any I/O, so the pagination
            // state machine can be exercised without a live connection.
            return new SalesforceResultSet(
                    List.of("Name"),
                    List.of(Map.of("Name", "Acme")),
                    "/services/data/v59.0/query/01g-next", null);
        }

        @Test
        @DisplayName("close() from another thread stops pagination and is visible to readers")
        void closeFromAnotherThreadStopsPagination() throws Exception {
            SalesforceResultSet rs = paginatedResultSet();
            assertTrue(rs.hasMorePages(), "precondition: a next page is pending");

            Thread closer = new Thread(() -> {
                try {
                    rs.close();
                } catch (SQLException e) {
                    fail(e);
                }
            });
            closer.start();
            closer.join();

            assertTrue(rs.isClosed());
            // close() nulls nextRecordsUrl so an in-flight next() stops paginating promptly.
            assertFalse(rs.hasMorePages(), "close() must clear the pending page URL");
            assertThrows(SQLException.class, rs::next, "reads after close must be rejected");
        }

        @Test
        @DisplayName("close() is idempotent")
        void closeIsIdempotent() throws Exception {
            SalesforceResultSet rs = paginatedResultSet();
            rs.close();
            assertDoesNotThrow(rs::close);
            assertTrue(rs.isClosed());
        }

        @Test
        @DisplayName("single-threaded pagination state is unaffected before close")
        void singleThreadedIterationStillWorks() throws Exception {
            SalesforceResultSet rs = paginatedResultSet();
            assertTrue(rs.next());
            assertEquals("Acme", rs.getString("Name"));
            // connection == null: the pending page cannot be fetched, so iteration ends.
            assertFalse(rs.next());
        }
    }
}
