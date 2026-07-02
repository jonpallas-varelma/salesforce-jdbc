package com.varelma.salesforce.jdbc;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * ResultSetMetaData backed by column names and optional type information
 * from the Salesforce Describe API.
 * <p>
 * When constructed with just column names, all columns are reported as VARCHAR
 * (backward compatible). When constructed with {@link ColumnTypeInfo}, reports
 * proper SQL types mapped from Salesforce field types.
 */
public class SalesforceResultSetMetaData implements ResultSetMetaData {

    /**
     * Type information for a single column, derived from the Salesforce Describe API.
     */
    public record ColumnTypeInfo(
            String name,
            int sqlType,
            String typeName,
            int displaySize,
            int precision,
            int scale,
            boolean nullable,
            String tableName
    ) {}

    private final List<String> columnNames;
    private final List<ColumnTypeInfo> typeInfos; // null if no type info available

    /** Constructs with column names only — all types reported as VARCHAR (backward compat). */
    public SalesforceResultSetMetaData(List<String> columnNames) {
        this.columnNames = columnNames;
        this.typeInfos = null;
    }

    /**
     * Constructs metadata from explicit per-column {@link Types} codes (used by DatabaseMetaData
     * result sets, whose JDBC-defined columns must report numeric types). A {@link ColumnTypeInfo}
     * is synthesised per column so the type-aware accessors (getColumnType, getColumnClassName,
     * isSigned, ...) all report consistently. A null array falls back to VARCHAR-for-all.
     */
    public SalesforceResultSetMetaData(List<String> columnNames, int[] sqlTypes) {
        this.columnNames = columnNames;
        if (sqlTypes == null) {
            this.typeInfos = null;
            return;
        }
        List<ColumnTypeInfo> infos = new ArrayList<>(columnNames.size());
        for (int i = 0; i < columnNames.size(); i++) {
            int t = i < sqlTypes.length ? sqlTypes[i] : Types.VARCHAR;
            infos.add(new ColumnTypeInfo(columnNames.get(i), t, sqlTypeName(t), 0, 0, 0, true, ""));
        }
        this.typeInfos = infos;
    }

    private static String sqlTypeName(int sqlType) {
        return switch (sqlType) {
            case Types.INTEGER -> "INTEGER";
            case Types.SMALLINT -> "SMALLINT";
            case Types.BIGINT -> "BIGINT";
            case Types.BOOLEAN -> "BOOLEAN";
            case Types.DOUBLE -> "DOUBLE";
            case Types.DECIMAL -> "DECIMAL";
            case Types.DATE -> "DATE";
            case Types.TIMESTAMP -> "TIMESTAMP";
            case Types.TIME -> "TIME";
            default -> "VARCHAR";
        };
    }

    /** Private constructor for type-info variant. */
    private SalesforceResultSetMetaData(List<String> columnNames, List<ColumnTypeInfo> typeInfos) {
        this.columnNames = columnNames;
        this.typeInfos = typeInfos;
    }

    /** Creates a ResultSetMetaData with full type information from the Describe API. */
    public static SalesforceResultSetMetaData withTypeInfo(List<ColumnTypeInfo> typeInfos) {
        List<String> names = typeInfos.stream().map(ColumnTypeInfo::name).toList();
        return new SalesforceResultSetMetaData(names, typeInfos);
    }

    private ColumnTypeInfo getTypeInfo(int column) {
        if (typeInfos == null || column < 1 || column > typeInfos.size()) return null;
        return typeInfos.get(column - 1);
    }

    @Override public int getColumnCount() throws SQLException {
        return columnNames.size();
    }

    @Override public String getColumnName(int column) throws SQLException {
        return columnNames.get(column - 1);
    }

    @Override public String getColumnLabel(int column) throws SQLException {
        return getColumnName(column);
    }

    @Override public int getColumnType(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null ? info.sqlType() : Types.VARCHAR;
    }

    @Override public String getColumnTypeName(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null ? info.typeName() : "VARCHAR";
    }

    @Override public String getColumnClassName(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        if (info == null) return String.class.getName();
        return switch (info.sqlType()) {
            case Types.BOOLEAN -> Boolean.class.getName();
            case Types.INTEGER -> Integer.class.getName();
            case Types.DOUBLE -> Double.class.getName();
            case Types.DECIMAL -> java.math.BigDecimal.class.getName();
            case Types.DATE -> java.sql.Date.class.getName();
            case Types.TIMESTAMP -> java.sql.Timestamp.class.getName();
            case Types.TIME -> java.sql.Time.class.getName();
            default -> String.class.getName();
        };
    }

    @Override public boolean isAutoIncrement(int column) throws SQLException { return false; }
    @Override public boolean isCaseSensitive(int column) throws SQLException { return false; }
    @Override public boolean isSearchable(int column) throws SQLException { return true; }

    @Override public boolean isCurrency(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null && "currency".equalsIgnoreCase(info.typeName());
    }

    @Override public int isNullable(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        if (info != null) {
            return info.nullable() ? ResultSetMetaData.columnNullable : ResultSetMetaData.columnNoNulls;
        }
        return ResultSetMetaData.columnNullable;
    }

    @Override public boolean isSigned(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        if (info == null) return false;
        return switch (info.sqlType()) {
            case Types.INTEGER, Types.DOUBLE, Types.DECIMAL -> true;
            default -> false;
        };
    }

    @Override public int getColumnDisplaySize(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null && info.displaySize() > 0 ? info.displaySize() : 255;
    }

    @Override public String getSchemaName(int column) throws SQLException { return ""; }

    @Override public int getPrecision(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null ? info.precision() : 0;
    }

    @Override public int getScale(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null ? info.scale() : 0;
    }

    @Override public String getTableName(int column) throws SQLException {
        ColumnTypeInfo info = getTypeInfo(column);
        return info != null && info.tableName() != null ? info.tableName() : "";
    }

    @Override public String getCatalogName(int column) throws SQLException { return ""; }
    @Override public boolean isReadOnly(int column) throws SQLException { return true; }
    @Override public boolean isWritable(int column) throws SQLException { return false; }
    @Override public boolean isDefinitelyWritable(int column) throws SQLException { return false; }

    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        throw new SQLException("Not a wrapper");
    }

    @Override public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return false;
    }
}
