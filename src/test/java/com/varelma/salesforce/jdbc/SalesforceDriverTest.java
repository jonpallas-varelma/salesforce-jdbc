package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class SalesforceDriverTest {

    private final SalesforceDriver driver = new SalesforceDriver();

    @Test
    @DisplayName("acceptsURL accepts the documented prefixed form")
    void acceptsPrefixedUrl() throws SQLException {
        assertTrue(driver.acceptsURL("jdbc:salesforce:https://my.salesforce.com"));
        assertTrue(driver.acceptsURL("jdbc:salesforce:"));
    }

    @Test
    @DisplayName("acceptsURL accepts bare jdbc:salesforce (host via loginUrl property)")
    void acceptsBareUrl() throws SQLException {
        // DBeaver stores the URL without a trailing colon when all settings live in
        // driver properties; the driver must not reject that form.
        assertTrue(driver.acceptsURL("jdbc:salesforce"));
    }

    @Test
    @DisplayName("acceptsURL rejects other schemes and near-misses")
    void rejectsOtherUrls() throws SQLException {
        assertFalse(driver.acceptsURL(null));
        assertFalse(driver.acceptsURL(""));
        assertFalse(driver.acceptsURL("jdbc:postgresql://localhost/db"));
        assertFalse(driver.acceptsURL("jdbc:salesforcex:https://my.salesforce.com"));
    }

    @Test
    @DisplayName("connect returns null for unrecognised URLs per the JDBC contract")
    void connectReturnsNullForForeignUrl() throws SQLException {
        assertNull(driver.connect("jdbc:postgresql://localhost/db", new java.util.Properties()));
    }
}
