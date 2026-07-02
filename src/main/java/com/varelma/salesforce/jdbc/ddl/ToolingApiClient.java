package com.varelma.salesforce.jdbc.ddl;

import com.varelma.salesforce.jdbc.SalesforceConnection;
import com.varelma.salesforce.jdbc.SalesforceConstants;
import com.varelma.salesforce.jdbc.JsonUtil;
import com.varelma.salesforce.jdbc.sql.SqlAst;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.SQLException;
import java.util.List;

/**
 * Executes DDL operations (CREATE TABLE, ALTER TABLE, DROP TABLE) via the
 * Salesforce Tooling API.
 * <p>
 * Maps SQL DDL to Salesforce custom object/field operations:
 * <ul>
 *   <li>CREATE TABLE → CustomObject + CustomField creation</li>
 *   <li>ALTER TABLE → CustomField add/drop/modify</li>
 *   <li>DROP TABLE → CustomObject deletion</li>
 * </ul>
 * Custom objects/fields are auto-suffixed with {@code __c} if not already present.
 */
public class ToolingApiClient {

    @FunctionalInterface
    public interface HttpSender {
        SalesforceConnection.HttpResult send(HttpRequest.Builder requestBuilder) throws SQLException;
    }

    private final HttpSender httpSender;
    private final String instanceUrl;
    private final String apiVersion;

    public ToolingApiClient(HttpSender httpSender, String instanceUrl, String apiVersion) {
        this.httpSender = httpSender;
        this.instanceUrl = instanceUrl;
        this.apiVersion = apiVersion;
    }

    // ─── Public API ──────────────────────────────────────────────────────

    /**
     * Creates a custom object and its fields from a CREATE TABLE statement.
     *
     * @throws SQLException if the Tooling API call fails
     */
    public void createTable(SqlAst.CreateTableStatement stmt) throws SQLException {
        String sfObjectName = ensureSuffix(stmt.table());
        String devName = stripSuffix(sfObjectName);
        String label = devName;
        String pluralLabel = devName + "s";

        // Step 1: Create the CustomObject
        String objectJson = "{"
                + "\"FullName\":\"" + JsonUtil.escapeJsonString(sfObjectName) + "\","
                + "\"Label\":\"" + JsonUtil.escapeJsonString(label) + "\","
                + "\"PluralLabel\":\"" + JsonUtil.escapeJsonString(pluralLabel) + "\","
                + "\"DeploymentStatus\":\"Deployed\","
                + "\"SharingModel\":\"ReadWrite\","
                + "\"NameFieldType\":\"AutoNumber\","
                + "\"NameFieldLabel\":\"Record Number\""
                + "}";

        SalesforceConnection.HttpResult result = toolingPost("CustomObject", objectJson);
        if (result.statusCode() != 201 && result.statusCode() != 200) {
            throw new SQLException("Failed to create CustomObject '" + sfObjectName
                    + "' (HTTP " + result.statusCode() + "): " + result.body());
        }

        // Determine which fields carry UNIQUE / PRIMARY KEY semantics from the table constraints.
        // PRIMARY KEY maps to externalId + unique; UNIQUE maps to unique. These are set directly
        // in the CustomField create metadata below rather than via a follow-up PATCH: the Tooling
        // API does NOT merge a partial Metadata compound field — a PATCH would replace the whole
        // field metadata and drop required attributes (label/type/length), failing the create.
        // SQL identifiers are case-insensitive, so constraint columns are matched to column
        // definitions case-insensitively — keys are normalized to lower case in both the constraint
        // sets and the per-column lookup. (An exact-case HashSet match would silently drop a
        // PRIMARY KEY(ID) against a column defined as `id`.)
        java.util.Set<String> uniqueFields = new java.util.HashSet<>();
        java.util.Set<String> externalIdFields = new java.util.HashSet<>();
        java.util.Set<String> definedFields = new java.util.HashSet<>();
        for (SqlAst.ColumnDefinition col : stmt.columns()) {
            definedFields.add(ensureSuffix(col.name()).toLowerCase(java.util.Locale.ROOT));
        }

        // Steps 2 is not atomic with step 1. If a field (or constraint validation) fails partway,
        // the already-created CustomObject would be left orphaned, so compensate by best-effort
        // dropping it before propagating the original error.
        try {
            for (SqlAst.TableConstraint constraint : stmt.constraints()) {
                boolean isPk = constraint.type() == SqlAst.ConstraintType.PRIMARY_KEY;
                boolean isUnique = constraint.type() == SqlAst.ConstraintType.UNIQUE;
                // FOREIGN KEY constraints are informational only in Salesforce (no real FK support).
                if (!isPk && !isUnique) continue;
                for (String colName : constraint.columns()) {
                    String key = ensureSuffix(colName).toLowerCase(java.util.Locale.ROOT);
                    if (!definedFields.contains(key)) {
                        // Fail loudly like the removed applyConstraint() path did, rather than
                        // silently creating a table without the requested key.
                        throw new SQLException("Constraint references unknown column: " + colName);
                    }
                    uniqueFields.add(key);
                    if (isPk) externalIdFields.add(key);
                }
            }
            // Step 2: Create each column as a CustomField, folding in any unique/externalId flags.
            for (SqlAst.ColumnDefinition col : stmt.columns()) {
                String f = ensureSuffix(col.name()).toLowerCase(java.util.Locale.ROOT);
                createField(sfObjectName, col, uniqueFields.contains(f), externalIdFields.contains(f));
            }
        } catch (SQLException e) {
            try {
                dropTable(new SqlAst.DropTableStatement(stmt.table(), true));
            } catch (Exception cleanupFailure) {
                e.addSuppressed(cleanupFailure); // keep the original error as the primary cause
            }
            throw e;
        }
    }

    /**
     * Applies alter actions from an ALTER TABLE statement.
     *
     * @return number of actions applied
     * @throws SQLException if the Tooling API call fails
     */
    public int alterTable(SqlAst.AlterTableStatement stmt) throws SQLException {
        String sfObjectName = ensureSuffix(stmt.table());
        int total = stmt.actions().size();
        int count = 0;
        // ALTER actions are not atomic: Salesforce has no multi-field transaction. Track the
        // already-applied actions so a mid-list failure reports which ones stuck, making a retry
        // of the corrected statement actionable (the applied actions must be removed first).
        List<String> applied = new java.util.ArrayList<>();

        try {
            for (SqlAst.AlterAction action : stmt.actions()) {
                if (action instanceof SqlAst.AddColumn add) {
                    createField(sfObjectName, add.column());
                    applied.add("ADD " + add.column().name());
                    count++;
                } else if (action instanceof SqlAst.DropColumn drop) {
                    deleteField(sfObjectName, drop.column());
                    applied.add("DROP " + drop.column());
                    count++;
                } else if (action instanceof SqlAst.ModifyColumn modify) {
                    modifyField(sfObjectName, modify.column());
                    applied.add("MODIFY " + modify.column().name());
                    count++;
                } else if (action instanceof SqlAst.RenameColumn) {
                    throw new SQLException("RENAME COLUMN is not supported by Salesforce. "
                            + "Drop and recreate the field instead.");
                }
            }
        } catch (SQLException e) {
            if (count > 0) {
                throw new SQLException(e.getMessage() + " [" + count + " of " + total
                        + " ALTER actions were already applied: " + String.join(", ", applied)
                        + "; the statement is partially applied]", e.getSQLState(), e);
            }
            throw e;
        }

        return count;
    }

    /**
     * Drops a custom object from a DROP TABLE statement.
     *
     * @throws SQLException if the Tooling API call fails (unless IF EXISTS and object not found)
     */
    public void dropTable(SqlAst.DropTableStatement stmt) throws SQLException {
        String sfObjectName = ensureSuffix(stmt.table());
        String devName = stripSuffix(sfObjectName);

        // Query the CustomObject ID
        String objectId = queryCustomObjectId(devName);

        if (objectId == null) {
            if (stmt.ifExists()) {
                return; // silently ignore
            }
            throw new SQLException("Custom object '" + sfObjectName + "' not found");
        }

        // DELETE the CustomObject
        SalesforceConnection.HttpResult result = toolingDelete("CustomObject", objectId);
        if (result.statusCode() != 204 && result.statusCode() != 200) {
            throw new SQLException("Failed to drop CustomObject '" + sfObjectName
                    + "' (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    // ─── Field operations ────────────────────────────────────────────────

    private void createField(String objectName, SqlAst.ColumnDefinition col) throws SQLException {
        createField(objectName, col, false, false);
    }

    private void createField(String objectName, SqlAst.ColumnDefinition col,
                             boolean unique, boolean externalId) throws SQLException {
        String fieldName = ensureSuffix(col.name());
        String fullName = objectName + "." + fieldName;
        String label = stripSuffix(fieldName);

        FieldTypeMapping mapping = mapSqlType(col);

        StringBuilder metadataJson = new StringBuilder();
        metadataJson.append("{");
        metadataJson.append("\"label\":\"").append(JsonUtil.escapeJsonString(label)).append("\",");
        metadataJson.append("\"type\":\"").append(JsonUtil.escapeJsonString(mapping.sfType)).append("\"");

        if (unique) {
            metadataJson.append(",\"unique\":true");
        }
        if (externalId) {
            metadataJson.append(",\"externalId\":true");
        }
        if (mapping.length != null) {
            metadataJson.append(",\"length\":").append(mapping.length);
        }
        if (mapping.precision != null) {
            metadataJson.append(",\"precision\":").append(mapping.precision);
        }
        if (mapping.scale != null) {
            metadataJson.append(",\"scale\":").append(mapping.scale);
        }
        if (!col.nullable()) {
            metadataJson.append(",\"required\":true");
        }
        if (col.defaultValue() != null) {
            // Salesforce treats a CustomField's defaultValue as a FORMULA expression, not a
            // literal. So the value must be a valid formula token:
            //   Checkbox → boolean literal (true/false, unquoted)
            //   Number   → numeric literal (unquoted)
            //   Date     → a Date-typed formula, e.g. DATE(2025,1,1) or TODAY()
            //   DateTime → a DateTime-typed formula, e.g. DATETIMEVALUE("2025-01-01 00:00:00")
            //   text/other → a formula STRING literal, i.e. the value wrapped in quotes.
            // Emitting a bare "active" made Salesforce evaluate it as an identifier/field ref, and
            // wrapping a date literal in quotes fails Date/DateTime type-checking.
            String dv = col.defaultValue();
            if ("Checkbox".equals(mapping.sfType)) {
                metadataJson.append(",\"defaultValue\":").append(dv);
            } else if ("Number".equals(mapping.sfType)) {
                metadataJson.append(",\"defaultValue\":").append(dv);
            } else if ("Date".equals(mapping.sfType)) {
                String formula = dateDefaultFormula(dv, fullName);
                metadataJson.append(",\"defaultValue\":\"")
                        .append(JsonUtil.escapeJsonString(formula)).append("\"");
            } else if ("DateTime".equals(mapping.sfType)) {
                String formula = dateTimeDefaultFormula(dv, fullName);
                metadataJson.append(",\"defaultValue\":\"")
                        .append(JsonUtil.escapeJsonString(formula)).append("\"");
            } else {
                // Salesforce formula string literals have no escape for an embedded double quote,
                // so a value containing one cannot be represented — reject it explicitly rather
                // than emit a malformed formula that fails field creation (and drops the object).
                if (dv.indexOf('"') >= 0) {
                    throw new SQLException("DEFAULT value for field '" + fullName
                            + "' contains a double quote, which Salesforce default-value formulas"
                            + " cannot represent: " + dv);
                }
                String formulaLiteral = "\"" + dv + "\""; // formula-level quotes around the value
                metadataJson.append(",\"defaultValue\":\"")
                        .append(JsonUtil.escapeJsonString(formulaLiteral)).append("\"");
            }
        } else if ("Checkbox".equals(mapping.sfType)) {
            // Checkbox requires a default value
            metadataJson.append(",\"defaultValue\":false");
        }
        // LongTextArea requires visibleLines
        if ("LongTextArea".equals(mapping.sfType)) {
            metadataJson.append(",\"visibleLines\":5");
        }

        metadataJson.append("}");

        String fieldJson = "{"
                + "\"FullName\":\"" + JsonUtil.escapeJsonString(fullName) + "\","
                + "\"Metadata\":" + metadataJson
                + "}";

        SalesforceConnection.HttpResult result = toolingPost("CustomField", fieldJson);
        if (result.statusCode() != 201 && result.statusCode() != 200) {
            throw new SQLException("Failed to create field '" + fullName
                    + "' (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    private void deleteField(String objectName, String columnName) throws SQLException {
        String fieldName = ensureSuffix(columnName);
        String fieldId = queryCustomFieldId(objectName, stripSuffix(fieldName));

        if (fieldId == null) {
            throw new SQLException("Field '" + fieldName + "' not found on object '" + objectName + "'");
        }

        SalesforceConnection.HttpResult result = toolingDelete("CustomField", fieldId);
        if (result.statusCode() != 204 && result.statusCode() != 200) {
            throw new SQLException("Failed to drop field '" + fieldName
                    + "' (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    private void modifyField(String objectName, SqlAst.ColumnDefinition col) throws SQLException {
        String fieldName = ensureSuffix(col.name());
        String fieldId = queryCustomFieldId(objectName, stripSuffix(fieldName));

        if (fieldId == null) {
            throw new SQLException("Field '" + fieldName + "' not found on object '" + objectName + "'");
        }

        FieldTypeMapping mapping = mapSqlType(col);

        StringBuilder metadataJson = new StringBuilder();
        metadataJson.append("{");
        metadataJson.append("\"type\":\"").append(JsonUtil.escapeJsonString(mapping.sfType)).append("\"");
        if (mapping.length != null) {
            metadataJson.append(",\"length\":").append(mapping.length);
        }
        if (mapping.precision != null) {
            metadataJson.append(",\"precision\":").append(mapping.precision);
        }
        if (mapping.scale != null) {
            metadataJson.append(",\"scale\":").append(mapping.scale);
        }
        metadataJson.append("}");

        String patchJson = "{\"Metadata\":" + metadataJson + "}";

        SalesforceConnection.HttpResult result = toolingPatch("CustomField", fieldId, patchJson);
        if (result.statusCode() != 204 && result.statusCode() != 200) {
            throw new SQLException("Failed to modify field '" + fieldName
                    + "' (HTTP " + result.statusCode() + "): " + result.body());
        }
    }

    // ─── DEFAULT value formulas ──────────────────────────────────────────

    private static final java.util.regex.Pattern ISO_DATE =
            java.util.regex.Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");
    private static final java.util.regex.Pattern ISO_DATETIME =
            java.util.regex.Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2})(?::(\\d{2}))?.*");

    /**
     * Builds a Date-typed default-value formula from a SQL DEFAULT literal. ISO {@code yyyy-MM-dd}
     * maps to {@code DATE(y,m,d)}; {@code CURRENT_DATE}/{@code TODAY} maps to {@code TODAY()}.
     */
    private static String dateDefaultFormula(String dv, String fullName) throws SQLException {
        String v = dv.trim();
        if (v.equalsIgnoreCase("CURRENT_DATE") || v.equalsIgnoreCase("TODAY")
                || v.equalsIgnoreCase("TODAY()")) {
            return "TODAY()";
        }
        java.util.regex.Matcher m = ISO_DATE.matcher(v);
        if (m.matches()) {
            return "DATE(" + Integer.parseInt(m.group(1)) + "," + Integer.parseInt(m.group(2))
                    + "," + Integer.parseInt(m.group(3)) + ")";
        }
        throw new SQLException("DEFAULT value for DATE field '" + fullName
                + "' must be an ISO date (yyyy-MM-dd) or CURRENT_DATE: " + dv);
    }

    /**
     * Builds a DateTime-typed default-value formula from a SQL DEFAULT literal. ISO date/datetime
     * maps to {@code DATETIMEVALUE("yyyy-MM-dd HH:mm:ss")}; {@code CURRENT_TIMESTAMP}/{@code NOW}
     * maps to {@code NOW()}.
     */
    private static String dateTimeDefaultFormula(String dv, String fullName) throws SQLException {
        String v = dv.trim();
        if (v.equalsIgnoreCase("CURRENT_TIMESTAMP") || v.equalsIgnoreCase("NOW")
                || v.equalsIgnoreCase("NOW()")) {
            return "NOW()";
        }
        java.util.regex.Matcher m = ISO_DATETIME.matcher(v);
        if (m.matches()) {
            String sec = m.group(6) != null ? m.group(6) : "00";
            return "DATETIMEVALUE(\"" + m.group(1) + "-" + m.group(2) + "-" + m.group(3)
                    + " " + m.group(4) + ":" + m.group(5) + ":" + sec + "\")";
        }
        java.util.regex.Matcher d = ISO_DATE.matcher(v);
        if (d.matches()) {
            return "DATETIMEVALUE(\"" + d.group(1) + "-" + d.group(2) + "-" + d.group(3)
                    + " 00:00:00\")";
        }
        throw new SQLException("DEFAULT value for DATETIME field '" + fullName
                + "' must be an ISO date/datetime or CURRENT_TIMESTAMP: " + dv);
    }

    // ─── SQL Type → Salesforce Type Mapping ──────────────────────────────

    record FieldTypeMapping(String sfType, Integer length, Integer precision, Integer scale) {}

    FieldTypeMapping mapSqlType(SqlAst.ColumnDefinition col) {
        String sqlType = col.dataType().toUpperCase(java.util.Locale.ROOT);
        return switch (sqlType) {
            case "VARCHAR" -> {
                int len = col.length() != null ? col.length() : 255;
                if (len > 255) {
                    // LongTextArea caps at 131072 in Salesforce; clamp so the create isn't
                    // rejected with an opaque "length out of range" error.
                    yield new FieldTypeMapping("LongTextArea", Math.min(len, 131072), null, null);
                }
                yield new FieldTypeMapping("Text", Math.max(1, len), null, null);
            }
            case "TEXT", "CLOB" -> new FieldTypeMapping("LongTextArea", 32768, null, null);
            case "INT", "INTEGER", "SMALLINT" -> new FieldTypeMapping("Number", null, 18, 0);
            case "BIGINT" -> new FieldTypeMapping("Number", null, 18, 0);
            case "DECIMAL", "NUMERIC" -> {
                // Salesforce Number fields allow at most 18 total digits with scale < precision.
                // Clamp so standard migration types like DECIMAL(38,x) aren't rejected outright
                // (mirrors the VARCHAR length clamp above). Missing scale defaults to 0 per SQL.
                int p = col.precision() != null ? col.precision() : 18;
                int s = col.scale() != null ? col.scale() : 0;
                if (s < 0) s = 0;
                s = Math.min(s, 17);
                p = Math.min(p, 18);
                if (s >= p) s = p - 1;
                yield new FieldTypeMapping("Number", null, p, s);
            }
            case "FLOAT", "DOUBLE" -> new FieldTypeMapping("Number", null, 18, 2);
            case "BOOLEAN" -> new FieldTypeMapping("Checkbox", null, null, null);
            case "DATE" -> new FieldTypeMapping("Date", null, null, null);
            case "TIMESTAMP", "DATETIME" -> new FieldTypeMapping("DateTime", null, null, null);
            case "BLOB" -> new FieldTypeMapping("LongTextArea", 32768, null, null);
            default -> new FieldTypeMapping("Text", 255, null, null);
        };
    }

    // ─── Tooling API HTTP helpers ────────────────────────────────────────

    private SalesforceConnection.HttpResult toolingPost(String entity, String jsonBody) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/tooling/sobjects/" + entity + "/";
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        return httpSender.send(req);
    }

    private SalesforceConnection.HttpResult toolingDelete(String entity, String id) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/tooling/sobjects/" + entity + "/" + id;
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .DELETE();
        return httpSender.send(req);
    }

    private SalesforceConnection.HttpResult toolingPatch(String entity, String id, String jsonBody) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/tooling/sobjects/" + entity + "/" + id;
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(jsonBody));
        return httpSender.send(req);
    }

    private SalesforceConnection.HttpResult toolingQuery(String soql) throws SQLException {
        String url = instanceUrl + "/services/data/" + apiVersion + "/tooling/query/?q="
                + java.net.URLEncoder.encode(soql, java.nio.charset.StandardCharsets.UTF_8);
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET();
        return httpSender.send(req);
    }

    /**
     * Queries the Tooling API for a CustomObject ID by developer name.
     *
     * @return the object ID, or null if not found
     */
    String queryCustomObjectId(String developerName) throws SQLException {
        String soql = "SELECT Id FROM CustomObject WHERE DeveloperName = '" + escapeSoql(developerName) + "'";
        SalesforceConnection.HttpResult result = toolingQuery(soql);
        if (result.statusCode() != 200) {
            throw new SQLException("Tooling query failed: " + result.body());
        }
        return extractIdFromQueryResult(result.body());
    }

    /**
     * Queries the Tooling API for a CustomField ID by object name and field developer name.
     *
     * @return the field ID, or null if not found
     */
    String queryCustomFieldId(String objectName, String fieldDevName) throws SQLException {
        // CustomField.TableEnumOrId for a CUSTOM object is the object's 15-char record Id, not
        // its API name. Filtering on the API name (e.g. 'MyObject__c') therefore matched nothing.
        // Resolve the CustomObject Id first (DeveloperName has no __c suffix), then filter on it.
        String objectId = queryCustomObjectId(stripSuffix(objectName));
        if (objectId == null) return null;
        String soql = "SELECT Id FROM CustomField WHERE DeveloperName = '" + escapeSoql(fieldDevName)
                + "' AND TableEnumOrId = '" + escapeSoql(objectId) + "'";
        SalesforceConnection.HttpResult result = toolingQuery(soql);
        if (result.statusCode() != 200) {
            throw new SQLException("Tooling query failed: " + result.body());
        }
        return extractIdFromQueryResult(result.body());
    }

    /**
     * Escapes a value for safe use in SOQL queries.
     * Escapes single quotes by doubling them and validates input contains only safe characters.
     *
     * @param value the value to escape
     * @return the escaped value
     * @throws SQLException if the value contains unsafe characters
     */
    private static String escapeSoql(String value) throws SQLException {
        if (value == null) {
            return "";
        }
        // Validate that the value contains only safe characters [a-zA-Z0-9_]
        if (!value.matches("[a-zA-Z0-9_]*")) {
            throw new SQLException("Invalid character in SOQL identifier: " + value);
        }
        // Escape single quotes by doubling them
        return value.replace("'", "''");
    }

    // ─── Name normalisation ─────────────────────────────────────────────

    /** Ensures a name ends with __c (Salesforce custom suffix). */
    public static String ensureSuffix(String name) {
        return name.endsWith("__c") ? name : name + "__c";
    }

    /** Strips the __c suffix if present. */
    public static String stripSuffix(String name) {
        return name.endsWith("__c") ? name.substring(0, name.length() - 3) : name;
    }

    // ─── JSON helpers ───────────────────────────────────────────────────

    /**
     * Extracts the first "Id" value from a Tooling API query result.
     */
    static String extractIdFromQueryResult(String json) {
        // Look for "Id" : "xxx" in the records array
        int recordsIdx = json.indexOf("\"records\"");
        if (recordsIdx < 0) return null;

        int idIdx = json.indexOf("\"Id\"", recordsIdx);
        if (idIdx < 0) {
            // Try lowercase
            idIdx = json.indexOf("\"id\"", recordsIdx);
        }
        if (idIdx < 0) return null;

        int colon = json.indexOf(':', idIdx);
        if (colon < 0) return null;

        int quoteStart = json.indexOf('"', colon + 1);
        if (quoteStart < 0) return null;

        int quoteEnd = json.indexOf('"', quoteStart + 1);
        if (quoteEnd < 0) return null;

        return json.substring(quoteStart + 1, quoteEnd);
    }
}
