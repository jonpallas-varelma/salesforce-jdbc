package com.varelma.salesforce.jdbc;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * JDBC {@link DataSource} implementation for Salesforce.
 * <p>
 * Provides pool-friendly connection creation via JavaBean properties.
 * Works with HikariCP, C3P0, and other JDBC connection pool libraries.
 *
 * <h3>HikariCP example:</h3>
 * <pre>{@code
 * HikariConfig config = new HikariConfig();
 * config.setDataSourceClassName("com.varelma.salesforce.jdbc.SalesforceDataSource");
 * config.addDataSourceProperty("clientId", "...");
 * config.addDataSourceProperty("clientSecret", "...");
 * config.addDataSourceProperty("username", "...");
 * config.addDataSourceProperty("password", "...");
 * config.addDataSourceProperty("loginUrl", "https://login.salesforce.com");
 * HikariDataSource ds = new HikariDataSource(config);
 * }</pre>
 */
public class SalesforceDataSource implements DataSource {

    // ─── JavaBean properties (match SalesforceAuth / SalesforceConnection) ──

    private String clientId;
    private String clientSecret;
    private String username;
    private String password;
    private String securityToken = "";
    private String loginUrl = "https://login.salesforce.com";
    private String authFlow = "password";
    private String privateKey;
    private boolean streaming = false;
    private boolean useBulkApi = false;
    private int bulkThreshold = 200;
    private int bulkPollIntervalMs = 2000;

    // ─── DataSource state ───────────────────────────────────────────────

    private PrintWriter logWriter;
    private int loginTimeout = 0;

    // ─── Getters and setters ────────────────────────────────────────────

    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }

    public String getClientSecret() { return clientSecret; }
    public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public String getSecurityToken() { return securityToken; }
    public void setSecurityToken(String securityToken) { this.securityToken = securityToken; }

    public String getLoginUrl() { return loginUrl; }
    public void setLoginUrl(String loginUrl) { this.loginUrl = loginUrl; }

    public String getAuthFlow() { return authFlow; }
    public void setAuthFlow(String authFlow) { this.authFlow = authFlow; }

    public String getPrivateKey() { return privateKey; }
    public void setPrivateKey(String privateKey) { this.privateKey = privateKey; }

    public boolean isStreaming() { return streaming; }
    public void setStreaming(boolean streaming) { this.streaming = streaming; }

    public boolean isUseBulkApi() { return useBulkApi; }
    public void setUseBulkApi(boolean useBulkApi) { this.useBulkApi = useBulkApi; }

    public int getBulkThreshold() { return bulkThreshold; }
    public void setBulkThreshold(int bulkThreshold) { this.bulkThreshold = bulkThreshold; }

    public int getBulkPollIntervalMs() { return bulkPollIntervalMs; }
    public void setBulkPollIntervalMs(int bulkPollIntervalMs) { this.bulkPollIntervalMs = bulkPollIntervalMs; }

    // ─── DataSource implementation ──────────────────────────────────────

    @Override
    public Connection getConnection() throws SQLException {
        return new SalesforceConnection("jdbc:salesforce:", buildProperties());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Properties props = buildProperties();
        props.setProperty("username", username);
        props.setProperty("password", password);
        return new SalesforceConnection("jdbc:salesforce:", props);
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return logWriter;
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        this.logWriter = out;
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return loginTimeout;
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        this.loginTimeout = seconds;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("java.util.logging not supported");
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this);
    }

    // ─── Internal helpers ───────────────────────────────────────────────

    /**
     * Builds a Properties object from the JavaBean fields.
     * Only non-null values are included.
     */
    Properties buildProperties() {
        Properties props = new Properties();
        putIfNotNull(props, "clientId", clientId);
        putIfNotNull(props, "clientSecret", clientSecret);
        putIfNotNull(props, "username", username);
        putIfNotNull(props, "password", password);
        putIfNotNull(props, "securityToken", securityToken);
        putIfNotNull(props, "loginUrl", loginUrl);
        putIfNotNull(props, "authFlow", authFlow);
        putIfNotNull(props, "privateKey", privateKey);
        props.setProperty("streaming", String.valueOf(streaming));
        props.setProperty("useBulkApi", String.valueOf(useBulkApi));
        props.setProperty("bulkThreshold", String.valueOf(bulkThreshold));
        props.setProperty("bulkPollIntervalMs", String.valueOf(bulkPollIntervalMs));
        // Propagate the login timeout (seconds) so the connection can bound its auth/connect
        // phase. Only emitted when set (> 0); 0 means "no timeout" and needs no property.
        if (loginTimeout > 0) {
            props.setProperty("loginTimeout", String.valueOf(loginTimeout));
        }
        return props;
    }

    private static void putIfNotNull(Properties props, String key, String value) {
        if (value != null) {
            props.setProperty(key, value);
        }
    }
}
