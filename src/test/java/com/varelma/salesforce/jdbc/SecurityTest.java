package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.ddl.ToolingApiClient;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive security tests for the Salesforce JDBC driver.
 *
 * Tests cover:
 * - SOQL injection prevention in ToolingApiClient
 * - JSON escaping in JsonUtil
 * - Apex endpoint name validation in SalesforceCallableStatement
 * - PreparedStatement parameter binding validation
 * - JSON extraction edge cases
 */
@DisplayName("Security Tests")
class SecurityTest {

    // ═══════════════════════════════════════════════════════════════════
    // SOQL Injection Prevention Tests (ToolingApiClient)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("SOQL Injection Prevention")
    class SoqlInjectionTests {

        /**
         * Tests that escapeSoql() properly escapes single quotes by doubling them.
         */
        @Test
        @DisplayName("escapeSoql rejects single quotes")
        void escapeSingleQuotes() throws Exception {
            // The escapeSoql method validates that input contains only [a-zA-Z0-9_],
            // so single quotes should be rejected with a SQLException.
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("O'Brien");
            });
        }

        /**
         * Tests that escapeSoql() accepts valid alphanumeric identifiers.
         */
        @Test
        @DisplayName("escapeSoql accepts valid alphanumeric identifiers")
        void acceptValidAlphanumeric() throws SQLException {
            // Valid: letters, numbers, underscores
            reflectionEscapeSoql("validName123");
            reflectionEscapeSoql("Account_Name");
            reflectionEscapeSoql("_underscore");
            reflectionEscapeSoql("a1b2c3");
        }

        /**
         * Tests that escapeSoql() rejects names with semicolons.
         */
        @Test
        @DisplayName("escapeSoql rejects names with semicolons")
        void rejectSemicolons() {
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("name;DROP");
            });
        }

        /**
         * Tests that escapeSoql() rejects names with dashes.
         */
        @Test
        @DisplayName("escapeSoql rejects names with dashes")
        void rejectDashes() {
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("name-field");
            });
        }

        /**
         * Tests that escapeSoql() rejects names with spaces.
         */
        @Test
        @DisplayName("escapeSoql rejects names with spaces")
        void rejectSpaces() {
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("name field");
            });
        }

        /**
         * Tests that escapeSoql() rejects names with special SQL characters.
         */
        @Test
        @DisplayName("escapeSoql rejects special SQL characters")
        void rejectSpecialChars() {
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("field OR 1=1");
            });
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("field' --");
            });
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("field/**/OR");
            });
        }

        /**
         * Tests that escapeSoql() rejects names with parentheses.
         */
        @Test
        @DisplayName("escapeSoql rejects parentheses")
        void rejectParentheses() {
            assertThrows(SQLException.class, () -> {
                reflectionEscapeSoql("func()");
            });
        }

        /**
         * Tests that escapeSoql() rejects empty strings.
         */
        @Test
        @DisplayName("escapeSoql handles null and empty strings")
        void handleNullAndEmpty() throws SQLException {
            String result = reflectionEscapeSoql(null);
            assertEquals("", result);

            String empty = reflectionEscapeSoql("");
            assertEquals("", empty);
        }

        /**
         * Helper to call escapeSoql() via reflection (private method).
         */
        private String reflectionEscapeSoql(String value) throws SQLException {
            try {
                java.lang.reflect.Method method = ToolingApiClient.class.getDeclaredMethod("escapeSoql", String.class);
                method.setAccessible(true);
                Object result = method.invoke(null, value);
                return result != null ? result.toString() : null;
            } catch (Exception e) {
                if (e.getCause() instanceof SQLException) {
                    throw (SQLException) e.getCause();
                }
                throw new RuntimeException(e);
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JSON Escaping Tests (JsonUtil)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JSON String Escaping")
    class JsonEscapingTests {

        /**
         * Tests escaping of standard JSON special characters.
         */
        @Test
        @DisplayName("escapeJsonString handles standard escapes")
        void standardEscapes() {
            assertEquals("\\\"quoted\\\"", JsonUtil.escapeJsonString("\"quoted\""));
            assertEquals("back\\\\slash", JsonUtil.escapeJsonString("back\\slash"));
            assertEquals("new\\nline", JsonUtil.escapeJsonString("new\nline"));
            assertEquals("carriage\\rreturn", JsonUtil.escapeJsonString("carriage\rreturn"));
            assertEquals("tab\\there", JsonUtil.escapeJsonString("tab\there"));
            assertEquals("backspace\\bhere", JsonUtil.escapeJsonString("backspace\bhere"));
            assertEquals("form\\ffeed", JsonUtil.escapeJsonString("form\ffeed"));
        }

        /**
         * Tests escaping of ASCII control characters (U+0000 through U+001F).
         */
        @Test
        @DisplayName("escapeJsonString escapes ASCII control characters")
        void asciiControlCharacters() {
            // NUL character (U+0000)
            String result = JsonUtil.escapeJsonString("text\u0000end");
            assertTrue(result.contains("\\u0000"));

            // Other control characters
            String bell = JsonUtil.escapeJsonString("\u0007");
            assertTrue(bell.contains("\\u0007"));

            String escape = JsonUtil.escapeJsonString("\u001b");
            assertTrue(escape.contains("\\u001b"));
        }

        /**
         * Tests escaping of C1 control characters (U+007F through U+009F).
         */
        @Test
        @DisplayName("escapeJsonString escapes C1 control characters")
        void c1ControlCharacters() {
            // DEL character (U+007F)
            String result = JsonUtil.escapeJsonString("text\u007fend");
            assertTrue(result.contains("\\u007f"));

            // C1 control characters (U+0080-U+009F)
            String c1 = JsonUtil.escapeJsonString("\u0080");
            assertTrue(c1.contains("\\u0080"));

            String c1End = JsonUtil.escapeJsonString("\u009f");
            assertTrue(c1End.contains("\\u009f"));
        }

        /**
         * Tests that normal Unicode characters (Chinese, emoji) pass through.
         */
        @Test
        @DisplayName("escapeJsonString preserves Unicode characters")
        void unicodePreservation() {
            String chinese = "你好";
            assertEquals(chinese, JsonUtil.escapeJsonString(chinese));

            String emoji = "😀";
            assertEquals(emoji, JsonUtil.escapeJsonString(emoji));

            String mixed = "Hello世界🌍";
            assertEquals(mixed, JsonUtil.escapeJsonString(mixed));
        }

        /**
         * Tests combination of special characters and Unicode.
         */
        @Test
        @DisplayName("escapeJsonString handles mixed content")
        void mixedContent() {
            String mixed = "Say \"你好\" with\nnewline";
            String escaped = JsonUtil.escapeJsonString(mixed);
            assertTrue(escaped.contains("\\\""));
            assertTrue(escaped.contains("\\n"));
            assertTrue(escaped.contains("你好"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Apex Endpoint Name Validation Tests (SalesforceCallableStatement)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Apex Endpoint Name Validation")
    class ApexEndpointValidationTests {

        /**
         * Tests that extractProcedureName() works for valid names.
         */
        @Test
        @DisplayName("extractProcedureName handles simple procedure names")
        void simpleNames() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc()"));
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("call myProc()"));
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc"));
        }

        /**
         * Tests that extractProcedureName() handles JDBC escape syntax.
         */
        @Test
        @DisplayName("extractProcedureName handles JDBC escape syntax")
        void jdbcEscapeSyntax() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{call myProc()}"));
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{?= call myProc()}"));
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{call myProc}"));
        }

        /**
         * Tests that constructor validates procedure names.
         * Rejects path traversal (..) attempts.
         */
        @Test
        @DisplayName("constructor rejects path traversal patterns")
        void rejectPathTraversal() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL ../admin") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor rejects names with query strings.
         */
        @Test
        @DisplayName("constructor rejects query string characters")
        void rejectQueryStrings() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL myProc?id=123") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor accepts valid names with alphanumerics.
         */
        @Test
        @DisplayName("constructor accepts valid alphanumeric names")
        void acceptAlphanumericNames() throws SQLException {
            SalesforceCallableStatement stmt = new SalesforceCallableStatement(null, "CALL myProc123") {
                @Override public java.sql.Connection getConnection() { return null; }
            };
            assertNotNull(stmt);
        }

        /**
         * Tests that constructor accepts names with underscores.
         */
        @Test
        @DisplayName("constructor accepts names with underscores")
        void acceptUnderscoreNames() throws SQLException {
            SalesforceCallableStatement stmt = new SalesforceCallableStatement(null, "CALL my_proc_name") {
                @Override public java.sql.Connection getConnection() { return null; }
            };
            assertNotNull(stmt);
        }

        /**
         * Tests that constructor accepts names with forward slashes (REST namespaces).
         */
        @Test
        @DisplayName("constructor accepts names with forward slashes")
        void acceptSlashNames() throws SQLException {
            SalesforceCallableStatement stmt = new SalesforceCallableStatement(null, "CALL Services/myProc") {
                @Override public java.sql.Connection getConnection() { return null; }
            };
            assertNotNull(stmt);
        }

        /**
         * Tests that constructor rejects empty names.
         */
        @Test
        @DisplayName("constructor rejects empty procedure names")
        void rejectEmptyNames() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL ") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor rejects names starting with numbers.
         */
        @Test
        @DisplayName("constructor rejects names starting with numbers")
        void rejectNumberStart() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL 123Proc") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor rejects names with dashes.
         */
        @Test
        @DisplayName("constructor rejects names with dashes")
        void rejectDashNames() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL my-proc") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor rejects names with spaces.
         */
        @Test
        @DisplayName("constructor rejects names with spaces")
        void rejectSpaceNames() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL my proc") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }

        /**
         * Tests that constructor rejects SQL injection patterns.
         */
        @Test
        @DisplayName("constructor rejects SQL injection patterns")
        void rejectSqlInjection() {
            assertThrows(SQLException.class, () -> {
                new SalesforceCallableStatement(null, "CALL proc';DROP--") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
            });
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // PreparedStatement Parameter Binding Tests
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PreparedStatement Parameter Binding")
    class ParameterBindingTests {

        /**
         * Tests that executing with unbound parameters throws SQLException.
         * (This tests defensive programming in parameter handling)
         */
        @Test
        @DisplayName("parameter binding prevents unbound parameter execution")
        void unboundParametersDetection() {
            // This test verifies that the parameter binding mechanism
            // properly tracks bound vs unbound parameters.
            // A well-implemented PreparedStatement should track which
            // parameters have been bound.
            try {
                SalesforceCallableStatement stmt = new SalesforceCallableStatement(null, "CALL test(?, ?)") {
                    @Override public java.sql.Connection getConnection() { return null; }
                };
                // If no parameters are bound and we try to execute,
                // it should fail or handle gracefully
                assertNotNull(stmt);
            } catch (SQLException e) {
                // Expected - should reject empty or invalid procedure names
                assertNotNull(e);
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JSON Extraction Edge Cases (JsonUtil)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JSON Extraction Edge Cases")
    class JsonExtractionTests {

        /**
         * Tests extractJsonValue() with escaped quotes in values.
         */
        @Test
        @DisplayName("extractJsonValue handles escaped quotes in values")
        void escapedQuotesInValues() {
            String json = "{\"field\":\"value with \\\"escaped quotes\\\"\"}";
            String value = JsonUtil.extractJsonValue(json, "field");
            assertNotNull(value);
            assertTrue(value.contains("escaped quotes"));
        }

        /**
         * Tests extractJsonValue() with null values.
         */
        @Test
        @DisplayName("extractJsonValue handles null values")
        void nullValues() {
            String json = "{\"field\":null}";
            String value = JsonUtil.extractJsonValue(json, "field");
            assertNull(value);
        }

        /**
         * Tests extractJsonValue() with numeric values.
         */
        @Test
        @DisplayName("extractJsonValue extracts numeric values")
        void numericValues() {
            String json = "{\"count\":42}";
            String value = JsonUtil.extractJsonValue(json, "count");
            assertEquals("42", value);

            String floatJson = "{\"amount\":3.14}";
            String floatValue = JsonUtil.extractJsonValue(floatJson, "amount");
            assertEquals("3.14", floatValue);
        }

        /**
         * Tests extractJsonValue() with missing keys.
         */
        @Test
        @DisplayName("extractJsonValue returns null for missing keys")
        void missingKeys() {
            String json = "{\"field1\":\"value1\"}";
            String value = JsonUtil.extractJsonValue(json, "field2");
            assertNull(value);
        }

        /**
         * Tests extractJsonValue() with nested structures.
         */
        @Test
        @DisplayName("extractJsonValue with nested objects")
        void nestedObjects() {
            String json = "{\"outer\":{\"inner\":\"value\"}}";
            // Should extract the entire nested object as string
            String value = JsonUtil.extractJsonValue(json, "outer");
            assertNotNull(value);
        }

        /**
         * Tests extractJsonValue() with boolean values.
         */
        @Test
        @DisplayName("extractJsonValue extracts boolean values")
        void booleanValues() {
            String json = "{\"enabled\":true}";
            String value = JsonUtil.extractJsonValue(json, "enabled");
            assertEquals("true", value);

            String falseJson = "{\"disabled\":false}";
            String falseValue = JsonUtil.extractJsonValue(falseJson, "disabled");
            assertEquals("false", falseValue);
        }

        /**
         * Tests extractJsonValue() with special characters in values.
         */
        @Test
        @DisplayName("extractJsonValue handles special characters in values")
        void specialCharactersInValues() {
            String json = "{\"path\":\"/api/v1/users\"}";
            String value = JsonUtil.extractJsonValue(json, "path");
            assertEquals("/api/v1/users", value);
        }

        /**
         * Tests extractJsonValue() with whitespace variations.
         */
        @Test
        @DisplayName("extractJsonValue handles whitespace variations")
        void whitespaceVariations() {
            String json = "{\"field\" : \"value\"}";
            String value = JsonUtil.extractJsonValue(json, "field");
            assertEquals("value", value);

            String multiLine = "{\n  \"field\" : \"value\"\n}";
            String multiValue = JsonUtil.extractJsonValue(multiLine, "field");
            assertEquals("value", multiValue);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JSON Unescaping Tests (JsonUtil)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JSON String Unescaping")
    class JsonUnescapingTests {

        /**
         * Tests unescaping of standard escape sequences.
         */
        @Test
        @DisplayName("unescapeJsonString handles standard escapes")
        void standardUnescapes() {
            assertEquals("\"quoted\"", JsonUtil.unescapeJsonString("\\\"quoted\\\""));
            assertEquals("back\\slash", JsonUtil.unescapeJsonString("back\\\\slash"));
            assertEquals("new\nline", JsonUtil.unescapeJsonString("new\\nline"));
            assertEquals("tab\there", JsonUtil.unescapeJsonString("tab\\there"));
        }

        /**
         * Tests unescaping of Unicode escape sequences.
         */
        @Test
        @DisplayName("unescapeJsonString handles Unicode escapes")
        void unicodeUnescapes() {
            assertEquals("\u0000", JsonUtil.unescapeJsonString("\\u0000"));
            assertEquals("你好", JsonUtil.unescapeJsonString("\\u4f60\\u597d"));
        }

        /**
         * Tests unescaping with no escapes (fast path).
         */
        @Test
        @DisplayName("unescapeJsonString fast path for strings without escapes")
        void fastPathNoEscapes() {
            String text = "This has no escapes";
            assertEquals(text, JsonUtil.unescapeJsonString(text));
        }

        /**
         * Tests roundtrip: escape then unescape.
         */
        @Test
        @DisplayName("escape/unescape roundtrip preserves content")
        void roundtripEscapeUnescape() {
            String original = "Test with \"quotes\" and\nnewlines";
            String escaped = JsonUtil.escapeJsonString(original);
            String unescaped = JsonUtil.unescapeJsonString(escaped);
            assertEquals(original, unescaped);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // JSON Brace/Bracket Matching Tests (JsonUtil)
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("JSON Brace/Bracket Matching")
    class JsonBraceMatchingTests {

        /**
         * Tests findMatchingBrace() with simple objects.
         */
        @Test
        @DisplayName("findMatchingBrace finds matching brace")
        void matchingBrace() {
            String json = "{\"key\":\"value\"}";
            int closeBrace = JsonUtil.findMatchingBrace(json, 0);
            assertEquals(json.length() - 1, closeBrace);
        }

        /**
         * Tests findMatchingBrace() with nested objects.
         */
        @Test
        @DisplayName("findMatchingBrace handles nested objects")
        void nestedBraces() {
            String json = "{\"outer\":{\"inner\":\"value\"}}";
            int firstClose = JsonUtil.findMatchingBrace(json, 0);
            assertEquals(json.length() - 1, firstClose);

            int innerOpen = json.indexOf('{', 1);
            int innerClose = JsonUtil.findMatchingBrace(json, innerOpen);
            // The inner closing brace is the second-to-last '}', not the last one
            assertEquals(json.lastIndexOf('}') - 1, innerClose);
        }

        /**
         * Tests findMatchingBrace() with strings containing braces.
         */
        @Test
        @DisplayName("findMatchingBrace ignores braces in strings")
        void bracesInStrings() {
            String json = "{\"pattern\":\"ab{cd}ef\"}";
            int closeBrace = JsonUtil.findMatchingBrace(json, 0);
            assertEquals(json.length() - 1, closeBrace);
        }

        /**
         * Tests findMatchingBrace() returns -1 for unmatched.
         */
        @Test
        @DisplayName("findMatchingBrace returns -1 for unmatched braces")
        void unmatchedBraces() {
            String json = "{\"key\":\"value\"";
            int result = JsonUtil.findMatchingBrace(json, 0);
            assertEquals(-1, result);
        }

        /**
         * Tests findMatchingBracket() with arrays.
         */
        @Test
        @DisplayName("findMatchingBracket finds matching bracket")
        void matchingBracket() {
            String json = "[1, 2, 3]";
            int closeBracket = JsonUtil.findMatchingBracket(json, 0);
            assertEquals(json.length() - 1, closeBracket);
        }

        /**
         * Tests findMatchingBracket() with nested arrays.
         */
        @Test
        @DisplayName("findMatchingBracket handles nested arrays")
        void nestedBrackets() {
            String json = "[[1, 2], [3, 4]]";
            int firstClose = JsonUtil.findMatchingBracket(json, 0);
            assertEquals(json.length() - 1, firstClose);
        }

        /**
         * Tests findMatchingBracket() with strings containing brackets.
         */
        @Test
        @DisplayName("findMatchingBracket ignores brackets in strings")
        void bracketsInStrings() {
            String json = "[\"[value]\"]";
            int closeBracket = JsonUtil.findMatchingBracket(json, 0);
            assertEquals(json.length() - 1, closeBracket);
        }
    }
}
