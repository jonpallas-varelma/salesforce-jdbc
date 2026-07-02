package com.varelma.salesforce.jdbc.bulk;

import java.io.IOException;
import java.util.List;

/**
 * RFC 4180 compliant CSV writer for Salesforce Bulk API 2.0.
 * Uses LF line endings (Salesforce-preferred).
 * Zero external dependencies.
 */
public final class CsvWriter {

    private CsvWriter() {} // utility class

    /**
     * Generates a complete CSV document with headers and data rows.
     *
     * @param headers column names (first row)
     * @param rows    data rows; each inner list corresponds to one record.
     *                Null elements are emitted as empty (unquoted) fields.
     * @return RFC 4180 CSV string with LF line endings
     */
    public static String toCsv(List<String> headers, List<List<String>> rows) {
        return toCsv(headers, rows, (String) null);
    }

    /**
     * Generates a complete CSV document with headers and data rows, emitting {@code nullToken}
     * (unquoted, verbatim) in place of Java {@code null} field values.
     *
     * <p>Bulk API 2.0 update/upsert jobs treat an <em>empty</em> field as "leave unchanged", so a
     * SQL {@code SET col = NULL} must be sent as the literal {@code #N/A} to actually null the field.
     * Insert jobs may pass {@code null} for {@code nullToken} (empty field == null on insert).
     *
     * @param headers   column names (first row)
     * @param rows      data rows; each inner list corresponds to one record.
     * @param nullToken text emitted for a {@code null} element (e.g. {@code "#N/A"}), or {@code null}
     *                  to emit an empty unquoted field
     * @return RFC 4180 CSV string with LF line endings
     */
    public static String toCsv(List<String> headers, List<List<String>> rows, String nullToken) {
        StringBuilder sb = new StringBuilder();
        try {
            toCsv(headers, rows, sb, nullToken);
        } catch (IOException e) {
            // StringBuilder.append never throws IOException; this can't happen.
            throw new AssertionError("StringBuilder threw IOException", e);
        }
        return sb.toString();
    }

    /**
     * Streams a complete CSV document (headers + data rows) to the given {@link Appendable},
     * writing one row at a time so the full document need not be held in a single buffer. The
     * output is byte-for-byte identical to {@link #toCsv(List, List)}.
     *
     * @param headers column names (first row); must not be null or empty
     * @param rows    data rows; each inner list is one record. Null elements become empty fields.
     * @param out     destination — a {@link java.io.Writer}, {@link StringBuilder}, etc.
     * @throws IOException if {@code out} throws while appending
     */
    public static void toCsv(List<String> headers, List<List<String>> rows, Appendable out) throws IOException {
        toCsv(headers, rows, out, null);
    }

    /**
     * Streaming overload of {@link #toCsv(List, List, String)} that writes to the given
     * {@link Appendable}. See that method for {@code nullToken} semantics.
     *
     * @param headers   column names (first row); must not be null or empty
     * @param rows      data rows; each inner list is one record.
     * @param out       destination — a {@link java.io.Writer}, {@link StringBuilder}, etc.
     * @param nullToken text emitted for a {@code null} element, or {@code null} for an empty field
     * @throws IOException if {@code out} throws while appending
     */
    public static void toCsv(List<String> headers, List<List<String>> rows, Appendable out, String nullToken)
            throws IOException {
        if (headers == null || headers.isEmpty()) {
            throw new IllegalArgumentException("Headers must not be null or empty");
        }
        appendRow(out, headers, nullToken);
        for (List<String> row : rows) {
            appendRow(out, row, nullToken);
        }
    }

    /**
     * Appends a single CSV row (LF-terminated) to the builder.
     *
     * <p><strong>Null vs Empty String Semantics:</strong>
     * <ul>
     *   <li>Null elements are emitted as {@code nullToken} when one is supplied (e.g. {@code #N/A}),
     *       otherwise as an unquoted empty field. NOTE: for Bulk API 2.0 <em>update/upsert</em> jobs
     *       an empty field means "leave the value unchanged"; only the literal {@code #N/A} sets a
     *       field to null. Insert jobs treat an empty field as null, so either form works there.</li>
     *   <li>Empty string ({@code ""}) is output as a quoted empty field ({@code ""}).
     *       (Salesforce also treats a quoted empty string as no-value on update.)</li>
     * </ul>
     */
    private static void appendRow(Appendable out, List<String> fields, String nullToken) throws IOException {
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) out.append(',');
            String field = fields.get(i);
            if (field == null) {
                // Null → nullToken (e.g. "#N/A") when provided, else an empty unquoted field.
                if (nullToken != null) out.append(nullToken);
                continue;
            }
            out.append(quoteField(field));
        }
        out.append('\n');
    }

    /**
     * Quotes a CSV field per RFC 4180:
     * <ul>
     *   <li>If the field contains a comma, double-quote, or newline it is enclosed in double-quotes</li>
     *   <li>Embedded double-quotes are escaped by doubling them ({@code "} → {@code ""})</li>
     *   <li>Otherwise the field is returned as-is</li>
     * </ul>
     *
     * @param value the field value (must not be null; callers handle null separately)
     * @return the possibly-quoted field string
     */
    public static String quoteField(String value) {
        if (value.isEmpty()) {
            // Empty string must be quoted to distinguish from null (which is unquoted empty)
            return "\"\"";
        }

        boolean needsQuoting = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuoting = true;
                break;
            }
        }

        if (!needsQuoting) {
            return value;
        }

        StringBuilder sb = new StringBuilder(value.length() + 4);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                sb.append('"'); // double the quote
            }
            sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }
}
