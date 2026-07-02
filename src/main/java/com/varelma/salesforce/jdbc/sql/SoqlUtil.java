package com.varelma.salesforce.jdbc.sql;

import java.sql.SQLException;
import java.util.regex.Pattern;

/**
 * Utilities for safely emitting SOQL.
 *
 * <p>SOQL string literals use backslash escaping (the same scheme as Apex string
 * literals), not standard-SQL quote doubling. The reserved characters that must be
 * escaped inside a single-quoted SOQL literal are, per Salesforce's SOQL/SOSL
 * grammar: {@code \n \r \t \b \f " ' \}. Crucially the backslash itself must be
 * escaped, and it must be escaped <em>first</em> so that the escapes introduced for
 * the other characters are not themselves re-escaped.</p>
 *
 * <p>Escaping only the single quote (the historical {@code replace("'", "\\'")})
 * left literal backslashes untouched, which both broke legitimate values containing
 * a backslash and opened a SOQL-injection hole: a value ending in {@code \} would
 * combine with the appended closing quote to escape it, letting the remainder of the
 * value break out of the string literal. Centralising the rule here keeps every
 * literal-emitting code path consistent.</p>
 */
public final class SoqlUtil {

    private SoqlUtil() {}

    /**
     * Escapes a string for safe inclusion inside a single-quoted SOQL string literal.
     * Does not add the surrounding quotes; see {@link #quote(String)}.
     */
    public static String escapeStringLiteral(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\'' -> sb.append("\\'");
                case '"'  -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default   -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Wraps a value as a quoted, escaped SOQL string literal: {@code 'escaped'}. */
    public static String quote(String value) {
        return "'" + escapeStringLiteral(value) + "'";
    }

    // ISO-8601 date (YYYY-MM-DD) and dateTime with an explicit zone (…Z or ±HH[:]MM).
    private static final Pattern DATE_LITERAL = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DATETIME_LITERAL =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})");

    /**
     * True when a string value is shaped like a SOQL date or dateTime literal, which
     * SOQL requires to be emitted <em>unquoted</em> (e.g. {@code WHERE CloseDate >
     * 2024-01-01} or {@code WHERE CreatedDate > 2024-01-01T00:00:00Z}). dateTime shapes
     * must carry an explicit zone, otherwise Salesforce rejects them.
     *
     * <p>Note: without column type metadata this is a heuristic — a text field compared
     * to a date-shaped string is rare but would be emitted unquoted. Date/dateTime field
     * filtering, which is overwhelmingly more common and was previously always broken
     * (quoted), is the case this fixes.</p>
     */
    public static boolean isDateOrDateTimeLiteral(String value) {
        return DATE_LITERAL.matcher(value).matches() || DATETIME_LITERAL.matcher(value).matches();
    }

    /**
     * Returns the SOQL representation of a string-typed literal: an unquoted date/dateTime
     * literal when the value is date-shaped (see {@link #isDateOrDateTimeLiteral}),
     * otherwise a quoted, escaped string literal.
     */
    public static String literal(String value) {
        return isDateOrDateTimeLiteral(value) ? value : quote(value);
    }

    // ─── Identifier / Id validation (defence in depth for SOQL and REST URLs) ──────

    // One identifier segment: a Salesforce API name. Starts with a letter, then
    // letters/digits/underscores. Covers standard and custom (__c/__r/__x/__mdt/__e/__b)
    // names since the suffix is just more [A-Za-z0-9_]. '.' separates relationship segments.
    private static final Pattern IDENTIFIER_SEGMENT = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    // A Salesforce record Id is 15 or 18 case-sensitive alphanumeric characters.
    private static final Pattern SALESFORCE_ID = Pattern.compile("[a-zA-Z0-9]{15,18}");

    /** True if {@code name} is a safe (possibly dotted) SOQL/Salesforce identifier. */
    public static boolean isValidIdentifier(String name) {
        if (name == null || name.isEmpty()) return false;
        for (String seg : name.split("\\.", -1)) {
            if (!IDENTIFIER_SEGMENT.matcher(seg).matches()) return false;
        }
        return true;
    }

    /**
     * Validates a table/column/relationship/function identifier before it is concatenated
     * into a SOQL string or a REST URL path, rejecting anything outside the identifier
     * grammar (spaces, quotes, slashes, '?', '#', ...) that could break out of the query/URL.
     */
    public static void requireValidIdentifier(String name) throws SQLException {
        if (!isValidIdentifier(name)) {
            throw new SQLException("Invalid Salesforce identifier: " + name);
        }
    }

    /** True if {@code id} matches the 15/18-char Salesforce record-Id format. */
    public static boolean isValidSalesforceId(String id) {
        return id != null && SALESFORCE_ID.matcher(id).matches();
    }

    /** Validates a Salesforce record Id before embedding it in a REST URL path. */
    public static void requireValidSalesforceId(String id) throws SQLException {
        if (!isValidSalesforceId(id)) {
            throw new SQLException("Invalid Salesforce record Id: " + id);
        }
    }
}
