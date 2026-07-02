package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for SalesforceStatement's SQL parsing and JSON building.
 * These tests exercise the INSERT helpers without requiring a live Salesforce connection.
 */
class SalesforceStatementTest {

    private SalesforceStatement stmt;

    @BeforeEach
    void setUp() {
        // Pass null connection — we're only testing parsing/building methods
        stmt = new SalesforceStatement(null);
    }

    // ─── escapeJsonString ────────────────────────────────────────────

    @Nested
    @DisplayName("escapeJsonString")
    class EscapeJsonStringTests {

        @Test
        @DisplayName("plain string unchanged")
        void plainString() {
            assertEquals("hello", SalesforceStatement.escapeJsonString("hello"));
        }

        @Test
        @DisplayName("double quotes escaped")
        void doubleQuotes() {
            assertEquals("say \\\"hi\\\"", SalesforceStatement.escapeJsonString("say \"hi\""));
        }

        @Test
        @DisplayName("backslash escaped")
        void backslash() {
            assertEquals("a\\\\b", SalesforceStatement.escapeJsonString("a\\b"));
        }

        @Test
        @DisplayName("newline escaped")
        void newline() {
            assertEquals("line1\\nline2", SalesforceStatement.escapeJsonString("line1\nline2"));
        }

        @Test
        @DisplayName("tab escaped")
        void tab() {
            assertEquals("col1\\tcol2", SalesforceStatement.escapeJsonString("col1\tcol2"));
        }

        @Test
        @DisplayName("control character escaped as unicode")
        void controlChar() {
            assertEquals("\\u0001", SalesforceStatement.escapeJsonString("\u0001"));
        }

        @Test
        @DisplayName("empty string")
        void emptyString() {
            assertEquals("", SalesforceStatement.escapeJsonString(""));
        }
    }

    // ─── isNativeSoql ─────────────────────────────────────────────────

    @Nested
    @DisplayName("isNativeSoql")
    class IsNativeSoqlTests {

        @Test
        @DisplayName("detects /* soql */ prefix with spaces")
        void detectsWithSpaces() {
            assertTrue(SalesforceStatement.isNativeSoql("/* soql */ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("detects /*soql*/ prefix without spaces")
        void detectsWithoutSpaces() {
            assertTrue(SalesforceStatement.isNativeSoql("/*soql*/ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("detects with leading whitespace")
        void detectsWithLeadingWhitespace() {
            assertTrue(SalesforceStatement.isNativeSoql("  /* soql */ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("regular SQL is not native SOQL")
        void regularSqlNotNative() {
            assertFalse(SalesforceStatement.isNativeSoql("SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("other comment prefix is not native SOQL")
        void otherCommentNotNative() {
            assertFalse(SalesforceStatement.isNativeSoql("/* sql */ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("null is not native SOQL")
        void nullNotNative() {
            assertFalse(SalesforceStatement.isNativeSoql(null));
        }

        @Test
        @DisplayName("empty string is not native SOQL")
        void emptyNotNative() {
            assertFalse(SalesforceStatement.isNativeSoql(""));
        }

        @Test
        @DisplayName("case sensitive — uppercase SOQL not detected")
        void caseSensitive() {
            assertFalse(SalesforceStatement.isNativeSoql("/* SOQL */ SELECT Id FROM Account"));
        }
    }

    // ─── extractNativeSoql ────────────────────────────────────────────

    @Nested
    @DisplayName("extractNativeSoql")
    class ExtractNativeSoqlTests {

        @Test
        @DisplayName("extracts SOQL after /* soql */ prefix")
        void extractsWithSpaces() {
            assertEquals("SELECT Id FROM Account",
                    SalesforceStatement.extractNativeSoql("/* soql */ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("extracts SOQL after /*soql*/ prefix")
        void extractsWithoutSpaces() {
            assertEquals("SELECT Id FROM Account",
                    SalesforceStatement.extractNativeSoql("/*soql*/ SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("trims leading/trailing whitespace from SOQL")
        void trimsWhitespace() {
            assertEquals("SELECT Id FROM Account",
                    SalesforceStatement.extractNativeSoql("  /* soql */   SELECT Id FROM Account  "));
        }

        @Test
        @DisplayName("preserves complex SOQL with relationship fields")
        void preservesComplexSoql() {
            String soql = "SELECT Account.Name, FirstName, LastName FROM Contact WHERE Account.Industry = 'Tech'";
            assertEquals(soql,
                    SalesforceStatement.extractNativeSoql("/* soql */ " + soql));
        }

        @Test
        @DisplayName("preserves SOQL with subquery")
        void preservesSubquery() {
            String soql = "SELECT Name, (SELECT FirstName FROM Contacts) FROM Account";
            assertEquals(soql,
                    SalesforceStatement.extractNativeSoql("/* soql */ " + soql));
        }

        @Test
        @DisplayName("returns null for non-native SOQL")
        void returnsNullForRegularSql() {
            assertNull(SalesforceStatement.extractNativeSoql("SELECT Id FROM Account"));
        }

        @Test
        @DisplayName("returns null for null input")
        void returnsNullForNull() {
            assertNull(SalesforceStatement.extractNativeSoql(null));
        }

        @Test
        @DisplayName("returns empty string for prefix only")
        void returnsEmptyForPrefixOnly() {
            assertEquals("", SalesforceStatement.extractNativeSoql("/* soql */"));
        }

        @Test
        @DisplayName("returns empty string for prefix with only whitespace")
        void returnsEmptyForPrefixWithWhitespace() {
            assertEquals("", SalesforceStatement.extractNativeSoql("/* soql */   "));
        }
    }

    // ─── Native SOQL pass-through (executeQuery) ─────────────────────

    @Nested
    @DisplayName("Native SOQL pass-through")
    class NativeSoqlPassThroughTests {

        @Test
        @DisplayName("empty SOQL after prefix throws SQLException")
        void emptySoqlThrows() {
            SQLException ex = assertThrows(SQLException.class,
                    () -> stmt.executeQuery("/* soql */"));
            assertTrue(ex.getMessage().contains("Empty SOQL"));
        }

        @Test
        @DisplayName("whitespace-only SOQL after prefix throws SQLException")
        void whitespaceOnlySoqlThrows() {
            SQLException ex = assertThrows(SQLException.class,
                    () -> stmt.executeQuery("/* soql */   "));
            assertTrue(ex.getMessage().contains("Empty SOQL"));
        }

        @Test
        @DisplayName("/* soql */ with valid SOQL reaches executeSoqlQuery (fails on null connection)")
        void validSoqlReachesExecutor() {
            // With a null connection, executeSoqlQuery will fail — proves we bypassed the parser
            // (a regular SQL parse would not hit the connection)
            SQLException ex = assertThrows(SQLException.class,
                    () -> stmt.executeQuery("/* soql */ SELECT Id FROM Account"));
            // The error should NOT be a parse error — it should be a connection/execution error
            assertFalse(ex.getMessage().contains("parse"), "Should bypass parser");
            assertFalse(ex.getMessage().contains("Empty SOQL"), "Should not be empty SOQL error");
        }

        @Test
        @DisplayName("/*soql*/ without spaces also reaches executeSoqlQuery")
        void noSpacesPrefixReachesExecutor() {
            SQLException ex = assertThrows(SQLException.class,
                    () -> stmt.executeQuery("/*soql*/ SELECT Id FROM Account"));
            assertFalse(ex.getMessage().contains("parse"), "Should bypass parser");
            assertFalse(ex.getMessage().contains("Empty SOQL"), "Should not be empty SOQL error");
        }
    }

    // ─── extractJsonValue ────────────────────────────────────────────

    @Nested
    @DisplayName("extractJsonValue")
    class ExtractJsonValueTests {

        @Test
        @DisplayName("extract string value")
        void stringValue() {
            String json = "{\"id\":\"001xx000003DHP\",\"success\":true}";
            assertEquals("001xx000003DHP", SalesforceStatement.extractJsonValue(json, "id"));
        }

        @Test
        @DisplayName("extract boolean value")
        void booleanValue() {
            String json = "{\"id\":\"001xx\",\"success\":true}";
            assertEquals("true", SalesforceStatement.extractJsonValue(json, "success"));
        }

        @Test
        @DisplayName("extract null value")
        void nullValue() {
            String json = "{\"name\":null}";
            assertNull(SalesforceStatement.extractJsonValue(json, "name"));
        }

        @Test
        @DisplayName("missing key returns null")
        void missingKey() {
            String json = "{\"id\":\"001xx\"}";
            assertNull(SalesforceStatement.extractJsonValue(json, "missing"));
        }

        @Test
        @DisplayName("extract numeric value")
        void numericValue() {
            String json = "{\"count\":42}";
            assertEquals("42", SalesforceStatement.extractJsonValue(json, "count"));
        }

        @Test
        @DisplayName("extract string with escaped quotes")
        void escapedQuotesInString() {
            String json = "{\"name\":\"she said \\\"hello\\\"\"}";
            assertEquals("she said \"hello\"", SalesforceStatement.extractJsonValue(json, "name"));
        }

        @Test
        @DisplayName("extract string with escaped backslash")
        void escapedBackslash() {
            String json = "{\"path\":\"C:\\\\Users\\\\test\"}";
            assertEquals("C:\\Users\\test", SalesforceStatement.extractJsonValue(json, "path"));
        }

        @Test
        @DisplayName("extract string with escaped newline")
        void escapedNewline() {
            String json = "{\"text\":\"line1\\nline2\"}";
            assertEquals("line1\nline2", SalesforceStatement.extractJsonValue(json, "text"));
        }
    }
}
