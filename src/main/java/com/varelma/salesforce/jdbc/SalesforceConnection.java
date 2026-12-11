package com.varelma.salesforce.jdbc;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.zip.GZIPInputStream;
// SalesforceConstants is in the same package

/**
 * JDBC Connection implementation for Salesforce.
 * <p>
 * Manages authentication, HTTP communication with Salesforce REST API, and creates
 * JDBC Statement objects. Enforces HTTPS for all connections.
 * </p>
 *
 * <h2>Authentication</h2>
 * Upon construction, this connection authenticates using the provided properties:
 * <ul>
 *   <li>For username-password flow: requires {@code username}, {@code password},
 *       {@code clientId}, and {@code clientSecret}</li>
 *   <li>For JWT flow: requires {@code clientId}, {@code username}, and {@code privateKey}
 *       (PEM-encoded PKCS#8)</li>
 *   <li>For client-credentials flow: requires {@code clientId} and {@code clientSecret}</li>
 * </ul>
 * Tokens are automatically refreshed on 401 responses.
 *
 * <h2>HTTP Communication</h2>
 * All HTTP requests through {@link #sendRequest(HttpRequest.Builder)} include:
 * <ul>
 *   <li>Authorization Bearer token header</li>
 *   <li>Accept-Encoding: gzip for automatic decompression</li>
 *   <li>Automatic token refresh on 401 Unauthorized</li>
 * </ul>
 *
 * <h2>HTTPS Enforcement</h2>
 * The instance URL is validated to use HTTPS protocol. Non-HTTPS connections are rejected
 * during initialization.
 *
 * <h2>Metadata Caching</h2>
 * Database metadata is cached after the first call to {@link #getMetaData()}.
 *
 * <h2>Thread Safety</h2>
 * This connection object is thread-safe: connection pools call {@code isValid()}/
 * {@code close()}/{@code abort()} from maintenance threads while application threads use the
 * connection, and GUI tools share one connection across UI and background metadata threads.
 * Statements and ResultSets it creates are single-thread-use objects, except that their
 * {@code close()} (including the cascade from this connection's {@code close()}) is safe from
 * any thread. HTTP communication is safe for concurrent requests via the underlying
 * {@link java.net.http.HttpClient}.
 *
 * @see SalesforceDriver
 * @see SalesforceAuth
 * @see java.sql.Connection
 */
public class SalesforceConnection implements Connection {

    private final String url;
    private final Properties info;
    // volatile: abort(Executor) may be invoked from a different thread than the one using the
    // Connection (per the JDBC spec), and close()/isClosed() must observe each other's writes.
    private volatile boolean closed = false;
    // Serializes the closed=true transition so two concurrent close() calls cannot both run
    // the cleanup body. Readers of 'closed' stay lock-free via the volatile.
    private final Object closeLock = new Object();
    private final HttpClient httpClient;
    // final: safely published with the connection object itself, which pools hand across threads.
    private final SalesforceAuth auth;
    private SalesforceMetaData cachedMetaData; // lazily created; guarded by synchronized getMetaData()
    // Child statements created by this connection; closed when the connection is closed so their
    // ResultSets are released (JDBC contract: closing a Connection releases its JDBC resources).
    private final List<Statement> statements = Collections.synchronizedList(new ArrayList<>());
    // Optional per-request network timeout in milliseconds (0 = no timeout). Set via setNetworkTimeout.
    private volatile int networkTimeoutMs = 0;

    /** Result of an HTTP request: status code + decoded body string. */
    public record HttpResult(int statusCode, String body) {}

    /**
     * Creates a new Salesforce connection and authenticates immediately.
     * <p>
     * The connection validates that the instance URL uses HTTPS protocol. Non-HTTPS
     * connections are rejected to ensure security.
     * </p>
     *
     * @param url the JDBC URL (e.g., "jdbc:salesforce:https://my.salesforce.com")
     * @param info connection properties including authentication credentials
     * @throws SQLException if authentication fails or instance URL does not use HTTPS
     */
    public SalesforceConnection(String url, Properties info) throws SQLException {
        this.url = url;
        // The documented URL format is jdbc:salesforce:<host>. Honour that host as the OAuth
        // login URL when the caller didn't pass an explicit loginUrl property, so the host in
        // the JDBC URL is actually used (previously it was stored and ignored). A defensive
        // copy avoids mutating the caller's Properties.
        Properties effective = info;
        if (url != null && url.startsWith("jdbc:salesforce:")
                && (info == null || info.getProperty("loginUrl") == null)) {
            String host = url.substring("jdbc:salesforce:".length());
            if (!host.isEmpty()) {
                // Honour the host as the OAuth login URL. Accept the scheme case-insensitively to
                // match postToken()'s HTTPS check. A non-usable host is a hard error rather than a
                // silent fall-back to the production login host, which would transmit the caller's
                // credentials to a different endpoint than the one written in the JDBC URL.
                if (!host.regionMatches(true, 0, "https://", 0, 8)) {
                    throw new SQLException("JDBC URL host must start with https:// : " + host);
                }
                effective = new Properties();
                if (info != null) effective.putAll(info);
                effective.setProperty("loginUrl", host);
            }
        }
        this.info = effective;
        HttpClient.Builder clientBuilder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2);
        // Apply the login/connect timeout (seconds) when provided so authentication against an
        // unresponsive login host cannot block indefinitely (e.g. inside a pool's adder thread).
        String loginTimeoutProp = effective == null ? null : effective.getProperty("loginTimeout");
        if (loginTimeoutProp != null) {
            try {
                int secs = Integer.parseInt(loginTimeoutProp.trim());
                if (secs > 0) {
                    clientBuilder.connectTimeout(Duration.ofSeconds(secs));
                }
            } catch (NumberFormatException ignore) {
                // Leave the default (no connect timeout) if the value isn't a valid integer.
            }
        }
        this.httpClient = clientBuilder.build();
        try {
            this.auth = new SalesforceAuth(effective, httpClient);
            this.auth.authenticate();
            // HTTPS enforcement: validate instance URL starts with https://
            String instanceUrl = auth.getInstanceUrl();
            if (instanceUrl == null || !instanceUrl.startsWith("https://")) {
                throw new SQLException("Instance URL must use HTTPS protocol");
            }
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to authenticate: " + e.getMessage(), e);
        }
    }

    public SalesforceAuth getAuth() { return auth; }
    public String getInstanceUrl() { return auth.getInstanceUrl(); }
    public HttpClient getHttpClient() { return httpClient; }

    /** Returns a connection property value, or null if not set. */
    public String getProperty(String key) { return info.getProperty(key); }

    /** Helper method to check if connection is open. */
    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("Connection is closed");
        }
    }

    /**
     * Centralized HTTP request method.
     * - Adds Authorization: Bearer header
     * - Adds Accept-Encoding: gzip header
     * - Handles gzip decompression
     * - Retries once on 401 after refreshing the auth token
     *
     * Callers should prepare the builder with URI, method, body, and any
     * custom headers (e.g. Content-Type). This method adds auth and encoding.
     */
    public HttpResult sendRequest(HttpRequest.Builder requestBuilder) throws SQLException {
        checkOpen();
        try {
            String token = auth.getAccessToken();
            requestBuilder.setHeader("Authorization", "Bearer " + token);
            requestBuilder.setHeader("Accept-Encoding", "gzip");
            if (networkTimeoutMs > 0) {
                requestBuilder.timeout(Duration.ofMillis(networkTimeoutMs));
            }
            HttpRequest request = requestBuilder.build();

            HttpResponse<InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());

            // On 401, refresh token and retry once
            if (response.statusCode() == 401) {
                response.body().close();
                auth.refreshToken();
                token = auth.getAccessToken();
                requestBuilder.setHeader("Authorization", "Bearer " + token);
                HttpRequest retryRequest = requestBuilder.build();
                response = httpClient.send(retryRequest,
                        HttpResponse.BodyHandlers.ofInputStream());
            }

            String body = decodeResponse(response);
            return new HttpResult(response.statusCode(), body);

        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            // A close() from another thread (pool evictor) can shut the HttpClient down while a
            // request is in flight; report the canonical condition instead of the raw client
            // shutdown error the send then fails with.
            if (closed) {
                throw new SQLException("Connection is closed", e);
            }
            throw new SQLException("HTTP request failed: " + e.getMessage(), e);
        }
    }

    /** Decode an HTTP response body, handling gzip if needed. */
    private String decodeResponse(HttpResponse<InputStream> response) throws IOException {
        // try-with-resources guarantees the body stream (and any gzip wrapper) is closed on
        // every request. Previously neither was closed, leaking a stream/file handle per call.
        String encoding = response.headers().firstValue("Content-Encoding").orElse("");
        try (InputStream raw = response.body();
             InputStream is = "gzip".equalsIgnoreCase(encoding) ? new GZIPInputStream(raw) : raw) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Override public void close() throws SQLException {
        // Atomic check-then-act: concurrent closers (app thread + pool maintenance, or a racing
        // abort()) must not run the cleanup body twice. Flipping the flag first means
        // checkOpen() rejects further use immediately; auth/cachedMetaData are left for GC
        // (nulling them could NPE another thread racing with abort()).
        synchronized (closeLock) {
            if (closed) return;
            closed = true;
        }
        releaseResources();
    }

    /**
     * Releases the connection's child statements (and thereby their ResultSets) and shuts the
     * per-connection HttpClient down so its selector thread and idle TLS sockets are not leaked
     * for the lifetime of the (now unreachable) object. Runs exactly once — callers reach this
     * only by winning the guarded closed transition.
     */
    private void releaseResources() {
        Statement[] toClose;
        synchronized (statements) {
            toClose = statements.toArray(new Statement[0]);
            statements.clear();
        }
        for (Statement s : toClose) {
            try { s.close(); } catch (SQLException ignore) { /* best-effort cleanup */ }
        }
        // HttpClient gained shutdown APIs in Java 21 (when it also became AutoCloseable). Use
        // shutdownNow() reflectively (this code compiles at --release 17): it releases the
        // selector thread and sockets WITHOUT AutoCloseable.close()'s unbounded wait for
        // in-flight exchanges — a pool evictor closing this connection must never block behind
        // an app thread's (possibly hung) request. That request fails promptly instead, and
        // sendRequest reports it as "Connection is closed". On pre-21 runtimes there is no
        // shutdown API; the client is reclaimed by GC as before.
        try {
            HttpClient.class.getMethod("shutdownNow").invoke(httpClient);
        } catch (ReflectiveOperationException | RuntimeException ignore) {
            // best-effort
        }
    }
    @Override public boolean isClosed() throws SQLException { return closed; }
    @Override public Statement createStatement() throws SQLException { return track(new SalesforceStatement(this)); }
    @Override public PreparedStatement prepareStatement(String sql) throws SQLException {
        return track(new SalesforcePreparedStatement(this, sql));
    }
    @Override public CallableStatement prepareCall(String sql) throws SQLException { return track(new SalesforceCallableStatement(this, sql)); }
    @Override public String nativeSQL(String sql) throws SQLException { return sql; }
    @Override public void setAutoCommit(boolean autoCommit) throws SQLException {
        checkOpen();
        // Transactions are not supported (DatabaseMetaData.supportsTransactions() == false). The
        // driver cannot disable auto-commit, so honestly reject the request rather than silently
        // ignore it and let the caller believe DML is transactional.
        if (!autoCommit) {
            throw new SQLException("Transactions are not supported; auto-commit cannot be disabled");
        }
    }
    @Override public boolean getAutoCommit() throws SQLException { checkOpen(); return true; }
    @Override public void commit() throws SQLException {
        checkOpen();
        throw new SQLException("commit() cannot be called while in auto-commit mode");
    }
    @Override public void rollback() throws SQLException {
        checkOpen();
        throw new SQLException("rollback() cannot be called while in auto-commit mode");
    }
    @Override public void setReadOnly(boolean readOnly) throws SQLException {}
    @Override public boolean isReadOnly() throws SQLException { return false; }
    @Override public void setCatalog(String catalog) throws SQLException {}
    @Override public String getCatalog() throws SQLException { return null; }
    @Override public void setTransactionIsolation(int level) throws SQLException {}
    @Override public int getTransactionIsolation() throws SQLException { return Connection.TRANSACTION_NONE; }
    @Override public SQLWarning getWarnings() throws SQLException { return null; }
    @Override public void clearWarnings() throws SQLException {}
    @Override public Statement createStatement(int t, int c) throws SQLException { return track(new SalesforceStatement(this)); }
    @Override public PreparedStatement prepareStatement(String sql, int t, int c) throws SQLException { return track(new SalesforcePreparedStatement(this, sql)); }
    @Override public CallableStatement prepareCall(String sql, int t, int c) throws SQLException { return track(new SalesforceCallableStatement(this, sql)); }
    @Override public Map<String, Class<?>> getTypeMap() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setTypeMap(Map<String, Class<?>> map) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setHoldability(int holdability) throws SQLException {}
    @Override public int getHoldability() throws SQLException { return ResultSet.HOLD_CURSORS_OVER_COMMIT; }
    @Override public Savepoint setSavepoint() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Savepoint setSavepoint(String name) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void rollback(Savepoint sp) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void releaseSavepoint(Savepoint sp) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Statement createStatement(int t, int c, int h) throws SQLException { return track(new SalesforceStatement(this)); }
    @Override public PreparedStatement prepareStatement(String sql, int t, int c, int h) throws SQLException { return track(new SalesforcePreparedStatement(this, sql)); }
    @Override public CallableStatement prepareCall(String sql, int t, int c, int h) throws SQLException { return track(new SalesforceCallableStatement(this, sql)); }
    @Override public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException { return track(new SalesforcePreparedStatement(this, sql)); }
    @Override public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException { return track(new SalesforcePreparedStatement(this, sql)); }
    @Override public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException { return track(new SalesforcePreparedStatement(this, sql)); }
    @Override public Clob createClob() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Blob createBlob() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public NClob createNClob() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public SQLXML createSQLXML() throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public boolean isValid(int timeout) throws SQLException {
        // JDBC spec: a negative timeout is illegal and must raise SQLException.
        if (timeout < 0) {
            throw new SQLException("Timeout value must not be negative: " + timeout);
        }
        if (closed || auth == null) return false;
        try {
            // Lightweight ping: GET /services/data/{version}/limits. Per the spec, timeout == 0
            // means "validate with no timeout applied" (not "skip validation"), so the ping runs
            // in every case; a positive timeout bounds the request.
            String instanceUrl = auth.getInstanceUrl();
            if (instanceUrl == null || instanceUrl.isBlank()) {
                return false;
            }
            String limitsUrl = instanceUrl + "/services/data/" + SalesforceConstants.API_VERSION + "/limits";
            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(limitsUrl))
                    .GET();
            if (timeout > 0) {
                req.timeout(Duration.ofSeconds(timeout));
            }
            HttpResult result = sendRequest(req);
            return result.statusCode() == 200;
        } catch (Exception e) {
            // Includes HttpTimeoutException wrapped by sendRequest: a connection that cannot be
            // validated within the timeout is reported invalid rather than blocking the caller.
            return false;
        }
    }
    @Override public void setClientInfo(String name, String value) throws SQLClientInfoException {}
    @Override public void setClientInfo(Properties properties) throws SQLClientInfoException {}
    @Override public String getClientInfo(String name) throws SQLException { return null; }
    @Override public Properties getClientInfo() throws SQLException { return new Properties(); }
    @Override public Array createArrayOf(String typeName, Object[] elements) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public Struct createStruct(String typeName, Object[] attributes) throws SQLException { throw new SQLFeatureNotSupportedException(); }
    @Override public void setSchema(String schema) throws SQLException {}
    @Override public String getSchema() throws SQLException { return null; }
    @Override public void abort(Executor executor) throws SQLException {
        // Per JDBC: abort() may be called from any thread on a possibly-hung connection, must
        // reject a null executor, and releases resources via the executor. It goes through the
        // same guarded transition as close(), so the cleanup body runs exactly once between
        // the two; the flag flips here (aborting marks the connection closed immediately) and
        // only the resource release is deferred to the executor.
        if (executor == null) {
            throw new SQLException("Executor must not be null");
        }
        synchronized (closeLock) {
            if (closed) return;
            closed = true;
        }
        executor.execute(this::releaseResources);
    }
    @Override public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
        checkOpen();
        if (milliseconds < 0) {
            throw new SQLException("Network timeout must not be negative: " + milliseconds);
        }
        this.networkTimeoutMs = milliseconds;
    }
    @Override public int getNetworkTimeout() throws SQLException { return networkTimeoutMs; }
    @Override public synchronized DatabaseMetaData getMetaData() throws SQLException {
        // Synchronized: DatabaseMetaData is requested concurrently (GUI metadata threads plus
        // statement execute paths), and exactly one instance must ever exist per connection —
        // duplicates would each carry their own describe caches, silently defeating caching and
        // letting DDL invalidation miss the instance another thread still holds.
        if (cachedMetaData == null) {
            cachedMetaData = new SalesforceMetaData(this);
        }
        return cachedMetaData;
    }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Not a wrapper for " + iface.getName());
    }
    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return iface.isInstance(this); }

    /**
     * Registers a freshly created child statement so it can be closed when the connection closes.
     * The closed check happens under the statements monitor so a statement can never slip past a
     * concurrent close(): either it registers before the drain (and the drain closes it), or it
     * observes closed == true here (close() flips the volatile before draining under this same
     * monitor) and is rejected instead of escaping the cascade.
     */
    private <S extends Statement> S track(S stmt) throws SQLException {
        synchronized (statements) {
            if (!closed) {
                statements.add(stmt);
                return stmt;
            }
        }
        try { stmt.close(); } catch (SQLException ignore) { /* best effort */ }
        throw new SQLException("Connection is closed");
    }

    /**
     * Removes a child statement from the tracking list when it is closed on its own, so a long-lived
     * pooled connection does not retain every statement it ever created (which would leak until the
     * connection itself closed). Called from {@link SalesforceStatement#close()}. Uses identity
     * removal to avoid relying on Statement.equals.
     */
    void untrack(Statement stmt) {
        synchronized (statements) {
            for (int i = statements.size() - 1; i >= 0; i--) {
                if (statements.get(i) == stmt) {
                    statements.remove(i);
                    return;
                }
            }
        }
    }
}
