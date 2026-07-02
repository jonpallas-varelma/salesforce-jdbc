package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JDBC-compliance regression tests for {@link SalesforceStatement} that don't need a live
 * connection: closed-statement enforcement and executeUpdate's statement-type handling
 * (all of which fail fast before any HTTP call).
 */
@DisplayName("SalesforceStatement JDBC compliance")
class SalesforceStatementComplianceTest {

    private SalesforceStatement newStatement() {
        return new SalesforceStatement(null); // connection not needed for these paths
    }

    @Test
    @DisplayName("close() makes isClosed() true and further execution throws")
    void closedContract() throws SQLException {
        SalesforceStatement st = newStatement();
        assertFalse(st.isClosed());
        st.close();
        assertTrue(st.isClosed());
        assertThrows(SQLException.class, () -> st.executeUpdate("UPDATE Account SET Name='x' WHERE Id='001000000000001'"));
        assertThrows(SQLException.class, () -> st.executeQuery("SELECT Id FROM Account"));
        assertThrows(SQLException.class, () -> st.addBatch("UPDATE Account SET Name='x' WHERE Id='001000000000001'"));
        assertDoesNotThrow(st::close); // idempotent
    }

    @Test
    @DisplayName("executeUpdate rejects a SELECT instead of returning a fake 0")
    void executeUpdateRejectsSelect() {
        assertThrows(SQLException.class, () -> newStatement().executeUpdate("SELECT Id FROM Account"));
    }

    @Test
    @DisplayName("executeUpdate surfaces malformed SQL instead of returning 0")
    void executeUpdateRejectsGarbage() {
        assertThrows(SQLException.class, () -> newStatement().executeUpdate("this is not valid sql @#$"));
    }

    @Test
    @DisplayName("executeUpdate accepts known session/transaction no-ops as 0")
    void executeUpdateAllowsSessionNoOps() throws SQLException {
        assertEquals(0, newStatement().executeUpdate("SET autocommit = 1"));
        assertEquals(0, newStatement().executeUpdate("ROLLBACK"));
        assertEquals(0, newStatement().executeUpdate("BEGIN"));
    }
}
