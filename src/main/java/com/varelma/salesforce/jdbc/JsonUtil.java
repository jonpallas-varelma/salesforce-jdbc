package com.varelma.salesforce.jdbc;

import java.util.Map;

/**
 * Shared JSON utility class that consolidates all duplicated JSON handling code.
 * Provides methods for escaping/unescaping JSON strings, extracting values, and navigating JSON structures.
 */
public class JsonUtil {

    /**
     * Escapes a string for safe inclusion in a JSON string value.
     * Handles all control characters (U+0000 to U+001F and U+007F to U+009F) plus standard escapes.
     * Supplementary code points (U+10000 and above) are NOT escaped.
     *
     * @param s the string to escape
     * @return the escaped JSON string
     */
    public static String escapeJsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b");  break;
                case '\f': sb.append("\\f");  break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    // Escape all control characters: U+0000 to U+001F (ASCII control chars)
                    // and U+007F to U+009F (DEL and C1 control characters)
                    if ((c >= 0x00 && c <= 0x1F) || (c >= 0x7F && c <= 0x9F)) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /**
     * Unescapes a JSON string value (handles backslash-escaped characters including unicode).
     * Copied from SalesforceStatement for shared use.
     *
     * @param s the escaped JSON string (without surrounding quotes)
     * @return the unescaped string
     */
    public static String unescapeJsonString(String s) {
        if (s.indexOf('\\') < 0) return s; // fast path — no escapes
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case '"':  sb.append('"');  i++; break;
                    case '\\': sb.append('\\'); i++; break;
                    case '/':  sb.append('/');  i++; break;
                    case 'n':  sb.append('\n'); i++; break;
                    case 'r':  sb.append('\r'); i++; break;
                    case 't':  sb.append('\t'); i++; break;
                    case 'b':  sb.append('\b'); i++; break;
                    case 'f':  sb.append('\f'); i++; break;
                    case 'u':
                        if (i + 5 < s.length()) {
                            String hex = s.substring(i + 2, i + 6);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 5;
                            } catch (NumberFormatException e) {
                                sb.append(c);
                            }
                        } else {
                            sb.append(c);
                        }
                        break;
                    default: sb.append(c); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Simple JSON string value extractor. Handles strings, numbers, booleans, and null.
     * Uses escape-aware quote matching to correctly handle values with escaped characters.
     * Copied from SalesforceStatement for shared use.
     *
     * @param json the JSON text to extract from
     * @param key the key to search for
     * @return the extracted value, or null if not found or value is null
     */
    public static String extractJsonValue(String json, String key) {
        String search = "\"" + key + "\"";
        // Find an occurrence of "key" that is actually at object-KEY position, i.e. the
        // next non-whitespace character after the closing quote is ':'. Plain indexOf()
        // would also match the same token appearing inside a string VALUE (e.g. searching
        // "id" against {"label":"id","id":"REAL"} returned "id" instead of "REAL").
        // The surrounding quotes in `search` already prevent partial-key matches such as
        // "valid"; escaped quotes inside values (\") never form an unescaped "key" token.
        int idx = -1;
        int from = 0;
        while ((from = json.indexOf(search, from)) >= 0) {
            int p = from + search.length();
            while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
            if (p < json.length() && json.charAt(p) == ':') {
                idx = from;
                break;
            }
            from += search.length();
        }
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + search.length());
        if (colon < 0) return null;

        // Skip whitespace
        int valStart = colon + 1;
        while (valStart < json.length() && Character.isWhitespace(json.charAt(valStart))) {
            valStart++;
        }
        if (valStart >= json.length()) return null;

        char ch = json.charAt(valStart);

        // Handle null
        if (json.regionMatches(valStart, "null", 0, 4)) {
            return null;
        }

        // Handle string — escape-aware search for closing quote
        if (ch == '"') {
            int endQuote = valStart + 1;
            while (endQuote < json.length()) {
                char ec = json.charAt(endQuote);
                if (ec == '\\') { endQuote += 2; continue; }
                if (ec == '"') break;
                endQuote++;
            }
            if (endQuote >= json.length()) return null;
            return unescapeJsonString(json.substring(valStart + 1, endQuote));
        }

        // Handle number or boolean — read until comma, brace, or bracket
        int end = valStart;
        while (end < json.length()) {
            char ec = json.charAt(end);
            if (ec == ',' || ec == '}' || ec == ']') break;
            end++;
        }
        return json.substring(valStart, end).trim();
    }

    /**
     * Find the matching closing brace for an opening brace at the given position.
     * Properly handles nested objects and strings with escape sequences.
     * Copied from SalesforceStatement for shared use.
     *
     * @param json the JSON text
     * @param openPos the position of the opening brace
     * @return the position of the matching closing brace, or -1 if not found
     */
    public static int findMatchingBrace(String json, int openPos) {
        if (json == null || openPos < 0 || openPos >= json.length()) {
            return -1;
        }
        int depth = 0;
        boolean inString = false;
        for (int i = openPos; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') { i++; continue; } // skip escaped char
                if (c == '"') inString = false;
            } else {
                if (c == '"') inString = true;
                else if (c == '{') depth++;
                else if (c == '}') { depth--; if (depth == 0) return i; }
            }
        }
        return -1;
    }

    /**
     * Find the matching closing bracket for an opening bracket at the given position.
     * Properly handles nested arrays and strings with escape sequences.
     * Copied from SalesforceStatement for shared use.
     *
     * @param json the JSON text
     * @param openPos the position of the opening bracket
     * @return the position of the matching closing bracket, or -1 if not found
     */
    public static int findMatchingBracket(String json, int openPos) {
        if (json == null || openPos < 0 || openPos >= json.length()) {
            return -1;
        }
        int depth = 0;
        boolean inString = false;
        for (int i = openPos; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inString = false;
            } else {
                if (c == '"') inString = true;
                else if (c == '[') depth++;
                else if (c == ']') { depth--; if (depth == 0) return i; }
            }
        }
        return -1;
    }

    /**
     * Callback invoked once per object when iterating a JSON array.
     * Return {@code false} to stop iteration early.
     */
    @FunctionalInterface
    public interface JsonObjectConsumer {
        boolean accept(int index, String objectJson);
    }

    /**
     * Iterates each object in the JSON array keyed by {@code arrayKey}.
     * For example, given {@code {"fields":[{...},{...}]}}, calling with key
     * "fields" invokes the consumer once per field object.
     *
     * <p>Silently returns when the key, array, or matching bracket is not found —
     * callers that need the "not found" case separated should check beforehand.
     */
    public static void forEachObjectInArray(String json, String arrayKey, JsonObjectConsumer handler) {
        int keyIdx = json.indexOf("\"" + arrayKey + "\"");
        if (keyIdx < 0) return;
        int arrStart = json.indexOf('[', keyIdx);
        if (arrStart < 0) return;
        int arrEnd = findMatchingBracket(json, arrStart);
        if (arrEnd < 0) return;

        int pos = arrStart + 1;
        int idx = 0;
        while (pos < arrEnd) {
            int objStart = json.indexOf('{', pos);
            if (objStart < 0 || objStart >= arrEnd) break;
            int objEnd = findMatchingBrace(json, objStart);
            if (objEnd < 0) break;
            if (!handler.accept(idx, json.substring(objStart, objEnd + 1))) return;
            pos = objEnd + 1;
            idx++;
        }
    }

    /**
     * Parses a string as int, returning {@code defaultValue} for null, empty, or non-numeric input.
     * Accepts decimal numbers like "42.0" by rounding to int (needed since Salesforce describe
     * payloads sometimes return integer-valued doubles for numeric length/precision fields).
     */
    public static int parseIntSafe(String s, int defaultValue) {
        if (s == null || s.isEmpty()) return defaultValue;
        try {
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Callback for position-based JSON array iteration. Same semantics as
     * {@link JsonObjectConsumer} but hands back (objStart, objEnd) indices instead of
     * a substring — lets callers parse in place without allocating per-object strings.
     */
    @FunctionalInterface
    public interface JsonObjectRangeConsumer {
        boolean accept(int index, int objStart, int objEnd);
    }

    /**
     * Like {@link #forEachObjectInArray} but hands back positions (objStart, objEnd)
     * instead of substrings. Used on hot paths that parse record objects in place.
     */
    public static void forEachObjectInArrayPositioned(String json, String arrayKey, JsonObjectRangeConsumer handler) {
        int keyIdx = json.indexOf("\"" + arrayKey + "\"");
        if (keyIdx < 0) return;
        int arrStart = json.indexOf('[', keyIdx);
        if (arrStart < 0) return;
        int arrEnd = findMatchingBracket(json, arrStart);
        if (arrEnd < 0) return;

        int pos = arrStart + 1;
        int idx = 0;
        while (pos < arrEnd) {
            int objStart = json.indexOf('{', pos);
            if (objStart < 0 || objStart >= arrEnd) break;
            int objEnd = findMatchingBrace(json, objStart);
            if (objEnd < 0) break;
            if (!handler.accept(idx, objStart, objEnd)) return;
            pos = objEnd + 1;
            idx++;
        }
    }

    /**
     * Walks the JSON object bounded by [objStart..objEnd] in a single pass and puts each
     * scalar field's value (string, number, boolean, null) into {@code out}. Nested objects
     * and arrays are skipped — callers that need to descend into them should locate the
     * field range separately.
     *
     * <p>This replaces the {@code N × extractJsonValue} pattern with a single O(n) walk
     * per record: the previous pattern was O(N·L) per record where L is the record length,
     * because each extractJsonValue did its own indexOf + substring over the whole record.
     *
     * @param json the full JSON string
     * @param objStart position of the opening '{' (inclusive)
     * @param objEnd   position of the matching closing '}' (inclusive)
     * @param out      map that receives key → value for every scalar field in the object
     */
    public static void parseObjectFields(String json, int objStart, int objEnd, Map<String, String> out) {
        int pos = objStart + 1;
        while (pos < objEnd) {
            pos = skipWhitespaceAndCommas(json, pos, objEnd);
            if (pos >= objEnd || json.charAt(pos) == '}') return;

            // Key must be quoted
            if (json.charAt(pos) != '"') return;
            int keyStart = pos + 1;
            int keyEnd = findClosingQuote(json, keyStart, objEnd);
            if (keyEnd < 0) return;
            String key = json.substring(keyStart, keyEnd);
            pos = keyEnd + 1;

            // Skip whitespace + colon
            pos = skipWhitespaceAndColon(json, pos, objEnd);
            if (pos >= objEnd) return;

            char vch = json.charAt(pos);
            if (vch == '"') {
                // String value — escape-aware scan for closing quote
                int valStart = pos + 1;
                int valEnd = findClosingQuote(json, valStart, objEnd);
                if (valEnd < 0) return;
                out.put(key, unescapeJsonString(json.substring(valStart, valEnd)));
                pos = valEnd + 1;
            } else if (vch == '{') {
                int inner = findMatchingBrace(json, pos);
                if (inner < 0 || inner > objEnd) return;
                pos = inner + 1;
            } else if (vch == '[') {
                int inner = findMatchingBracket(json, pos);
                if (inner < 0 || inner > objEnd) return;
                pos = inner + 1;
            } else {
                // number, true, false, or null — read until value terminator
                int valStart = pos;
                while (pos < objEnd) {
                    char c = json.charAt(pos);
                    if (c == ',' || c == '}' || c == ']') break;
                    pos++;
                }
                String raw = json.substring(valStart, pos).trim();
                out.put(key, "null".equals(raw) ? null : raw);
            }
        }
    }

    /**
     * Returns the [valueStart, valueEnd] position range of a nested object value for the
     * given key, or {@code null} if the key is missing, maps to null, or isn't an object.
     * {@code valueStart} points at the opening '{'; {@code valueEnd} at the matching '}'.
     */
    public static int[] findObjectFieldRange(String json, int objStart, int objEnd, String key) {
        String search = "\"" + key + "\"";
        int searchFrom = objStart;
        while (true) {
            int keyIdx = json.indexOf(search, searchFrom);
            if (keyIdx < 0 || keyIdx > objEnd) return null;
            // Only accept an occurrence that is actually at object-KEY position: the next
            // non-whitespace char after the closing quote must be ':'. Otherwise the same token
            // appearing inside a string VALUE (e.g. "Category__c":"Account" when searching "Account")
            // would be mistaken for a key and the colon of a later field returned instead.
            int p = keyIdx + search.length();
            while (p <= objEnd && Character.isWhitespace(json.charAt(p))) p++;
            if (p > objEnd || json.charAt(p) != ':') {
                searchFrom = keyIdx + search.length();
                continue;
            }
            int colon = p;
            int valStart = colon + 1;
            while (valStart <= objEnd && Character.isWhitespace(json.charAt(valStart))) valStart++;
            if (valStart > objEnd) return null;
            char ch = json.charAt(valStart);
            if (ch == '{') {
                int valEnd = findMatchingBrace(json, valStart);
                if (valEnd < 0 || valEnd > objEnd) return null;
                return new int[]{valStart, valEnd};
            }
            // Not an object (null, string, or a nested key match) — keep looking for top-level.
            searchFrom = keyIdx + search.length();
        }
    }

    // ─── internal scan helpers ──────────────────────────────────────────

    private static int findClosingQuote(String json, int start, int limit) {
        int pos = start;
        while (pos < limit) {
            char c = json.charAt(pos);
            if (c == '\\') { pos += 2; continue; }
            if (c == '"') return pos;
            pos++;
        }
        return -1;
    }

    private static int skipWhitespaceAndCommas(String json, int pos, int limit) {
        while (pos < limit) {
            char c = json.charAt(pos);
            if (!Character.isWhitespace(c) && c != ',') break;
            pos++;
        }
        return pos;
    }

    private static int skipWhitespaceAndColon(String json, int pos, int limit) {
        while (pos < limit) {
            char c = json.charAt(pos);
            if (!Character.isWhitespace(c) && c != ':') break;
            pos++;
        }
        return pos;
    }
}
