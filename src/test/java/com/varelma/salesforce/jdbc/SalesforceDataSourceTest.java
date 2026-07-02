package com.varelma.salesforce.jdbc;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;

@DisplayName("SalesforceDataSource")
class SalesforceDataSourceTest {

    @Nested
    @DisplayName("JavaBean properties")
    class BeanPropertyTests {

        @Test
        @DisplayName("clientId getter/setter")
        void clientId() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertNull(ds.getClientId());
            ds.setClientId("my-client-id");
            assertEquals("my-client-id", ds.getClientId());
        }

        @Test
        @DisplayName("clientSecret getter/setter")
        void clientSecret() {
            SalesforceDataSource ds = new SalesforceDataSource();
            ds.setClientSecret("secret");
            assertEquals("secret", ds.getClientSecret());
        }

        @Test
        @DisplayName("username getter/setter")
        void username() {
            SalesforceDataSource ds = new SalesforceDataSource();
            ds.setUsername("user@example.com");
            assertEquals("user@example.com", ds.getUsername());
        }

        @Test
        @DisplayName("password getter/setter")
        void password() {
            SalesforceDataSource ds = new SalesforceDataSource();
            ds.setPassword("pass123");
            assertEquals("pass123", ds.getPassword());
        }

        @Test
        @DisplayName("securityToken defaults to empty string")
        void securityTokenDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals("", ds.getSecurityToken());
        }

        @Test
        @DisplayName("loginUrl defaults to login.salesforce.com")
        void loginUrlDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals("https://login.salesforce.com", ds.getLoginUrl());
        }

        @Test
        @DisplayName("authFlow defaults to password")
        void authFlowDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals("password", ds.getAuthFlow());
        }

        @Test
        @DisplayName("useBulkApi defaults to false")
        void useBulkApiDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertFalse(ds.isUseBulkApi());
        }

        @Test
        @DisplayName("bulkThreshold defaults to 200")
        void bulkThresholdDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals(200, ds.getBulkThreshold());
        }

        @Test
        @DisplayName("bulkPollIntervalMs defaults to 2000")
        void bulkPollDefault() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals(2000, ds.getBulkPollIntervalMs());
        }
    }

    @Nested
    @DisplayName("buildProperties()")
    class BuildPropertiesTests {

        @Test
        @DisplayName("builds correct Properties from bean fields")
        void buildProperties() {
            SalesforceDataSource ds = new SalesforceDataSource();
            ds.setClientId("cid");
            ds.setClientSecret("csec");
            ds.setUsername("user");
            ds.setPassword("pass");
            ds.setSecurityToken("tok");
            ds.setLoginUrl("https://test.salesforce.com");
            ds.setAuthFlow("jwt");
            ds.setUseBulkApi(true);
            ds.setBulkThreshold(500);
            ds.setBulkPollIntervalMs(5000);

            Properties props = ds.buildProperties();
            assertEquals("cid", props.getProperty("clientId"));
            assertEquals("csec", props.getProperty("clientSecret"));
            assertEquals("user", props.getProperty("username"));
            assertEquals("pass", props.getProperty("password"));
            assertEquals("tok", props.getProperty("securityToken"));
            assertEquals("https://test.salesforce.com", props.getProperty("loginUrl"));
            assertEquals("jwt", props.getProperty("authFlow"));
            assertEquals("true", props.getProperty("useBulkApi"));
            assertEquals("500", props.getProperty("bulkThreshold"));
            assertEquals("5000", props.getProperty("bulkPollIntervalMs"));
        }

        @Test
        @DisplayName("null properties are excluded from Properties")
        void nullPropertiesExcluded() {
            SalesforceDataSource ds = new SalesforceDataSource();
            // clientId is null by default
            Properties props = ds.buildProperties();
            assertNull(props.getProperty("clientId"));
            assertNull(props.getProperty("clientSecret"));
            // defaults are still present
            assertEquals("https://login.salesforce.com", props.getProperty("loginUrl"));
        }
    }

    @Nested
    @DisplayName("DataSource interface methods")
    class DataSourceInterfaceTests {

        @Test
        @DisplayName("logWriter getter/setter roundtrip")
        void logWriter() throws Exception {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertNull(ds.getLogWriter());
            PrintWriter pw = new PrintWriter(new StringWriter());
            ds.setLogWriter(pw);
            assertSame(pw, ds.getLogWriter());
        }

        @Test
        @DisplayName("loginTimeout getter/setter roundtrip")
        void loginTimeout() throws Exception {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertEquals(0, ds.getLoginTimeout());
            ds.setLoginTimeout(30);
            assertEquals(30, ds.getLoginTimeout());
        }

        @Test
        @DisplayName("getParentLogger throws SQLFeatureNotSupportedException")
        void parentLogger() {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertThrows(SQLFeatureNotSupportedException.class, ds::getParentLogger);
        }

        @Test
        @DisplayName("isWrapperFor returns true for own type")
        void wrapperForSelf() throws Exception {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertTrue(ds.isWrapperFor(SalesforceDataSource.class));
            assertFalse(ds.isWrapperFor(String.class));
        }

        @Test
        @DisplayName("unwrap returns self for own type")
        void unwrapSelf() throws Exception {
            SalesforceDataSource ds = new SalesforceDataSource();
            assertSame(ds, ds.unwrap(SalesforceDataSource.class));
        }
    }
}
