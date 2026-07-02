package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.Properties;

/**
 * Regression tests for the 2026-07 connection-layer review fixes.
 *
 * <p>Only the network-free aspects are exercised here. Fixes whose behaviour is reachable
 * only through a fully-constructed (and therefore authenticated, live-org) connection —
 * setAutoCommit/commit/rollback (F3), isValid (F2), Connection.unwrap (F30) and
 * Connection.setNetworkTimeout (F31) — cannot be unit-tested without a Salesforce org and are
 * covered by inspection / integration tests instead.
 */
@DisplayName("Connection review fixes (2026-07)")
class ConnectionReviewFixesTest {

    // ─── F29: JDBC URL host validation ──────────────────────────────────

    @Test
    @DisplayName("F29: non-HTTPS host in the JDBC URL is rejected instead of silently dropped")
    void rejectsHttpHost() {
        SQLException ex = assertThrows(SQLException.class,
                () -> new SalesforceConnection("jdbc:salesforce:http://localhost:8080", new Properties()));
        assertTrue(ex.getMessage().contains("https://"),
                "message should explain the host must use https:// but was: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("http://localhost:8080"),
                "message should echo the offending host but was: " + ex.getMessage());
    }

    @Test
    @DisplayName("F29: a bare hostname (no scheme) is rejected, not sent to the production default")
    void rejectsBareHost() {
        SQLException ex = assertThrows(SQLException.class,
                () -> new SalesforceConnection("jdbc:salesforce:test.salesforce.com", new Properties()));
        assertTrue(ex.getMessage().contains("https://"),
                "message should require https:// but was: " + ex.getMessage());
    }

    @Test
    @DisplayName("F29: uppercase HTTPS:// scheme is accepted (case-insensitive), reaching auth")
    void acceptsUppercaseHttpsScheme() {
        // With no credentials, authentication fails immediately (before any network I/O) with a
        // "Failed to authenticate" message. Reaching that point proves the host passed URL parsing
        // rather than being rejected by the https:// check.
        SQLException ex = assertThrows(SQLException.class,
                () -> new SalesforceConnection("jdbc:salesforce:HTTPS://test.salesforce.com", new Properties()));
        assertFalse(ex.getMessage().contains("JDBC URL host must start with https://"),
                "uppercase HTTPS:// should be accepted, but was rejected: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("Failed to authenticate"),
                "should progress to authentication, but was: " + ex.getMessage());
    }

    @Test
    @DisplayName("F29: empty host (DataSource form 'jdbc:salesforce:') is allowed through to auth")
    void allowsEmptyHost() {
        SQLException ex = assertThrows(SQLException.class,
                () -> new SalesforceConnection("jdbc:salesforce:", new Properties()));
        assertFalse(ex.getMessage().contains("JDBC URL host must start with https://"),
                "empty host must not trigger the host check, but was: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("Failed to authenticate"),
                "should progress to authentication, but was: " + ex.getMessage());
    }

    // ─── F69: DataSource 'streaming' bean property ──────────────────────

    @Test
    @DisplayName("F69: streaming bean property has a getter/setter and defaults to false")
    void streamingBeanProperty() {
        SalesforceDataSource ds = new SalesforceDataSource();
        assertFalse(ds.isStreaming());
        ds.setStreaming(true);
        assertTrue(ds.isStreaming());
    }

    @Test
    @DisplayName("F69: streaming is emitted into the connection Properties")
    void streamingInBuildProperties() {
        SalesforceDataSource ds = new SalesforceDataSource();
        assertEquals("false", ds.buildProperties().getProperty("streaming"));
        ds.setStreaming(true);
        assertEquals("true", ds.buildProperties().getProperty("streaming"));
    }

    // ─── F31: DataSource loginTimeout propagation ───────────────────────

    @Test
    @DisplayName("F31: loginTimeout is not emitted when unset (0)")
    void loginTimeoutOmittedWhenZero() {
        SalesforceDataSource ds = new SalesforceDataSource();
        assertNull(ds.buildProperties().getProperty("loginTimeout"),
                "loginTimeout should be absent when 0 (no timeout)");
    }

    @Test
    @DisplayName("F31: a positive loginTimeout is propagated into the connection Properties")
    void loginTimeoutPropagated() throws SQLException {
        SalesforceDataSource ds = new SalesforceDataSource();
        ds.setLoginTimeout(15);
        assertEquals("15", ds.buildProperties().getProperty("loginTimeout"));
    }
}
