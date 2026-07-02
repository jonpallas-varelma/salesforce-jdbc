package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for SalesforceResultSet getter compliance fixes (M35, M36). */
@DisplayName("SalesforceResultSet getters")
class SalesforceResultSetGettersTest {

    private SalesforceResultSet rs(String col, String val) throws SQLException {
        Map<String, String> row = new LinkedHashMap<>();
        row.put(col, val);
        SalesforceResultSet rs = new SalesforceResultSet(List.of(col), List.of(row));
        rs.next();
        return rs;
    }

    @Test
    @DisplayName("getBigDecimal(col, scale) rounds instead of throwing ArithmeticException")
    void bigDecimalScaleRounds() throws SQLException {
        assertEquals(new BigDecimal("42.57"), rs("Amount", "42.567").getBigDecimal(1, 2));
        assertEquals(new BigDecimal("42.57"), rs("Amount", "42.567").getBigDecimal("Amount", 2));
    }

    @Test
    @DisplayName("label-based getters are case-insensitive")
    void caseInsensitiveLabel() throws SQLException {
        SalesforceResultSet rs = rs("CreatedDate", "2024-01-15");
        assertEquals("2024-01-15", rs.getString("createddate"));
        assertEquals("2024-01-15", rs.getString("CREATEDDATE"));
        assertEquals("2024-01-15", rs.getString("CreatedDate"));
    }

    @Test
    @DisplayName("unknown label throws Column not found")
    void unknownLabelThrows() throws SQLException {
        SalesforceResultSet rs = rs("Name", "Acme");
        assertThrows(SQLException.class, () -> rs.getString("DoesNotExist"));
    }

    @Test
    @DisplayName("typed metadata result set reports declared SQL types, values still parse (M30)")
    void typedMetadataColumns() throws SQLException {
        // Mirrors a DatabaseMetaData.getColumns()-style result set: string-backed values, but
        // numeric columns must declare INTEGER (not VARCHAR) so getColumnType() is compliant.
        Map<String, String> row = new LinkedHashMap<>();
        row.put("COLUMN_NAME", "Amount");
        row.put("DATA_TYPE", "8");        // java.sql.Types.DOUBLE
        row.put("ORDINAL_POSITION", "3");
        SalesforceResultSet rs = new SalesforceResultSet(
                List.of("COLUMN_NAME", "DATA_TYPE", "ORDINAL_POSITION"),
                List.of(row),
                new int[]{java.sql.Types.VARCHAR, java.sql.Types.INTEGER, java.sql.Types.INTEGER});
        java.sql.ResultSetMetaData md = rs.getMetaData();
        assertEquals(java.sql.Types.VARCHAR, md.getColumnType(1));
        assertEquals(java.sql.Types.INTEGER, md.getColumnType(2));
        assertEquals(java.sql.Types.INTEGER, md.getColumnType(3));
        rs.next();
        assertEquals(8, rs.getInt("DATA_TYPE"));        // string value still parses as int
        assertEquals(3, rs.getInt("ORDINAL_POSITION"));
    }
}
