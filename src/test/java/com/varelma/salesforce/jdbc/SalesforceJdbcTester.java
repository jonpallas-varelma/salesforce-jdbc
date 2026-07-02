package com.varelma.salesforce.jdbc;

import java.sql.*;
import java.util.Properties;

/**
 * Manual test harness for the Salesforce JDBC driver.
 *
 * Reads credentials from ~/.vault/vault.json.enc (plaintext JSON in MVP).
 *
 * Usage:
 *   mvn compile test-compile exec:java \
 *       -Dexec.mainClass=com.varelma.salesforce.jdbc.SalesforceJdbcTester \
 *       -Dexec.classpathScope=test \
 *       -Dexec.args="<mode>"
 *
 * Modes:
 *   connect  — (default) Check connection, print metadata, query 5 Account records
 *   insert   — Insert a single Account record and verify it
 *   load     — Insert 1000 simulated Account records with progress
 *   tables   — List all queryable Salesforce sObjects (tables)
 *   columns  — List columns for an sObject (default: Account)
 *   keys     — List primary, imported & exported keys (default: Contact)
 *   indexes  — List indexes for an sObject (default: Account)
 */
public class SalesforceJdbcTester {

    private static final String[] INDUSTRIES = {
            "Technology", "Finance", "Healthcare", "Manufacturing",
            "Retail", "Energy", "Education", "Media"
    };

    private static final String[] TYPES = {
            "Customer", "Partner", "Prospect", "Competitor"
    };

    public static void main(String[] args) throws Exception {
        String mode = (args.length > 0) ? args[0].toLowerCase() : "connect";

        // ── 1. Load credentials from vault ───────────────────────────
        System.out.println("Loading credentials from vault...");
        VaultReader vault = VaultReader.load(null);

        Properties props = new Properties();
        props.setProperty("authFlow",      getOrDefault(vault, "authFlow",      "password"));
        props.setProperty("clientId",      getRequired(vault,  "clientId"));
        props.setProperty("clientSecret",  getOrDefault(vault, "clientSecret",  ""));
        props.setProperty("username",      getRequired(vault,  "username"));
        props.setProperty("password",      getOrDefault(vault, "password",      ""));
        props.setProperty("securityToken", getOrDefault(vault, "securityToken", ""));
        props.setProperty("loginUrl",      getOrDefault(vault, "loginUrl",      "https://login.salesforce.com"));

        // ── 2. Connect ────────────────────────────────────────────────
        System.out.println("Connecting to Salesforce (" + props.getProperty("loginUrl") + ")...");
        long t0 = System.currentTimeMillis();

        try (Connection conn = DriverManager.getConnection("jdbc:salesforce:", props)) {
            long elapsed = System.currentTimeMillis() - t0;
            System.out.println("Connected in " + elapsed + " ms");
            System.out.println();

            // ── 3. Dispatch to requested mode ────────────────────────
            switch (mode) {
                case "connect":
                    testConnection(conn);
                    break;
                case "insert":
                    testInsertOne(conn);
                    break;
                case "load":
                    testLoadSimulated(conn);
                    break;
                case "tables":
                    testListTables(conn);
                    break;
                case "columns":
                    testListColumns(conn, args.length > 1 ? args[1] : "Account");
                    break;
                case "keys":
                    testListKeys(conn, args.length > 1 ? args[1] : "Contact");
                    break;
                case "indexes":
                    testListIndexes(conn, args.length > 1 ? args[1] : "Account");
                    break;
                default:
                    printUsage();
                    System.exit(1);
            }

        } catch (SQLException e) {
            System.err.println("ERROR: " + e.getMessage());
            if (e.getCause() != null) {
                System.err.println("Caused by: " + e.getCause().getMessage());
            }
            System.exit(1);
        }
    }

    // ─── Mode: connect ──────────────────────────────────────────────

    /**
     * Checks the connection by printing driver/database metadata,
     * then queries 5 Account records.
     */
    private static void testConnection(Connection conn) throws SQLException {
        System.out.println("=== MODE: connect ===");
        System.out.println();

        // Print driver / database metadata
        DatabaseMetaData meta = conn.getMetaData();
        System.out.println("Driver:   " + meta.getDriverName() + " " + meta.getDriverVersion());
        System.out.println("Database: " + meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
        System.out.println();

        // Query 5 Account records
        String soql = "SELECT Id, Name, Industry FROM Account LIMIT 5";
        System.out.println("Query: " + soql);
        System.out.println("-".repeat(80));

        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(soql)) {

            ResultSetMetaData rsMeta = rs.getMetaData();
            int colCount = rsMeta.getColumnCount();

            // Print column headers
            for (int i = 1; i <= colCount; i++) {
                System.out.printf("%-30s", rsMeta.getColumnName(i));
            }
            System.out.println();
            System.out.println("-".repeat(80));

            // Print rows
            int rowCount = 0;
            while (rs.next()) {
                for (int i = 1; i <= colCount; i++) {
                    String val = rs.getString(i);
                    System.out.printf("%-30s", val != null ? val : "(null)");
                }
                System.out.println();
                rowCount++;
            }

            System.out.println("-".repeat(80));
            System.out.println(rowCount + " row(s) returned.");
        }
    }

    // ─── Mode: insert ───────────────────────────────────────────────

    /**
     * Inserts a single Account record, prints the generated ID,
     * then verifies it by querying it back.
     */
    private static void testInsertOne(Connection conn) throws SQLException {
        System.out.println("=== MODE: insert ===");
        System.out.println();

        try (Statement stmt = conn.createStatement()) {
            String insertSql = "INSERT INTO Account (Name, Industry) VALUES ('JDBC Test Account', 'Technology')";
            System.out.println("SQL: " + insertSql);

            int rows = stmt.executeUpdate(insertSql);
            System.out.println(rows + " row(s) inserted.");

            // Get the new record ID
            ResultSet keys = stmt.getGeneratedKeys();
            if (keys.next()) {
                String newId = keys.getString("Id");
                System.out.println("New record ID: " + newId);

                // Verify by querying the new record
                System.out.println();
                System.out.println("Verifying INSERT with SELECT...");
                try (ResultSet verify = stmt.executeQuery(
                        "SELECT Id, Name, Industry FROM Account WHERE Id = '" + newId + "'")) {
                    if (verify.next()) {
                        System.out.println("  Id:       " + verify.getString("Id"));
                        System.out.println("  Name:     " + verify.getString("Name"));
                        System.out.println("  Industry: " + verify.getString("Industry"));
                    }
                }
            }

            System.out.println();
            System.out.println("INSERT test complete.");
        }
    }

    // ─── Mode: load ─────────────────────────────────────────────────

    /**
     * Inserts 1000 simulated Account records with varied data.
     * Prints progress every 100 records. Continues on error.
     */
    private static void testLoadSimulated(Connection conn) throws SQLException {
        System.out.println("=== MODE: load ===");
        System.out.println();

        int total = 1000;
        int successCount = 0;
        int failCount = 0;
        long startTime = System.currentTimeMillis();

        try (Statement stmt = conn.createStatement()) {
            for (int i = 1; i <= total; i++) {
                String name = String.format("Simulated Account %04d", i);
                String industry = INDUSTRIES[i % INDUSTRIES.length];
                String type = TYPES[i % TYPES.length];

                String insertSql = String.format(
                        "INSERT INTO Account (Name, Industry, Type) VALUES ('%s', '%s', '%s')",
                        name, industry, type);

                try {
                    stmt.executeUpdate(insertSql);
                    successCount++;
                } catch (SQLException e) {
                    failCount++;
                    if (failCount <= 5) {
                        System.err.println("  FAIL [" + i + "]: " + e.getMessage());
                    } else if (failCount == 6) {
                        System.err.println("  ... suppressing further error details");
                    }
                }

                // Progress update every 100 records
                if (i % 100 == 0) {
                    long elapsed = System.currentTimeMillis() - startTime;
                    System.out.printf("  Inserted %d/%d (%.1f sec)%n", i, total, elapsed / 1000.0);
                }
            }
        }

        long totalTime = System.currentTimeMillis() - startTime;
        System.out.println();
        System.out.println("=".repeat(60));
        System.out.println("Load complete.");
        System.out.printf("  Success: %d%n", successCount);
        System.out.printf("  Failed:  %d%n", failCount);
        System.out.printf("  Time:    %.1f seconds%n", totalTime / 1000.0);
        System.out.printf("  Rate:    %.1f records/sec%n", successCount / (totalTime / 1000.0));
        System.out.println("=".repeat(60));
    }

    // ─── Mode: tables ─────────────────────────────────────────────

    /**
     * Lists all queryable sObjects (tables) via DatabaseMetaData.getTables().
     */
    private static void testListTables(Connection conn) throws SQLException {
        System.out.println("=== MODE: tables ===");
        System.out.println();

        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(null, null, "%", null)) {
            System.out.printf("%-40s %-10s %s%n", "TABLE_NAME", "TYPE", "REMARKS");
            System.out.println("-".repeat(80));

            int count = 0;
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                String type = rs.getString("TABLE_TYPE");
                String remarks = rs.getString("REMARKS");
                System.out.printf("%-40s %-10s %s%n", name, type, remarks != null ? remarks : "");
                count++;
            }

            System.out.println("-".repeat(80));
            System.out.println(count + " table(s) found.");
        }
    }

    // ─── Mode: columns ────────────────────────────────────────────

    /**
     * Lists all columns for a given sObject via DatabaseMetaData.getColumns().
     */
    private static void testListColumns(Connection conn, String tableName) throws SQLException {
        System.out.println("=== MODE: columns (table: " + tableName + ") ===");
        System.out.println();

        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getColumns(null, null, tableName, "%")) {
            System.out.printf("%-30s %-15s %-10s %-6s %-5s %s%n",
                    "COLUMN_NAME", "TYPE_NAME", "DATA_TYPE", "SIZE", "NULL?", "REMARKS");
            System.out.println("-".repeat(100));

            int count = 0;
            while (rs.next()) {
                String colName  = rs.getString("COLUMN_NAME");
                String typeName = rs.getString("TYPE_NAME");
                String dataType = rs.getString("DATA_TYPE");
                String colSize  = rs.getString("COLUMN_SIZE");
                String nullable = rs.getString("IS_NULLABLE");
                String remarks  = rs.getString("REMARKS");
                System.out.printf("%-30s %-15s %-10s %-6s %-5s %s%n",
                        colName, typeName, dataType, colSize, nullable, remarks != null ? remarks : "");
                count++;
            }

            System.out.println("-".repeat(100));
            System.out.println(count + " column(s) found.");
        }
    }

    // ─── Mode: keys ───────────────────────────────────────────────

    /**
     * Lists primary keys, imported keys (FK), and exported keys for a given sObject.
     */
    private static void testListKeys(Connection conn, String tableName) throws SQLException {
        System.out.println("=== MODE: keys (table: " + tableName + ") ===");
        System.out.println();

        DatabaseMetaData meta = conn.getMetaData();

        // Primary Keys
        System.out.println("── Primary Keys ──");
        try (ResultSet rs = meta.getPrimaryKeys(null, null, tableName)) {
            while (rs.next()) {
                System.out.printf("  PK: %s.%s  (name: %s)%n",
                        rs.getString("TABLE_NAME"),
                        rs.getString("COLUMN_NAME"),
                        rs.getString("PK_NAME"));
            }
        }
        System.out.println();

        // Imported Keys (foreign keys FROM this table TO other tables)
        System.out.println("── Imported Keys (this table references) ──");
        try (ResultSet rs = meta.getImportedKeys(null, null, tableName)) {
            int count = 0;
            while (rs.next()) {
                System.out.printf("  FK: %s.%s → %s.%s  (name: %s)%n",
                        rs.getString("FKTABLE_NAME"),
                        rs.getString("FKCOLUMN_NAME"),
                        rs.getString("PKTABLE_NAME"),
                        rs.getString("PKCOLUMN_NAME"),
                        rs.getString("FK_NAME"));
                count++;
            }
            if (count == 0) System.out.println("  (none)");
        }
        System.out.println();

        // Exported Keys (foreign keys FROM other tables TO this table)
        System.out.println("── Exported Keys (other tables reference this) ──");
        try (ResultSet rs = meta.getExportedKeys(null, null, tableName)) {
            int count = 0;
            while (rs.next()) {
                System.out.printf("  FK: %s.%s → %s.%s  (name: %s)%n",
                        rs.getString("FKTABLE_NAME"),
                        rs.getString("FKCOLUMN_NAME"),
                        rs.getString("PKTABLE_NAME"),
                        rs.getString("PKCOLUMN_NAME"),
                        rs.getString("FK_NAME"));
                count++;
            }
            if (count == 0) System.out.println("  (none)");
        }
    }

    // ─── Mode: indexes ────────────────────────────────────────────

    /**
     * Lists all indexes for a given sObject via DatabaseMetaData.getIndexInfo().
     */
    private static void testListIndexes(Connection conn, String tableName) throws SQLException {
        System.out.println("=== MODE: indexes (table: " + tableName + ") ===");
        System.out.println();

        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getIndexInfo(null, null, tableName, false, true)) {
            System.out.printf("%-30s %-40s %-10s%n", "COLUMN_NAME", "INDEX_NAME", "UNIQUE?");
            System.out.println("-".repeat(80));

            int count = 0;
            while (rs.next()) {
                String colName   = rs.getString("COLUMN_NAME");
                String indexName = rs.getString("INDEX_NAME");
                String nonUnique = rs.getString("NON_UNIQUE");
                String isUnique  = "false".equals(nonUnique) ? "YES" : "NO";
                System.out.printf("%-30s %-40s %-10s%n", colName, indexName, isUnique);
                count++;
            }

            System.out.println("-".repeat(80));
            System.out.println(count + " index(es) found.");
        }
    }

    // ─── Usage ──────────────────────────────────────────────────────

    private static void printUsage() {
        System.err.println("Unknown mode. Available modes:");
        System.err.println("  connect  — Check connection and query 5 Account records (default)");
        System.err.println("  insert   — Insert a single Account record and verify");
        System.err.println("  load     — Insert 1000 simulated Account records");
        System.err.println("  tables   — List all queryable Salesforce sObjects (tables)");
        System.err.println("  columns  — List columns for an sObject (default: Account)");
        System.err.println("  keys     — List primary, imported & exported keys (default: Contact)");
        System.err.println("  indexes  — List indexes for an sObject (default: Account)");
        System.err.println();
        System.err.println("Usage:");
        System.err.println("  mvn compile test-compile exec:java \\");
        System.err.println("      -Dexec.mainClass=com.varelma.salesforce.jdbc.SalesforceJdbcTester \\");
        System.err.println("      -Dexec.classpathScope=test \\");
        System.err.println("      -Dexec.args=\"<mode> [tableName]\"");
    }

    // ─── Helpers ────────────────────────────────────────────────────

    private static String getRequired(VaultReader vault, String key) {
        String val = vault.get(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Missing required vault key: " + key);
        }
        return val;
    }

    private static String getOrDefault(VaultReader vault, String key, String defaultValue) {
        String val = vault.get(key);
        return (val != null && !val.isBlank()) ? val : defaultValue;
    }
}
