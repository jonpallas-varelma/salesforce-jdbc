package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link JsonUtil#extractJsonValue} — specifically that it matches
 * the key at object-key position and not the same token appearing inside a string value.
 */
@DisplayName("JsonUtil.extractJsonValue")
class JsonUtilExtractValueTest {

    @Test
    @DisplayName("does not match the key when it appears inside a string value")
    void keyInsideValueIsNotMatched() {
        // "id" appears first as the VALUE of "label"; the real "id" field is "REAL".
        String json = "{\"label\":\"id\",\"id\":\"REAL\"}";
        assertEquals("REAL", JsonUtil.extractJsonValue(json, "id"));
    }

    @Test
    @DisplayName("extracts a normal string field")
    void normalField() {
        assertEquals("007", JsonUtil.extractJsonValue("{\"id\":\"007\",\"name\":\"Bond\"}", "id"));
        assertEquals("Bond", JsonUtil.extractJsonValue("{\"id\":\"007\",\"name\":\"Bond\"}", "name"));
    }

    @Test
    @DisplayName("tolerates whitespace between key and colon")
    void whitespaceBeforeColon() {
        assertEquals("007", JsonUtil.extractJsonValue("{\"id\"  :  \"007\"}", "id"));
    }

    @Test
    @DisplayName("returns null for a missing key and for an explicit JSON null")
    void missingAndNull() {
        assertNull(JsonUtil.extractJsonValue("{\"id\":\"007\"}", "missing"));
        assertNull(JsonUtil.extractJsonValue("{\"id\":null}", "id"));
    }

    @Test
    @DisplayName("extracts numbers and booleans")
    void numbersAndBooleans() {
        assertEquals("42", JsonUtil.extractJsonValue("{\"count\":42}", "count"));
        assertEquals("true", JsonUtil.extractJsonValue("{\"done\":true}", "done"));
    }
}
