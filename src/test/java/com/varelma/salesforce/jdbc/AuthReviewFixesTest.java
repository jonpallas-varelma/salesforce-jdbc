package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the June/July 2026 auth-group review fixes.
 *
 * Covers:
 *  - F12: VaultReader now decrypts AES-256-GCM {@code .enc} files and fails loudly
 *         (rather than silently returning null) when VAULT_KEY is missing.
 *  - F79: VaultReader parses credentials via the shared escape-aware JSON parser and
 *         reads files as UTF-8, so commas, escaped quotes, and non-ASCII characters survive.
 *  - F65: SalesforceAuth token-cache accessors are synchronized.
 *  - F45: SalesforceAuth authFlow selection is locale-independent (Locale.ROOT).
 */
@DisplayName("Auth Review Fixes")
class AuthReviewFixesTest {

    // ── VaultReader: encryption (F12) ────────────────────────────────────

    @Nested
    @DisplayName("VaultReader encryption (F12)")
    class Encryption {

        @Test
        @DisplayName("encrypt/decrypt round-trips an encrypted .enc vault")
        void encRoundTrip() throws IOException {
            String json = "{\"clientSecret\":\"s3cr,et\",\"password\":\"pässwörd\"}";
            byte[] blob = VaultReader.encrypt(json, "correct-horse");
            Path f = Files.createTempFile("vault", ".enc");
            try {
                Files.write(f, blob);
                VaultReader vr = VaultReader.load(f.toString(), "correct-horse");
                assertEquals("s3cr,et", vr.get("clientSecret"));
                assertEquals("pässwörd", vr.get("password"));
            } finally {
                Files.deleteIfExists(f);
            }
        }

        @Test
        @DisplayName(".enc vault without a key fails loudly instead of returning nulls")
        void encRequiresKey() throws IOException {
            byte[] blob = VaultReader.encrypt("{\"clientSecret\":\"x\"}", "k");
            Path f = Files.createTempFile("vault", ".enc");
            try {
                Files.write(f, blob);
                IOException ex = assertThrows(IOException.class,
                        () -> VaultReader.load(f.toString(), null));
                assertTrue(ex.getMessage().contains("VAULT_KEY"),
                        "message should mention VAULT_KEY: " + ex.getMessage());
            } finally {
                Files.deleteIfExists(f);
            }
        }

        @Test
        @DisplayName("wrong key fails GCM authentication rather than mis-parsing")
        void wrongKeyFails() throws IOException {
            byte[] blob = VaultReader.encrypt("{\"clientSecret\":\"x\"}", "right");
            Path f = Files.createTempFile("vault", ".enc");
            try {
                Files.write(f, blob);
                assertThrows(IOException.class, () -> VaultReader.load(f.toString(), "wrong"));
            } finally {
                Files.deleteIfExists(f);
            }
        }

        @Test
        @DisplayName("truncated .enc blob is rejected")
        void shortBlobRejected() throws IOException {
            Path f = Files.createTempFile("vault", ".enc");
            try {
                Files.write(f, new byte[]{1, 2, 3});
                assertThrows(IOException.class, () -> VaultReader.load(f.toString(), "k"));
            } finally {
                Files.deleteIfExists(f);
            }
        }
    }

    // ── VaultReader: robust parsing (F79) ────────────────────────────────

    @Nested
    @DisplayName("VaultReader parsing (F79)")
    class Parsing {

        private VaultReader loadPlain(String json) throws IOException {
            Path f = Files.createTempFile("vault", ".json");
            Files.write(f, json.getBytes(StandardCharsets.UTF_8));
            try {
                return VaultReader.load(f.toString(), null);
            } finally {
                Files.deleteIfExists(f);
            }
        }

        @Test
        @DisplayName("value containing a comma is not truncated")
        void commaInValue() throws IOException {
            VaultReader vr = loadPlain("{\"clientSecret\":\"abc,def\",\"username\":\"u\"}");
            assertEquals("abc,def", vr.get("clientSecret"));
            assertEquals("u", vr.get("username"));
            assertNull(vr.get("def"), "no bogus entry from split on comma");
        }

        @Test
        @DisplayName("escaped quotes and backslashes are unescaped")
        void escapesUnescaped() throws IOException {
            VaultReader vr = loadPlain("{\"note\":\"a \\\"quoted\\\" c:\\\\path\"}");
            assertEquals("a \"quoted\" c:\\path", vr.get("note"));
        }

        @Test
        @DisplayName("non-ASCII values are read as UTF-8")
        void utf8Value() throws IOException {
            VaultReader vr = loadPlain("{\"password\":\"pässwörd\"}");
            assertEquals("pässwörd", vr.get("password"));
        }

        @Test
        @DisplayName("missing file raises IOException")
        void missingFile() {
            assertThrows(IOException.class,
                    () -> VaultReader.load("/definitely/not/a/real/vault.json", null));
        }
    }

    // ── SalesforceAuth: thread-safety (F65) ──────────────────────────────

    @Nested
    @DisplayName("SalesforceAuth thread-safety (F65)")
    class ThreadSafety {

        private void assertSynchronized(String name, Class<?>... params) throws Exception {
            Method m = SalesforceAuth.class.getMethod(name, params);
            assertTrue(Modifier.isSynchronized(m.getModifiers()),
                    name + " must be synchronized");
        }

        @Test
        @DisplayName("token-cache accessors are synchronized")
        void accessorsSynchronized() throws Exception {
            assertSynchronized("getAccessToken");
            assertSynchronized("getInstanceUrl");
            assertSynchronized("isAuthenticated");
            assertSynchronized("authenticate");
            assertSynchronized("refreshToken");
        }
    }

    // ── SalesforceAuth: locale-independent flow selection (F45) ──────────

    @Nested
    @DisplayName("SalesforceAuth authFlow locale (F45)")
    class FlowLocale {

        @Test
        @DisplayName("uppercase CLIENT_CREDENTIALS resolves under a Turkish default locale")
        void turkishLocaleFlow() {
            Locale prior = Locale.getDefault();
            Locale.setDefault(new Locale("tr", "TR"));
            try {
                Properties config = new Properties();
                config.setProperty("authFlow", "CLIENT_CREDENTIALS");
                config.setProperty("clientId", "id");
                config.setProperty("clientSecret", "secret");
                // Non-HTTPS loginUrl makes the client-credentials flow fail at the HTTPS
                // guard (SQLException) *after* correctly selecting the branch. If the flow
                // string were lower-cased with the Turkish locale it would fall through to
                // the password flow and fail earlier with IllegalArgumentException about a
                // missing username/password.
                config.setProperty("loginUrl", "http://example.com");
                SalesforceAuth auth = new SalesforceAuth(config, HttpClient.newHttpClient());

                Exception ex = assertThrows(Exception.class, auth::authenticate);
                assertTrue(ex instanceof SQLException,
                        "expected client_credentials HTTPS guard (SQLException) but got "
                                + ex.getClass().getName() + ": " + ex.getMessage());
            } finally {
                Locale.setDefault(prior);
            }
        }
    }
}
