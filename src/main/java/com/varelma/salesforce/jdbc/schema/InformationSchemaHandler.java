package com.varelma.salesforce.jdbc.schema;

import com.varelma.salesforce.jdbc.SalesforceConnection;
import com.varelma.salesforce.jdbc.SalesforceMetaData;
import com.varelma.salesforce.jdbc.SalesforceResultSet;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handles virtual INFORMATION_SCHEMA queries backed by Salesforce Describe API.
 * <p>
 * Supports:
 * <ul>
 *   <li>{@code SELECT * FROM INFORMATION_SCHEMA.TABLES [WHERE TABLE_NAME = 'xxx']}</li>
 *   <li>{@code SELECT * FROM INFORMATION_SCHEMA.COLUMNS [WHERE TABLE_NAME = 'xxx']}</li>
 * </ul>
 */
public class InformationSchemaHandler {

    private final SalesforceConnection connection;

    // Patterns to detect INFORMATION_SCHEMA view and optional WHERE TABLE_NAME filter
    private static final Pattern TABLES_PATTERN = Pattern.compile(
            "INFORMATION_SCHEMA\\.TABLES", Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMNS_PATTERN = Pattern.compile(
            "INFORMATION_SCHEMA\\.COLUMNS", Pattern.CASE_INSENSITIVE);
    // The WHERE clause (everything after the first WHERE keyword), used to extract the supported
    // TABLE_NAME equality and to reject genuinely result-changing predicates.
    private static final Pattern WHERE_CLAUSE = Pattern.compile(
            "\\bWHERE\\b(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    // A single conjunct of the form TABLE_NAME = '<literal>' (the predicate we honor as a filter).
    private static final Pattern TABLE_NAME_EQ = Pattern.compile(
            "TABLE_NAME\\s*=\\s*'([^']*)'", Pattern.CASE_INSENSITIVE);
    // TABLE_SCHEMA / TABLE_CATALOG equalities are always satisfied by our fixed virtual schema
    // (public / salesforce), so such conjuncts are no-ops we can safely ignore.
    private static final Pattern IGNORABLE_EQ = Pattern.compile(
            "(?:TABLE_SCHEMA|TABLE_CATALOG)\\s*=\\s*'[^']*'", Pattern.CASE_INSENSITIVE);
    // Trailing clauses that do not affect which rows are fetched; stripped and ignored.
    private static final Pattern TRAILING_CLAUSE = Pattern.compile(
            "\\b(?:ORDER\\s+BY|GROUP\\s+BY|HAVING|LIMIT|OFFSET)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TOP_LEVEL_OR = Pattern.compile("\\bOR\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern AND_SPLIT = Pattern.compile("\\bAND\\b", Pattern.CASE_INSENSITIVE);

    public InformationSchemaHandler(SalesforceConnection connection) {
        this.connection = connection;
    }

    /**
     * Executes an INFORMATION_SCHEMA query.
     *
     * @param sql the original SQL query
     * @return a ResultSet with the virtual view data
     * @throws SQLException if the query format is not supported
     */
    public ResultSet execute(String sql) throws SQLException {
        String upperSql = sql.toUpperCase(Locale.ROOT);

        // Extract (and validate) the optional TABLE_NAME filter. Anything beyond the supported
        // TABLE_NAME equality predicate is rejected rather than silently ignored.
        String tableNameFilter = extractTableNameFilter(sql);

        if (COLUMNS_PATTERN.matcher(upperSql).find()) {
            return queryColumns(tableNameFilter);
        } else if (TABLES_PATTERN.matcher(upperSql).find()) {
            return queryTables(tableNameFilter);
        } else {
            throw new SQLException("Unsupported INFORMATION_SCHEMA view. Supported: TABLES, COLUMNS");
        }
    }

    /**
     * Extracts the TABLE_NAME equality literal from an INFORMATION_SCHEMA query's WHERE clause,
     * returning it with LIKE wildcards escaped so it is passed downstream as an exact-match
     * pattern (getTables/getColumns treat '_' and '%' as wildcards). Returns {@code null} when
     * there is no WHERE clause.
     *
     * <p>Additional always-satisfied predicates ({@code TABLE_SCHEMA}/{@code TABLE_CATALOG}
     * equalities, common from BI/metadata layers) and trailing ORDER BY/GROUP BY/HAVING/LIMIT/
     * OFFSET clauses are tolerated and ignored. Genuinely result-changing predicates (a top-level
     * OR, a non-equality {@code TABLE_NAME} predicate such as LIKE/&lt;&gt;, or a filter on any
     * other column) are rejected rather than silently ignored.
     *
     * @throws SQLException if the WHERE clause contains an unsupported, result-changing predicate.
     */
    static String extractTableNameFilter(String sql) throws SQLException {
        Matcher whereMatcher = WHERE_CLAUSE.matcher(sql);
        if (!whereMatcher.find()) {
            return null; // no WHERE clause → no filter
        }
        String whereBody = whereMatcher.group(1).trim();
        // Strip trailing clauses that don't affect which rows are fetched (they are ignored, as the
        // pre-hardening handler did, rather than rejected).
        Matcher trailing = TRAILING_CLAUSE.matcher(whereBody);
        if (trailing.find()) {
            whereBody = whereBody.substring(0, trailing.start()).trim();
        }
        // Strip a trailing statement terminator, if any.
        while (whereBody.endsWith(";")) {
            whereBody = whereBody.substring(0, whereBody.length() - 1).trim();
        }
        if (whereBody.isEmpty()) {
            return null;
        }
        // A top-level OR can change the result set in ways this virtual view can't honor.
        if (TOP_LEVEL_OR.matcher(whereBody).find()) {
            throw new SQLException("Unsupported INFORMATION_SCHEMA predicate (OR not supported): '"
                    + whereBody + "'");
        }
        String tableName = null;
        for (String conjunct : AND_SPLIT.split(whereBody)) {
            String c = conjunct.trim();
            if (c.isEmpty()) continue;
            Matcher tn = TABLE_NAME_EQ.matcher(c);
            if (tn.matches()) {
                tableName = tn.group(1);
                continue;
            }
            if (IGNORABLE_EQ.matcher(c).matches()) {
                continue; // TABLE_SCHEMA / TABLE_CATALOG equality — always satisfied, ignore
            }
            throw new SQLException("Unsupported INFORMATION_SCHEMA predicate: '" + c
                    + "'. Only TABLE_NAME = '<name>' (optionally AND TABLE_SCHEMA/TABLE_CATALOG) is supported.");
        }
        return tableName != null ? escapeLikeWildcards(tableName) : null;
    }

    /** Escapes SQL LIKE wildcards ('\\', '%', '_') with a backslash for exact-match filtering. */
    private static String escapeLikeWildcards(String literal) {
        StringBuilder sb = new StringBuilder(literal.length());
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == '\\' || c == '%' || c == '_') sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Returns INFORMATION_SCHEMA.TABLES data.
     * <p>
     * Columns: TABLE_CATALOG, TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE, REMARKS
     */
    public ResultSet queryTables(String tableNameFilter) throws SQLException {
        List<String> columnNames = List.of(
                "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "TABLE_TYPE", "REMARKS");
        List<Map<String, String>> rows = new ArrayList<>();

        SalesforceMetaData metaData = (SalesforceMetaData) connection.getMetaData();
        ResultSet tablesRs = metaData.getTables(null, null,
                tableNameFilter != null ? tableNameFilter : "%",
                null);

        while (tablesRs.next()) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CATALOG", "salesforce");
            row.put("TABLE_SCHEMA", "public");
            row.put("TABLE_NAME", tablesRs.getString("TABLE_NAME"));
            String tableType = tablesRs.getString("TABLE_TYPE");
            row.put("TABLE_TYPE", tableType != null ? tableType : "BASE TABLE");
            row.put("REMARKS", tablesRs.getString("REMARKS"));
            rows.add(row);
        }
        tablesRs.close();

        return new SalesforceResultSet(columnNames, rows);
    }

    /**
     * Returns INFORMATION_SCHEMA.COLUMNS data.
     * <p>
     * Columns: TABLE_CATALOG, TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME,
     * ORDINAL_POSITION, COLUMN_DEFAULT, IS_NULLABLE, DATA_TYPE,
     * CHARACTER_MAXIMUM_LENGTH, NUMERIC_PRECISION, NUMERIC_SCALE
     */
    public ResultSet queryColumns(String tableNameFilter) throws SQLException {
        List<String> columnNames = List.of(
                "TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME",
                "ORDINAL_POSITION", "COLUMN_DEFAULT", "IS_NULLABLE", "DATA_TYPE",
                "CHARACTER_MAXIMUM_LENGTH", "NUMERIC_PRECISION", "NUMERIC_SCALE");
        List<Map<String, String>> rows = new ArrayList<>();

        SalesforceMetaData metaData = (SalesforceMetaData) connection.getMetaData();

        // A single getColumns() call with a wildcard table pattern batch-describes every object
        // via the Composite API (chunks of 25) in one shot. The previous code listed the tables
        // and then called getColumns() once PER table, issuing ~N describe round-trips — an N+1
        // over the table list that bypassed the existing batch-describe optimisation.
        String tablePattern = tableNameFilter != null ? tableNameFilter : "%";
        try (ResultSet colsRs = metaData.getColumns(null, null, tablePattern, "%")) {
            addColumnsFromResultSet(colsRs, rows);
        }

        return new SalesforceResultSet(columnNames, rows);
    }

    /**
     * Maps a (possibly multi-table) getColumns() result set into INFORMATION_SCHEMA.COLUMNS
     * rows. ORDINAL_POSITION restarts at 1 each time the TABLE_NAME changes (getColumns groups
     * its rows by table).
     */
    private void addColumnsFromResultSet(ResultSet colsRs, List<Map<String, String>> rows)
            throws SQLException {
        int ordinal = 1;
        String prevTable = null;

        while (colsRs.next()) {
            String tableName = colsRs.getString("TABLE_NAME");
            if (prevTable == null || !prevTable.equals(tableName)) {
                ordinal = 1;
                prevTable = tableName;
            }

            Map<String, String> row = new LinkedHashMap<>();
            row.put("TABLE_CATALOG", "salesforce");
            row.put("TABLE_SCHEMA", "public");
            row.put("TABLE_NAME", tableName);
            row.put("COLUMN_NAME", colsRs.getString("COLUMN_NAME"));
            row.put("ORDINAL_POSITION", String.valueOf(ordinal++));

            String defaultVal = colsRs.getString("COLUMN_DEF");
            row.put("COLUMN_DEFAULT", defaultVal != null ? defaultVal : "");

            int nullable = colsRs.getInt("NULLABLE");
            row.put("IS_NULLABLE", nullable == java.sql.DatabaseMetaData.columnNullable ? "YES" : "NO");

            String typeName = colsRs.getString("TYPE_NAME");
            row.put("DATA_TYPE", typeName != null ? typeName : "VARCHAR");

            String colSize = colsRs.getString("COLUMN_SIZE");
            row.put("CHARACTER_MAXIMUM_LENGTH", colSize != null ? colSize : "");

            String decimalDigits = colsRs.getString("DECIMAL_DIGITS");
            // For numeric precision, use COLUMN_SIZE
            row.put("NUMERIC_PRECISION", colSize != null ? colSize : "");
            row.put("NUMERIC_SCALE", decimalDigits != null ? decimalDigits : "");

            rows.add(row);
        }
    }
}
