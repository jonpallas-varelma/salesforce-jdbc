package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link SoqlUtil} — the centralised SOQL string-literal
 * escaper and date-literal detection. The historical {@code replace("'", "\\'")}
 * escaping escaped the quote with a backslash but left literal backslashes
 * untouched, which both corrupted legitimate values and opened a SOQL-injection
 * hole (a trailing backslash escaped the closing quote, letting the value break
 * out of the literal).
 */
@DisplayName("SoqlUtil")
class SoqlUtilTest {

    @Nested
    @DisplayName("String literal escaping")
    class Escaping {

        @Test
        @DisplayName("escapes the single quote with a backslash")
        void escapesQuote() {
            assertEquals("O\\'Brien", SoqlUtil.escapeStringLiteral("O'Brien"));
            assertEquals("'O\\'Brien'", SoqlUtil.quote("O'Brien"));
        }

        @Test
        @DisplayName("escapes a backslash BEFORE the quote (injection fix)")
        void escapesBackslash() {
            // The headline bug: a value ending in a backslash.
            // Correct output is '...\\' — the backslash is doubled so the closing
            // quote is NOT escaped and the literal terminates safely.
            assertEquals("a\\\\", SoqlUtil.escapeStringLiteral("a\\"));
            assertEquals("'a\\\\'", SoqlUtil.quote("a\\"));
        }

        @Test
        @DisplayName("a trailing-backslash injection payload cannot break out of the literal")
        void injectionPayloadNeutralised() {
            // Attacker tries: value = x\' OR Name != 'z  (backslash then quote ...)
            String payload = "x\\' OR Name != 'z";
            String quoted = SoqlUtil.quote(payload);
            // Both the backslash and the quotes are escaped; the literal stays intact.
            assertEquals("'x\\\\\\' OR Name != \\'z'", quoted);
            // Sanity: every single quote in the body is backslash-escaped, and the
            // string starts and ends with an unescaped quote delimiter.
            assertTrue(quoted.startsWith("'") && quoted.endsWith("'"));
        }

        @Test
        @DisplayName("escapes control characters per SOQL grammar")
        void escapesControlChars() {
            assertEquals("a\\nb", SoqlUtil.escapeStringLiteral("a\nb"));
            assertEquals("a\\tb", SoqlUtil.escapeStringLiteral("a\tb"));
            assertEquals("a\\rb", SoqlUtil.escapeStringLiteral("a\rb"));
            assertEquals("a\\\"b", SoqlUtil.escapeStringLiteral("a\"b"));
        }

        @Test
        @DisplayName("leaves ordinary text untouched")
        void plainText() {
            assertEquals("Acme Corp", SoqlUtil.escapeStringLiteral("Acme Corp"));
            assertEquals("'Acme Corp'", SoqlUtil.quote("Acme Corp"));
        }
    }

    @Nested
    @DisplayName("Date/dateTime literal detection")
    class DateDetection {

        @Test
        @DisplayName("plain ISO dates are emitted unquoted")
        void dateUnquoted() {
            assertTrue(SoqlUtil.isDateOrDateTimeLiteral("2024-01-15"));
            assertEquals("2024-01-15", SoqlUtil.literal("2024-01-15"));
        }

        @Test
        @DisplayName("zoned ISO dateTimes are emitted unquoted")
        void dateTimeUnquoted() {
            assertTrue(SoqlUtil.isDateOrDateTimeLiteral("2024-01-15T12:30:00Z"));
            assertTrue(SoqlUtil.isDateOrDateTimeLiteral("2024-01-15T12:30:00.000+00:00"));
            assertTrue(SoqlUtil.isDateOrDateTimeLiteral("2024-01-15T12:30:00-0800"));
            assertEquals("2024-01-15T12:30:00Z", SoqlUtil.literal("2024-01-15T12:30:00Z"));
        }

        @Test
        @DisplayName("dateTime without a zone is NOT treated as a literal")
        void unzonedDateTimeStaysQuoted() {
            assertFalse(SoqlUtil.isDateOrDateTimeLiteral("2024-01-15T12:30:00"));
            assertEquals("'2024-01-15T12:30:00'", SoqlUtil.literal("2024-01-15T12:30:00"));
        }

        @Test
        @DisplayName("ordinary strings are quoted")
        void nonDateQuoted() {
            assertFalse(SoqlUtil.isDateOrDateTimeLiteral("Technology"));
            assertEquals("'Technology'", SoqlUtil.literal("Technology"));
            assertFalse(SoqlUtil.isDateOrDateTimeLiteral("2024"));
        }
    }

    @Nested
    @DisplayName("Identifier / Id validation")
    class Validation {

        @Test
        @DisplayName("accepts valid API names incl. custom suffixes and relationship dots")
        void validIdentifiers() {
            assertTrue(SoqlUtil.isValidIdentifier("Account"));
            assertTrue(SoqlUtil.isValidIdentifier("My_Object__c"));
            assertTrue(SoqlUtil.isValidIdentifier("Account.Name"));
            assertTrue(SoqlUtil.isValidIdentifier("Custom__r.Field__c"));
        }

        @Test
        @DisplayName("rejects identifiers with URL/SOQL-breaking characters")
        void rejectsInjectionIdentifiers() {
            assertFalse(SoqlUtil.isValidIdentifier("Account/../../etc"));
            assertFalse(SoqlUtil.isValidIdentifier("Foo bar"));
            assertFalse(SoqlUtil.isValidIdentifier("Acc?ount"));
            assertFalse(SoqlUtil.isValidIdentifier("1Account"));
            assertFalse(SoqlUtil.isValidIdentifier(""));
            assertFalse(SoqlUtil.isValidIdentifier(null));
        }

        @Test
        @DisplayName("requireValidIdentifier throws on invalid input")
        void requireThrows() {
            assertThrows(java.sql.SQLException.class,
                    () -> SoqlUtil.requireValidIdentifier("a/b"));
            assertDoesNotThrow(() -> SoqlUtil.requireValidIdentifier("Account"));
        }

        @Test
        @DisplayName("Salesforce Id must be 15 or 18 alphanumeric chars")
        void salesforceId() {
            assertTrue(SoqlUtil.isValidSalesforceId("001000000000001"));      // 15
            assertTrue(SoqlUtil.isValidSalesforceId("001000000000001AAA"));   // 18
            assertFalse(SoqlUtil.isValidSalesforceId("001/000"));
            assertFalse(SoqlUtil.isValidSalesforceId("short"));
            assertFalse(SoqlUtil.isValidSalesforceId(null));
        }
    }
}
