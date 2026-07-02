package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for SalesforceCallableStatement functionality.
 */
class SalesforceCallableStatementTest {

    // ═══════════════════════════════════════════════════════════════════
    // Procedure name extraction
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ProcedureNameExtractionTests {

        @Test
        void callSyntax() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc()"));
        }

        @Test
        void callSyntaxNoParens() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc"));
        }

        @Test
        void callSyntaxWithArgs() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc('a', 1)"));
        }

        @Test
        void jdbcEscapeSyntax() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{call myProc()}"));
        }

        @Test
        void jdbcEscapeWithReturn() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{?= call myProc()}"));
        }

        @Test
        void callLowercase() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("call myProc()"));
        }

        @Test
        void callWithSpaces() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("  CALL  myProc  (  )  "));
        }

        @Test
        void callWithSemicolon() {
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("CALL myProc;"));
        }

        @Test
        void jdbcEscapeNoCall() {
            // When { } contains just the proc name without CALL keyword
            assertEquals("myProc", SalesforceCallableStatement.extractProcedureName("{call myProc}"));
        }

        @Test
        void complexProcName() {
            assertEquals("AccountService", SalesforceCallableStatement.extractProcedureName("CALL AccountService()"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // These tests verify unit-testable logic only.
    // Full integration tests would require a live Salesforce connection.
    // ═══════════════════════════════════════════════════════════════════
}
