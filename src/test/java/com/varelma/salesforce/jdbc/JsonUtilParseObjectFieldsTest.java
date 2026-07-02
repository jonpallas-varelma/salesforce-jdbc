package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the zero-copy JSON record parser helpers added in Phase A.
 */
class JsonUtilParseObjectFieldsTest {

    private static Map<String, String> parse(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonUtil.parseObjectFields(json, 0, json.length() - 1, out);
        return out;
    }

    @Nested
    @DisplayName("parseObjectFields — scalar values")
    class Scalars {

        @Test
        @DisplayName("single string field")
        void singleString() {
            Map<String, String> out = parse("{\"Name\":\"Acme\"}");
            assertEquals("Acme", out.get("Name"));
            assertEquals(1, out.size());
        }

        @Test
        @DisplayName("multiple scalar fields")
        void multipleScalars() {
            Map<String, String> out = parse(
                    "{\"Name\":\"Acme\",\"Count\":42,\"Active\":true,\"Notes\":null}");
            assertEquals("Acme", out.get("Name"));
            assertEquals("42", out.get("Count"));
            assertEquals("true", out.get("Active"));
            assertNull(out.get("Notes"));
            assertTrue(out.containsKey("Notes"));
        }

        @Test
        @DisplayName("negative and decimal numbers")
        void numbers() {
            Map<String, String> out = parse("{\"a\":-42,\"b\":3.14,\"c\":1.5e2}");
            assertEquals("-42", out.get("a"));
            assertEquals("3.14", out.get("b"));
            assertEquals("1.5e2", out.get("c"));
        }

        @Test
        @DisplayName("empty string value")
        void emptyString() {
            Map<String, String> out = parse("{\"a\":\"\"}");
            assertEquals("", out.get("a"));
        }

        @Test
        @DisplayName("empty object")
        void emptyObject() {
            Map<String, String> out = parse("{}");
            assertTrue(out.isEmpty());
        }
    }

    @Nested
    @DisplayName("parseObjectFields — escapes & unicode")
    class Escapes {

        @Test
        @DisplayName("escaped double quote in value")
        void escapedQuote() {
            Map<String, String> out = parse("{\"a\":\"She said \\\"hi\\\"\"}");
            assertEquals("She said \"hi\"", out.get("a"));
        }

        @Test
        @DisplayName("escaped backslash")
        void escapedBackslash() {
            Map<String, String> out = parse("{\"path\":\"C:\\\\tmp\"}");
            assertEquals("C:\\tmp", out.get("path"));
        }

        @Test
        @DisplayName("common \\n \\t \\r")
        void commonEscapes() {
            Map<String, String> out = parse("{\"a\":\"line1\\nline2\\tend\"}");
            assertEquals("line1\nline2\tend", out.get("a"));
        }

        @Test
        @DisplayName("unicode escape \\u00e9")
        void unicodeEscape() {
            Map<String, String> out = parse("{\"a\":\"caf\\u00e9\"}");
            assertEquals("café", out.get("a"));
        }

        @Test
        @DisplayName("escaped-quote does not terminate the string")
        void escapedQuoteBoundary() {
            // The \" in the middle must not be mistaken for the closing quote.
            Map<String, String> out = parse("{\"a\":\"x\\\"y\",\"b\":1}");
            assertEquals("x\"y", out.get("a"));
            assertEquals("1", out.get("b"));
        }
    }

    @Nested
    @DisplayName("parseObjectFields — nested structures are skipped")
    class NestedSkipped {

        @Test
        @DisplayName("nested object is not extracted as a scalar")
        void nestedObject() {
            Map<String, String> out = parse(
                    "{\"Name\":\"John\",\"attributes\":{\"type\":\"Contact\"},\"Id\":\"001\"}");
            assertEquals("John", out.get("Name"));
            assertEquals("001", out.get("Id"));
            assertFalse(out.containsKey("attributes"));
            assertFalse(out.containsKey("type"));
        }

        @Test
        @DisplayName("nested array is not extracted")
        void nestedArray() {
            Map<String, String> out = parse(
                    "{\"Name\":\"John\",\"tags\":[\"a\",\"b\"],\"Id\":\"001\"}");
            assertEquals("John", out.get("Name"));
            assertEquals("001", out.get("Id"));
            assertFalse(out.containsKey("tags"));
        }

        @Test
        @DisplayName("deeply nested structures do not leak fields")
        void deeplyNested() {
            Map<String, String> out = parse(
                    "{\"a\":1,\"n\":{\"inner\":{\"x\":\"hidden\"}},\"b\":2}");
            assertEquals("1", out.get("a"));
            assertEquals("2", out.get("b"));
            assertFalse(out.containsKey("x"));
            assertFalse(out.containsKey("inner"));
        }
    }

    @Nested
    @DisplayName("parseObjectFields — whitespace tolerance")
    class Whitespace {

        @Test
        @DisplayName("whitespace around keys and values")
        void spacesEverywhere() {
            Map<String, String> out = parse(
                    "{  \"Name\" : \"Acme\" ,  \"Count\" : 42  }");
            assertEquals("Acme", out.get("Name"));
            assertEquals("42", out.get("Count"));
        }

        @Test
        @DisplayName("newlines between fields")
        void newlines() {
            Map<String, String> out = parse(
                    "{\n  \"a\": 1,\n  \"b\": 2\n}");
            assertEquals("1", out.get("a"));
            assertEquals("2", out.get("b"));
        }
    }

    @Nested
    @DisplayName("parseObjectFields — embedded in larger JSON")
    class EmbeddedBounds {

        @Test
        @DisplayName("honors objStart/objEnd bounds")
        void respectsBounds() {
            String json = "{\"outer\":1,\"nested\":{\"a\":\"hit\",\"b\":2},\"after\":\"x\"}";
            int nestedStart = json.indexOf('{', 10); // start of inner object
            int nestedEnd = JsonUtil.findMatchingBrace(json, nestedStart);

            Map<String, String> out = new LinkedHashMap<>();
            JsonUtil.parseObjectFields(json, nestedStart, nestedEnd, out);

            assertEquals("hit", out.get("a"));
            assertEquals("2", out.get("b"));
            assertFalse(out.containsKey("outer"));
            assertFalse(out.containsKey("after"));
        }
    }

    @Nested
    @DisplayName("forEachObjectInArrayPositioned")
    class Positioned {

        @Test
        @DisplayName("iterates record positions and yields correct bounds")
        void basic() {
            String json = "{\"records\":["
                    + "{\"a\":1},"
                    + "{\"a\":2},"
                    + "{\"a\":3}"
                    + "]}";
            java.util.List<Integer> firstChars = new java.util.ArrayList<>();
            JsonUtil.forEachObjectInArrayPositioned(json, "records", (idx, start, end) -> {
                // Each range must start at '{' and end at '}'
                assertEquals('{', json.charAt(start));
                assertEquals('}', json.charAt(end));
                firstChars.add(idx);
                return true;
            });
            assertEquals(java.util.List.of(0, 1, 2), firstChars);
        }

        @Test
        @DisplayName("returning false stops iteration")
        void earlyStop() {
            String json = "{\"records\":[{\"a\":1},{\"a\":2},{\"a\":3}]}";
            int[] count = {0};
            JsonUtil.forEachObjectInArrayPositioned(json, "records", (idx, start, end) -> {
                count[0]++;
                return idx < 1; // stop after the second object
            });
            assertEquals(2, count[0]);
        }

        @Test
        @DisplayName("missing array is a no-op")
        void missingArray() {
            int[] count = {0};
            JsonUtil.forEachObjectInArrayPositioned("{\"other\":1}", "records", (i, s, e) -> {
                count[0]++;
                return true;
            });
            assertEquals(0, count[0]);
        }
    }

    @Nested
    @DisplayName("findObjectFieldRange")
    class FindRange {

        @Test
        @DisplayName("returns range for nested object")
        void nested() {
            String json = "{\"A\":{\"Name\":\"Acme\"},\"Other\":1}";
            int[] r = JsonUtil.findObjectFieldRange(json, 0, json.length() - 1, "A");
            assertNotNull(r);
            assertEquals('{', json.charAt(r[0]));
            assertEquals('}', json.charAt(r[1]));
            assertEquals("{\"Name\":\"Acme\"}", json.substring(r[0], r[1] + 1));
        }

        @Test
        @DisplayName("null for JSON null value")
        void jsonNull() {
            String json = "{\"A\":null,\"B\":{\"x\":1}}";
            assertNull(JsonUtil.findObjectFieldRange(json, 0, json.length() - 1, "A"));
        }

        @Test
        @DisplayName("null for missing key")
        void missing() {
            String json = "{\"A\":{\"x\":1}}";
            assertNull(JsonUtil.findObjectFieldRange(json, 0, json.length() - 1, "Z"));
        }

        @Test
        @DisplayName("null when value is a string, not an object")
        void notAnObject() {
            String json = "{\"A\":\"not-an-object\"}";
            assertNull(JsonUtil.findObjectFieldRange(json, 0, json.length() - 1, "A"));
        }
    }
}
