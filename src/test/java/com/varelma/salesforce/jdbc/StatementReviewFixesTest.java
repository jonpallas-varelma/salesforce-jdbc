package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.sql.SqlToken;
import com.varelma.salesforce.jdbc.sql.SqlTokenType;
import com.varelma.salesforce.jdbc.sql.SqlTokenizer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the g5_statements review fixes. All tests are unit-level and require
 * no live Salesforce org or network — they exercise parsing, parameter binding, JSON handling,
 * result-state bookkeeping, dispatch heuristics, and the Wrapper contract directly.
 */
class StatementReviewFixesTest {

    // ─── reflection helpers ──────────────────────────────────────────

    private static String resolveSQL(SalesforcePreparedStatement ps) throws Exception {
        Method m = SalesforcePreparedStatement.class.getDeclaredMethod("resolveSQL");
        m.setAccessible(true);
        try {
            return (String) m.invoke(ps);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw (Exception) e.getCause();
        }
    }

    private static String buildApexRequestBody(SalesforceCallableStatement cs) throws Exception {
        Method m = SalesforceCallableStatement.class.getDeclaredMethod("buildApexRequestBody");
        m.setAccessible(true);
        return (String) m.invoke(cs);
    }

    @SuppressWarnings("unchecked")
    private static void putOutParam(SalesforceCallableStatement cs, int idx, Object val) throws Exception {
        Field f = SalesforceCallableStatement.class.getDeclaredField("outParams");
        f.setAccessible(true);
        ((Map<Integer, Object>) f.get(cs)).put(idx, val);
    }

    private static ResultSet parseJsonArray(SalesforceCallableStatement cs, String json) throws Exception {
        Method m = SalesforceCallableStatement.class.getDeclaredMethod("parseJsonArrayToResultSet", String.class);
        m.setAccessible(true);
        try {
            return (ResultSet) m.invoke(cs, json);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    private static void setField(Object target, Class<?> owner, String name, Object value) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    // ─── F0: SOQL injection via '' round-trip ─────────────────────────

    @Nested
    class SoqlInjectionBinding {

        @Test
        void stringParamIsEscapedWithQuoteDoublingNotBackslash() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account WHERE Name = ?");
            ps.setString(1, "x' OR Id != null --");
            String resolved = resolveSQL(ps);
            assertEquals("SELECT Id FROM Account WHERE Name = 'x'' OR Id != null --'", resolved);
        }

        @Test
        void resolvedInjectionStaysInsideOneStringLiteral() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account WHERE Name = ?");
            ps.setString(1, "x' OR Id != null --");
            String resolved = resolveSQL(ps);

            // The whole malicious payload must tokenize as a single string literal.
            List<SqlToken> tokens = new SqlTokenizer(resolved).tokenize();
            long literals = tokens.stream().filter(t -> t.type() == SqlTokenType.STRING_LITERAL).count();
            assertEquals(1, literals, "payload must not break out of the string literal");
            SqlToken lit = tokens.stream()
                    .filter(t -> t.type() == SqlTokenType.STRING_LITERAL).findFirst().orElseThrow();
            assertEquals("x' OR Id != null --", lit.value());
        }

        @Test
        void apostropheValueRoundTrips() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account WHERE Name = ?");
            ps.setString(1, "O'Brien");
            assertEquals("SELECT Id FROM Account WHERE Name = 'O''Brien'", resolveSQL(ps));
        }
    }

    // ─── F6: date/time binding must be quoted for the parser ──────────

    @Nested
    class DateTimeBinding {

        @Test
        void setDateBindsQuotedLiteral() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Opportunity WHERE CloseDate = ?");
            ps.setDate(1, Date.valueOf("2024-01-15"));
            assertEquals("SELECT Id FROM Opportunity WHERE CloseDate = '2024-01-15'", resolveSQL(ps));
        }

        @Test
        void setTimestampBindsQuotedLiteralParseable() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account WHERE CreatedDate > ?");
            ps.setTimestamp(1, java.sql.Timestamp.from(java.time.Instant.parse("2024-01-15T12:34:56Z")));
            String resolved = resolveSQL(ps);
            // Bound as a quoted ISO-8601 UTC literal (millis omitted when zero).
            assertTrue(resolved.contains("'2024-01-15T12:34:56Z'"), resolved);
            // Must lex cleanly (previously threw "Unexpected character ':'").
            assertDoesNotThrow(() -> new SqlTokenizer(resolved).tokenize());
        }

        @Test
        void setTimeBindsQuotedLiteralParseable() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account WHERE CreatedDate > ?");
            ps.setTime(1, java.sql.Time.valueOf("12:34:56"));
            String resolved = resolveSQL(ps);
            // SOQL time literals carry an explicit zone (UTC 'Z'); on the parsed path the value is
            // bound as a quoted literal the driver's own tokenizer can lex.
            assertTrue(resolved.contains("'12:34:56.000Z'"), resolved);
            assertDoesNotThrow(() -> new SqlTokenizer(resolved).tokenize());
        }
    }

    // ─── F34: '?' inside comments is not a placeholder ────────────────

    @Nested
    class CommentAwarePlaceholders {

        @Test
        void questionMarkInBlockCommentIgnored() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account /* why? */ WHERE Name = ?");
            ps.setString(1, "Acme");
            String resolved = resolveSQL(ps);
            assertEquals("SELECT Id FROM Account /* why? */ WHERE Name = 'Acme'", resolved);
        }

        @Test
        void questionMarkInLineCommentIgnored() throws Exception {
            SalesforcePreparedStatement ps = new SalesforcePreparedStatement(null,
                    "SELECT Id FROM Account -- huh?\n WHERE Name = ?");
            ps.setString(1, "Acme");
            String resolved = resolveSQL(ps);
            assertTrue(resolved.endsWith("WHERE Name = 'Acme'"), resolved);
            assertTrue(resolved.contains("-- huh?"), resolved);
        }
    }

    // ─── F1: CallableStatement records date/byte params; named setters reject ─

    @Nested
    class CallableParameterBinding {

        @Test
        void dateParamAppearsInApexBody() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL MyProc(?, ?)");
            cs.setString(1, "abc");
            cs.setDate(2, Date.valueOf("2024-01-15"));
            assertEquals("{\"args\":[\"abc\",\"2024-01-15\"]}", buildApexRequestBody(cs));
        }

        @Test
        void byteAndShortParamsAppearInApexBody() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL MyProc(?, ?)");
            cs.setByte(1, (byte) 7);
            cs.setShort(2, (short) 42);
            assertEquals("{\"args\":[7,42]}", buildApexRequestBody(cs));
        }

        @Test
        void namedSetterThrowsInsteadOfSilentlyDiscarding() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL MyProc(?)");
            assertThrows(SQLFeatureNotSupportedException.class, () -> cs.setString("p", "v"));
            assertThrows(SQLFeatureNotSupportedException.class, () -> cs.setDate("p", Date.valueOf("2024-01-15")));
        }
    }

    // ─── F28: nested JSON objects/arrays no longer corrupt the ResultSet ─

    @Nested
    class ApexArrayParsing {

        @Test
        void nestedObjectDoesNotCreatePhantomColumnsOrDropFields() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL P()");
            ResultSet rs = parseJsonArray(cs,
                    "[{\"name\":\"Acme\",\"address\":{\"city\":\"SF\",\"zip\":\"94105\"},\"revenue\":100}]");
            assertTrue(rs.next());
            assertEquals("Acme", rs.getString("name"));
            // revenue must survive (previously dropped after the nested object truncation).
            assertEquals("100", rs.getString("revenue"));
            // 'zip' must NOT have been promoted to a phantom top-level column.
            assertThrows(SQLException.class, () -> rs.getString("zip"));
        }
    }

    // ─── F67: numeric OUT getters throw on unconvertible values ───────

    @Nested
    class CallableNumericGetters {

        @Test
        void getIntThrowsOnNonNumeric() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL P()");
            putOutParam(cs, 1, "N/A");
            assertThrows(SQLException.class, () -> cs.getInt(1));
        }

        @Test
        void getIntReturnsZeroForNull() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL P()");
            assertEquals(0, cs.getInt(1)); // absent → null → 0
        }

        @Test
        void getIntParsesRealValue() throws Exception {
            SalesforceCallableStatement cs = new SalesforceCallableStatement(null, "CALL P()");
            putOutParam(cs, 1, "5");
            assertEquals(5, cs.getInt(1));
        }
    }

    // ─── F10: Apex procedure-name validation ──────────────────────────

    @Nested
    class ApexProcedureNameValidation {

        @Test
        void acceptsPlainAndMultiSegmentNames() {
            assertDoesNotThrow(() -> SalesforceStatement.validateApexProcedureName("MyProc"));
            assertDoesNotThrow(() -> SalesforceStatement.validateApexProcedureName("parent/child"));
        }

        @Test
        void rejectsPathTraversalAndMetacharacters() {
            assertThrows(SQLException.class,
                    () -> SalesforceStatement.validateApexProcedureName("x/../../services/data/Account"));
            assertThrows(SQLException.class, () -> SalesforceStatement.validateApexProcedureName("a b"));
            assertThrows(SQLException.class, () -> SalesforceStatement.validateApexProcedureName("a?b"));
            assertThrows(SQLException.class, () -> SalesforceStatement.validateApexProcedureName(""));
        }

        @Test
        void acceptsHyphenatedUrlMappings() {
            // R5-review regression guard: Apex @RestResource urlMappings routinely use hyphens
            // (e.g. /loan-calculator/*); these are URL-path-safe and must not be rejected.
            assertDoesNotThrow(() -> SalesforceStatement.validateApexProcedureName("loan-calculator"));
            assertDoesNotThrow(() -> SalesforceStatement.validateApexProcedureName("v1/loan-calculator"));
            // '.' remains disallowed, so path traversal via ".." is still blocked.
            assertThrows(SQLException.class, () -> SalesforceStatement.validateApexProcedureName("a.b"));
        }
    }

    // ─── F43: JDBC escape translation ─────────────────────────────────

    @Nested
    class JdbcEscapeTranslation {

        @Test
        void callEscapeBecomesCall() {
            assertEquals("CALL MyProc()", SalesforceStatement.translateJdbcEscapes("{call MyProc()}"));
            assertEquals("CALL MyProc()", SalesforceStatement.translateJdbcEscapes("{?= call MyProc()}"));
        }

        @Test
        void dateEscapeBecomesQuotedLiteral() {
            assertEquals("SELECT Id FROM Account WHERE CreatedDate > '2024-01-15'",
                    SalesforceStatement.translateJdbcEscapes(
                            "SELECT Id FROM Account WHERE CreatedDate > {d '2024-01-15'}"));
        }

        @Test
        void fnEscapeStripsKeyword() {
            assertEquals("SELECT UCASE(Name) FROM Account",
                    SalesforceStatement.translateJdbcEscapes("SELECT {fn UCASE(Name)} FROM Account"));
        }

        @Test
        void bracesInsideStringLiteralUntouched() {
            String sql = "SELECT Id FROM Account WHERE Name = '{not an escape}'";
            assertEquals(sql, SalesforceStatement.translateJdbcEscapes(sql));
        }
    }

    // ─── F77: execute() dispatch strips leading comments/parens ───────

    @Nested
    class LeadingNoiseStripping {

        @Test
        void blockCommentPrefixExposesSelect() {
            assertTrue(SalesforceStatement.stripLeadingNoise("/* hint */ SELECT Id FROM Account")
                    .toUpperCase(java.util.Locale.ROOT).startsWith("SELECT"));
        }

        @Test
        void lineCommentPrefixExposesSelect() {
            assertTrue(SalesforceStatement.stripLeadingNoise("-- note\nSELECT Id FROM Account")
                    .toUpperCase(java.util.Locale.ROOT).startsWith("SELECT"));
        }

        @Test
        void wrappingParenExposesSelect() {
            assertTrue(SalesforceStatement.stripLeadingNoise("(SELECT Id FROM Account)")
                    .toUpperCase(java.util.Locale.ROOT).startsWith("SELECT"));
        }
    }

    // ─── F44: maxRows / queryTimeout / fetchSize ──────────────────────

    @Nested
    class LimitsAndTimeouts {

        @Test
        void maxRowsAppendsLimitWhenAbsent() throws SQLException {
            SalesforceStatement s = new SalesforceStatement(null);
            s.setMaxRows(200);
            assertEquals(200, s.getMaxRows());
            assertEquals("SELECT Id FROM Task LIMIT 200", s.applyMaxRowsLimit("SELECT Id FROM Task"));
        }

        @Test
        void maxRowsLeavesExistingLimitAlone() throws SQLException {
            SalesforceStatement s = new SalesforceStatement(null);
            s.setMaxRows(200);
            assertEquals("SELECT Id FROM Task LIMIT 5", s.applyMaxRowsLimit("SELECT Id FROM Task LIMIT 5"));
        }

        @Test
        void queryTimeoutRoundTrips() throws SQLException {
            SalesforceStatement s = new SalesforceStatement(null);
            s.setQueryTimeout(30);
            assertEquals(30, s.getQueryTimeout());
        }

        @Test
        void negativeValuesRejected() {
            SalesforceStatement s = new SalesforceStatement(null);
            assertThrows(SQLException.class, () -> s.setMaxRows(-1));
            assertThrows(SQLException.class, () -> s.setQueryTimeout(-1));
            assertThrows(SQLException.class, () -> s.setFetchSize(-5));
        }
    }

    // ─── F11 / F78: getMoreResults resets state and closes the ResultSet ─

    @Nested
    class ResultStateLifecycle {

        @Test
        void getMoreResultsResetsUpdateCountAndClosesResultSet() throws Exception {
            SalesforceStatement s = new SalesforceStatement(null);
            SalesforceResultSet rs = new SalesforceResultSet(List.of("Id"), List.of(Map.of("Id", "1")));
            setField(s, SalesforceStatement.class, "lastResultSet", rs);
            setField(s, SalesforceStatement.class, "lastUpdateCount", 7);

            assertFalse(s.getMoreResults());
            assertEquals(-1, s.getUpdateCount(), "update count must become -1 so iteration terminates");
            assertTrue(rs.isClosed(), "current ResultSet must be implicitly closed");
            assertNull(s.getResultSet());
        }
    }

    // ─── F30: Wrapper contract ────────────────────────────────────────

    @Nested
    class WrapperContract {

        @Test
        void unwrapAndIsWrapperFor() throws SQLException {
            SalesforceStatement s = new SalesforceStatement(null);
            assertTrue(s.isWrapperFor(Statement.class));
            assertSame(s, s.unwrap(Statement.class));
            assertFalse(s.isWrapperFor(String.class));
            assertThrows(SQLException.class, () -> s.unwrap(String.class));
        }
    }

    // ─── F76: Collections-API response/body helpers ───────────────────

    @Nested
    class CollectionsHelpers {

        @Test
        void countsSuccessTrueObjects() {
            assertEquals(2, SalesforceStatement.countJsonSuccessTrue(
                    "[{\"id\":\"a\",\"success\":true},{\"success\":false},{\"success\":true}]"));
            assertEquals(0, SalesforceStatement.countJsonSuccessTrue("[]"));
        }

        @Test
        void stripOuterBracesPreservesRawInnerFields() {
            assertEquals("\"Amount\":100,\"Name\":\"Acme\"",
                    SalesforceStatement.stripOuterBraces("{\"Amount\":100,\"Name\":\"Acme\"}"));
        }
    }
}
