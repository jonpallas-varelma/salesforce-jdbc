package com.varelma.salesforce.jdbc;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;

/**
 * Handles Salesforce OAuth authentication.
 * Supports:
 *  - JWT Bearer flow (server-to-server, no user interaction)
 *  - Username/Password flow (simple, for dev/test)
 *  - Client Credentials flow (server-to-server, no user credentials needed)
 *
 * After authentication, exposes accessToken and instanceUrl.
 */
public class SalesforceAuth {

    // Production login host is the safe default: defaulting to the sandbox host
    // (test.salesforce.com) risks sending production credentials to the wrong endpoint. This
    // matches SalesforceDataSource's default. Callers connect to a sandbox by passing an
    // explicit loginUrl property or a jdbc:salesforce:https://test.salesforce.com URL.
    private static final String DEFAULT_LOGIN_URL = "https://login.salesforce.com";
    private static final String TOKEN_PATH = "/services/oauth2/token";

    private final HttpClient httpClient;
    private final Properties config;

    private String accessToken;
    private String instanceUrl;
    private Instant tokenExpiry;

    public SalesforceAuth(Properties config, HttpClient httpClient) {
        this.config = config;
        this.httpClient = httpClient;
    }

    /**
     * Authenticate using the configured flow.
     * Checks for "authFlow" property: "jwt", "password", or "client_credentials" (default: "password").
     */
    public synchronized void authenticate() throws Exception {
        String flow = config.getProperty("authFlow", "password");
        switch (flow.toLowerCase(Locale.ROOT)) {
            case "jwt":
                authenticateJwt();
                break;
            case "client_credentials":
                authenticateClientCredentials();
                break;
            case "password":
            default:
                authenticatePassword();
                break;
        }
    }

    /** Force re-authentication (used by 401 retry logic). */
    public synchronized void refreshToken() throws Exception {
        authenticate();
    }

    // ─── JWT Bearer Flow ───────────────────────────────────────────────

    private void authenticateJwt() throws Exception {
        String clientId = requireProp("clientId");
        String username = requireProp("username");
        String privateKeyPem = requireProp("privateKey"); // PEM-encoded PKCS#8
        String loginUrl = config.getProperty("loginUrl", DEFAULT_LOGIN_URL);
        String audience = loginUrl;

        PrivateKey key = loadPrivateKey(privateKeyPem);

        long nowSec = Instant.now().getEpochSecond();
        long expSec = nowSec + 300; // 5 minutes

        String header = base64Url("{\"alg\":\"RS256\"}");
        // Escape each value: a clientId/username pulled from a vault/env/DataSource property
        // could contain a quote or backslash and would otherwise corrupt the claim JSON
        // (or inject extra claims) once base64url-encoded into the JWT.
        String claims = base64Url("{" +
                "\"iss\":\"" + JsonUtil.escapeJsonString(clientId) + "\"," +
                "\"sub\":\"" + JsonUtil.escapeJsonString(username) + "\"," +
                "\"aud\":\"" + JsonUtil.escapeJsonString(audience) + "\"," +
                "\"exp\":" + expSec +
                "}");

        String signingInput = header + "." + claims;
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key);
        sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sig.sign());

        String jwt = signingInput + "." + signature;

        String body = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(jwt, StandardCharsets.UTF_8);

        postToken(loginUrl + TOKEN_PATH, body);
    }

    private PrivateKey loadPrivateKey(String pem) throws Exception {
        // Strip PEM header/footer and whitespace
        String stripped = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] keyBytes = Base64.getDecoder().decode(stripped);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyBytes);
        return KeyFactory.getInstance("RSA").generatePrivate(spec);
    }

    // ─── Username/Password Flow ────────────────────────────────────────

    private void authenticatePassword() throws Exception {
        String clientId = requireProp("clientId");
        String clientSecret = requireProp("clientSecret");
        String username = requireProp("username");
        String password = requireProp("password");
        String securityToken = config.getProperty("securityToken", "");
        String loginUrl = config.getProperty("loginUrl", DEFAULT_LOGIN_URL);

        String body = "grant_type=password"
                + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)
                + "&username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password + securityToken, StandardCharsets.UTF_8);

        postToken(loginUrl + TOKEN_PATH, body);
    }

    // ─── Client Credentials Flow ────────────────────────────────────────

    private void authenticateClientCredentials() throws Exception {
        String clientId = requireProp("clientId");
        String clientSecret = requireProp("clientSecret");
        String loginUrl = config.getProperty("loginUrl", DEFAULT_LOGIN_URL);

        String body = "grant_type=client_credentials"
                + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);

        postToken(loginUrl + TOKEN_PATH, body);
    }

    // ─── Shared token exchange ─────────────────────────────────────────

    private void postToken(String tokenUrl, String formBody) throws Exception {
        // All flows transmit credentials/assertions here. Enforce HTTPS at this single
        // chokepoint so OAuth secrets are never sent over a plaintext connection, regardless
        // of which flow or loginUrl was configured.
        if (tokenUrl == null || !tokenUrl.regionMatches(true, 0, "https://", 0, 8)) {
            throw new SQLException("Refusing to send credentials to a non-HTTPS token endpoint: "
                    + tokenUrl);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(tokenUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new IOException("Auth failed (HTTP " + response.statusCode() + "): " + response.body());
        }

        // Simple JSON parsing (no external deps for MVP)
        String json = response.body();
        this.accessToken = JsonUtil.extractJsonValue(json, "access_token");
        this.instanceUrl = JsonUtil.extractJsonValue(json, "instance_url");

        // Validate that we got the required tokens
        if (this.accessToken == null || this.accessToken.isBlank()) {
            throw new IOException("Auth response missing access_token");
        }
        if (this.instanceUrl == null || this.instanceUrl.isBlank()) {
            throw new IOException("Auth response missing instance_url");
        }

        this.tokenExpiry = Instant.now().plusSeconds(7200); // SF tokens typically last ~2h
    }

    // ─── Token access ──────────────────────────────────────────────────

    public synchronized String getAccessToken() throws Exception {
        if (accessToken == null || Instant.now().isAfter(tokenExpiry)) {
            authenticate();
        }
        return accessToken;
    }

    public synchronized String getInstanceUrl() {
        return instanceUrl;
    }

    public synchronized boolean isAuthenticated() {
        return accessToken != null && Instant.now().isBefore(tokenExpiry);
    }

    // ─── Helpers ───────────────────────────────────────────────────────

    private String requireProp(String key) {
        String val = config.getProperty(key);
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException("Missing required property: " + key);
        }
        return val;
    }

    private static String base64Url(String json) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
