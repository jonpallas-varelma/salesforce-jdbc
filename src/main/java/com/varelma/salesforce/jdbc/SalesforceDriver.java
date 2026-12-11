package com.varelma.salesforce.jdbc;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * JDBC Driver implementation for Salesforce.
 * <p>
 * Automatically registers itself when the class is loaded via {@link DriverManager}.
 * </p>
 *
 * <h2>URL Format</h2>
 * <pre>
 *   jdbc:salesforce:&lt;login_url&gt;
 * </pre>
 * Example: {@code jdbc:salesforce:https://my.salesforce.com}
 * <p>
 * The host part is used as the OAuth login URL when no {@code loginUrl} property is set. The
 * forms {@code jdbc:salesforce:} and {@code jdbc:salesforce} (no host) are also accepted; the
 * login host then comes from the {@code loginUrl} property, or defaults to
 * {@code https://login.salesforce.com}.
 * </p>
 *
 * <h2>Supported Properties</h2>
 * The following properties can be passed via {@link DriverManager#getConnection(String, java.util.Properties)}:
 * <ul>
 *   <li>{@code authFlow} - Authentication flow: "password" (default), "jwt", or "client_credentials"</li>
 *   <li>{@code clientId} - OAuth client ID / consumer key (required for all flows)</li>
 *   <li>{@code clientSecret} - OAuth client secret (password and client_credentials flows)</li>
 *   <li>{@code username} - Salesforce username (password flow; also the JWT subject for jwt flow)</li>
 *   <li>{@code password} - Salesforce password (password flow)</li>
 *   <li>{@code securityToken} - Appended to the password when required (password flow)</li>
 *   <li>{@code privateKey} - PEM-encoded PKCS#8 RSA private key (required for jwt flow)</li>
 *   <li>{@code loginUrl} - OAuth login host, must be https (default: {@code https://login.salesforce.com}; use {@code https://test.salesforce.com} for sandboxes)</li>
 *   <li>{@code streaming} - Enable streaming mode for result sets ("true" or "false")</li>
 *   <li>{@code useBulkApi} - Use Bulk API 2.0 for bulk operations ("true" or "false")</li>
 *   <li>{@code bulkThreshold} - Row count threshold for using Bulk API (default: 200)</li>
 *   <li>{@code bulkPollIntervalMs} - Poll interval in milliseconds for Bulk API (default: 2000)</li>
 *   <li>{@code bulkMaxPollMs} - Ceiling in milliseconds on polling one Bulk API job (default: 300000)</li>
 *   <li>{@code loginTimeout} - Connect timeout in whole seconds for every HTTP request (default: none)</li>
 * </ul>
 *
 * <h2>Driver Registration</h2>
 * The driver is automatically registered when this class is first loaded. No explicit
 * registration call is required.
 *
 * <h2>Thread Safety</h2>
 * This driver is thread-safe, and so is each {@link Connection}. Individual
 * {@link java.sql.Statement} and {@link java.sql.ResultSet} instances are single-thread-use,
 * except that {@code close()} and {@code cancel()} may be called from another thread.
 *
 * @see SalesforceConnection
 * @see java.sql.Driver
 * @see java.sql.DriverManager
 */
public class SalesforceDriver implements Driver {
    static {
        try {
            java.sql.DriverManager.registerDriver(new SalesforceDriver());
        } catch (SQLException e) {
            System.err.println("Failed to register SalesforceDriver: " + e.getMessage());
        }
    }

    @Override
    public Connection connect(String url, java.util.Properties info) throws SQLException {
        // Per the JDBC contract, a Driver must return null (not throw, not connect) for a
        // URL it does not recognise, so DriverManager can offer the URL to the next driver.
        if (!acceptsURL(url)) {
            return null;
        }
        return new SalesforceConnection(url, info);
    }

    @Override
    public boolean acceptsURL(String url) throws SQLException {
        // Bare "jdbc:salesforce" (no host) is accepted for callers that pass loginUrl and
        // credentials entirely via properties — DBeaver stores exactly this form. Exact match
        // only, so "jdbc:salesforcex" still falls through to other drivers.
        return url != null && (url.equals("jdbc:salesforce") || url.startsWith("jdbc:salesforce:"));
    }

    @Override
    public java.sql.DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties info) throws SQLException {
        return new java.sql.DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() { return 0; }

    @Override
    public int getMinorVersion() { return 1; }

    @Override
    public boolean jdbcCompliant() { return false; }

    @Override
    public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException {
        throw new java.sql.SQLFeatureNotSupportedException();
    }
}
