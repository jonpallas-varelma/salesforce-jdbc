package com.varelma.salesforce.jdbc;

import com.varelma.salesforce.jdbc.schema.InformationSchemaHandler;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the g8_metadata review fixes (F4, F5, F30, F32, F33, F48, F70, F71, F72).
 *
 * <p>These exercise {@link SalesforceMetaData} and {@link InformationSchemaHandler} entirely
 * offline: the describe/sObject-listing caches are pre-populated via reflection so no live
 * Salesforce org or network round-trip is required.
 */
class MetaDataReviewFixesTest {

    // ─── reflection helpers ──────────────────────────────────────────────

    private static SalesforceMetaData newMetaData() {
        return new SalesforceMetaData(null);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = SalesforceMetaData.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = SalesforceMetaData.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static void putDescribe(SalesforceMetaData md, String obj, String json) throws Exception {
        ((Map<String, String>) getField(md, "describeCache")).put(obj, json);
    }

    private static boolean matchesPattern(SalesforceMetaData md, String value, String pattern) throws Exception {
        Method m = SalesforceMetaData.class.getDeclaredMethod("matchesPattern", String.class, String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(md, value, pattern);
    }

    private static String extractFilter(String sql) throws Exception {
        Method m = InformationSchemaHandler.class.getDeclaredMethod("extractTableNameFilter", String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, sql);
    }

    // ═══════════════════════════════════════════════════════════════════
    // F5 — matchesPattern honors the LIKE escape character and quotes literals
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class LikePatternMatching {

        @Test
        void escapedUnderscoreMatchesLiteralUnderscoreOnly() throws Exception {
            SalesforceMetaData md = newMetaData();
            // '\_' must match a literal underscore, so the custom-object name matches...
            assertTrue(matchesPattern(md, "My_Object__c", "My\\_Object\\_\\_c"));
            // ...but a name that merely differs at the underscore positions must NOT match.
            assertFalse(matchesPattern(md, "MyXObjectYYc", "My\\_Object\\_\\_c"));
        }

        @Test
        void unescapedUnderscoreStillActsAsSingleCharWildcard() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertTrue(matchesPattern(md, "MyXObjectYYc", "My_Object__c"));
        }

        @Test
        void regexMetacharacterInPatternDoesNotThrow() throws Exception {
            SalesforceMetaData md = newMetaData();
            // 'Foo(' would be an invalid regex if passed through unquoted.
            assertTrue(matchesPattern(md, "Foo(", "Foo("));
            assertFalse(matchesPattern(md, "Food", "Foo("));
        }

        @Test
        void percentWildcardAndCaseInsensitivity() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertTrue(matchesPattern(md, "Account", "Acc%"));
            assertTrue(matchesPattern(md, "Account", "acc%"));
            assertTrue(matchesPattern(md, "Account", "%"));
            assertTrue(matchesPattern(md, "Account", null));
            assertFalse(matchesPattern(md, "Contact", "Acc%"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F4 — ResultSet-returning metadata methods never return null
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class EmptyResultSetsNotNull {

        @Test
        void allStubMethodsReturnEmptyResultSet() throws Exception {
            SalesforceMetaData md = newMetaData();
            ResultSet[] sets = new ResultSet[]{
                    md.getProcedures(null, null, "%"),
                    md.getProcedureColumns(null, null, "%", "%"),
                    md.getColumnPrivileges(null, null, "Account", "%"),
                    md.getTablePrivileges(null, null, "%"),
                    md.getBestRowIdentifier(null, null, "Account", DatabaseMetaData.bestRowSession, true),
                    md.getVersionColumns(null, null, "Account"),
                    md.getUDTs(null, null, "%", null),
                    md.getSuperTypes(null, null, "%"),
                    md.getSuperTables(null, null, "%"),
                    md.getAttributes(null, null, "%", "%"),
                    md.getClientInfoProperties(),
                    md.getFunctions(null, null, "%"),
                    md.getFunctionColumns(null, null, "%", "%"),
                    md.getPseudoColumns(null, null, "%", "%")
            };
            for (ResultSet rs : sets) {
                assertNotNull(rs);
                assertFalse(rs.next(), "empty metadata result set should have no rows");
                assertTrue(rs.getMetaData().getColumnCount() > 0, "should expose spec columns");
                rs.close();
            }
        }

        @Test
        void getRowIdLifetimeReturnsUnsupportedNotNull() throws Exception {
            assertEquals(RowIdLifetime.ROWID_UNSUPPORTED, newMetaData().getRowIdLifetime());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F33 — legal / consistent capability metadata
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class CapabilityMetadata {

        @Test
        void supportsForwardOnlyAndScrollInsensitive() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertTrue(md.supportsResultSetType(ResultSet.TYPE_FORWARD_ONLY));
            assertTrue(md.supportsResultSetType(ResultSet.TYPE_SCROLL_INSENSITIVE));
            assertFalse(md.supportsResultSetType(ResultSet.TYPE_SCROLL_SENSITIVE));
        }

        @Test
        void supportsReadOnlyConcurrencyOnly() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertTrue(md.supportsResultSetConcurrency(
                    ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY));
            assertFalse(md.supportsResultSetConcurrency(
                    ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_UPDATABLE));
        }

        @Test
        void holdabilityIsLegalAndConsistent() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertEquals(ResultSet.HOLD_CURSORS_OVER_COMMIT, md.getResultSetHoldability());
            assertTrue(md.supportsResultSetHoldability(ResultSet.HOLD_CURSORS_OVER_COMMIT));
            assertFalse(md.supportsResultSetHoldability(ResultSet.CLOSE_CURSORS_AT_COMMIT));
        }

        @Test
        void sqlStateTypeIsSql() throws Exception {
            assertEquals(DatabaseMetaData.sqlStateSQL, newMetaData().getSQLStateType());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F30 — Wrapper contract
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class WrapperContract {

        @Test
        void unwrapAndIsWrapperFor() throws Exception {
            SalesforceMetaData md = newMetaData();
            assertTrue(md.isWrapperFor(DatabaseMetaData.class));
            assertTrue(md.isWrapperFor(SalesforceMetaData.class));
            assertSame(md, md.unwrap(DatabaseMetaData.class));
            assertFalse(md.isWrapperFor(String.class));
            assertThrows(SQLException.class, () -> md.unwrap(String.class));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F32 — cache invalidation
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class CacheInvalidation {

        @SuppressWarnings("unchecked")
        @Test
        void invalidateRemovesEntriesCaseInsensitivelyAndClearsSObjectList() throws Exception {
            SalesforceMetaData md = newMetaData();
            Map<String, String> describe = (Map<String, String>) getField(md, "describeCache");
            Map<String, Map<String, String>> fieldMap =
                    (Map<String, Map<String, String>>) getField(md, "fieldMapCache");
            describe.put("Invoice__c", "{}");
            fieldMap.put("Invoice__c", Map.of());
            setField(md, "sObjectListJson", "{\"sobjects\":[]}");

            md.invalidate("invoice__c"); // different casing on purpose

            assertTrue(describe.isEmpty());
            assertTrue(fieldMap.isEmpty());
            assertNull(getField(md, "sObjectListJson"));
        }

        @SuppressWarnings("unchecked")
        @Test
        void invalidateAllClearsEverything() throws Exception {
            SalesforceMetaData md = newMetaData();
            ((Map<String, String>) getField(md, "describeCache")).put("Account", "{}");
            ((Map<String, Map<String, String>>) getField(md, "fieldMapCache")).put("Account", Map.of());
            setField(md, "sObjectListJson", "{}");

            md.invalidateAll();

            assertTrue(((Map<?, ?>) getField(md, "describeCache")).isEmpty());
            assertTrue(((Map<?, ?>) getField(md, "fieldMapCache")).isEmpty());
            assertNull(getField(md, "sObjectListJson"));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F70 — getColumns single-pass parse (parity of output) + F5 escaped table lookup
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class GetColumnsParsing {

        private static final String SOBJECT_LIST =
                "{\"sobjects\":[" +
                "{\"name\":\"Account\",\"queryable\":true,\"label\":\"Account\"}," +
                "{\"name\":\"My_Object__c\",\"queryable\":true,\"label\":\"My Object\"}" +
                "]}";

        private static final String ACCOUNT_DESCRIBE =
                "{\"name\":\"Account\",\"fields\":[" +
                "{\"name\":\"Id\",\"type\":\"id\",\"length\":18,\"nillable\":false,\"label\":\"Account ID\"}," +
                "{\"name\":\"Name\",\"type\":\"string\",\"length\":255,\"nillable\":false,\"label\":\"Account Name\"}," +
                "{\"name\":\"AnnualRevenue\",\"type\":\"currency\",\"precision\":18,\"scale\":2," +
                "\"nillable\":true,\"label\":\"Annual Revenue\"}" +
                "]}";

        private static final String CUSTOM_DESCRIBE =
                "{\"name\":\"My_Object__c\",\"fields\":[" +
                "{\"name\":\"Total__c\",\"type\":\"currency\",\"precision\":10,\"scale\":2," +
                "\"nillable\":true,\"label\":\"Total\"}" +
                "]}";

        private SalesforceMetaData prepared() throws Exception {
            SalesforceMetaData md = newMetaData();
            setField(md, "sObjectListJson", SOBJECT_LIST);
            putDescribe(md, "Account", ACCOUNT_DESCRIBE);
            putDescribe(md, "My_Object__c", CUSTOM_DESCRIBE);
            return md;
        }

        @Test
        void columnsParsedInOrderWithCorrectTypes() throws Exception {
            ResultSet rs = prepared().getColumns(null, null, "Account", "%");
            assertTrue(rs.next());
            assertEquals("Id", rs.getString("COLUMN_NAME"));
            assertEquals("id", rs.getString("TYPE_NAME"));
            assertEquals("1", rs.getString("ORDINAL_POSITION"));
            assertEquals("NO", rs.getString("IS_NULLABLE"));
            assertTrue(rs.next());
            assertEquals("Name", rs.getString("COLUMN_NAME"));
            assertEquals("255", rs.getString("COLUMN_SIZE"));
            assertTrue(rs.next());
            assertEquals("AnnualRevenue", rs.getString("COLUMN_NAME"));
            assertEquals("2", rs.getString("DECIMAL_DIGITS"));
            assertEquals("YES", rs.getString("IS_NULLABLE"));
            assertEquals("3", rs.getString("ORDINAL_POSITION"));
            assertFalse(rs.next());
            rs.close();
        }

        @Test
        void columnNamePatternFilters() throws Exception {
            ResultSet rs = prepared().getColumns(null, null, "Account", "Nam%");
            assertTrue(rs.next());
            assertEquals("Name", rs.getString("COLUMN_NAME"));
            assertFalse(rs.next());
            rs.close();
        }

        @Test
        void escapedCustomObjectPatternResolvesToThatTable() throws Exception {
            // DBeaver-style escaped lookup of My_Object__c must find the custom object and its column.
            ResultSet rs = prepared().getColumns(null, null, "My\\_Object\\_\\_c", "%");
            assertTrue(rs.next());
            assertEquals("My_Object__c", rs.getString("TABLE_NAME"));
            assertEquals("Total__c", rs.getString("COLUMN_NAME"));
            assertFalse(rs.next());
            rs.close();
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F72 — getImportedKeys emits a row per polymorphic referenceTo target
    // F71 — getCrossReference matches parent case-insensitively / canonical name
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ForeignKeys {

        private static final String TASK_DESCRIBE =
                "{\"name\":\"Task\",\"fields\":[" +
                "{\"name\":\"WhoId\",\"type\":\"reference\",\"referenceTo\":[\"Contact\",\"Lead\"]}," +
                "{\"name\":\"AccountId\",\"type\":\"reference\",\"referenceTo\":[\"Account\"]}" +
                "]}";

        private static final String CONTACT_DESCRIBE =
                "{\"name\":\"Contact\",\"fields\":[" +
                "{\"name\":\"AccountId\",\"type\":\"reference\",\"referenceTo\":[\"Account\"]}" +
                "]}";

        @Test
        void polymorphicLookupEmitsRowPerParent() throws Exception {
            SalesforceMetaData md = newMetaData();
            putDescribe(md, "Task", TASK_DESCRIBE);

            ResultSet rs = md.getImportedKeys(null, null, "Task");
            java.util.Map<String, String> whoParentToFkName = new java.util.LinkedHashMap<>();
            String accountFk = null;
            while (rs.next()) {
                String fkColumn = rs.getString("FKCOLUMN_NAME");
                if ("WhoId".equals(fkColumn)) {
                    whoParentToFkName.put(rs.getString("PKTABLE_NAME"), rs.getString("FK_NAME"));
                } else if ("AccountId".equals(fkColumn)) {
                    accountFk = rs.getString("FK_NAME");
                }
            }
            rs.close();

            // Both polymorphic parents present (previously only the first was reported)...
            assertTrue(whoParentToFkName.containsKey("Contact"));
            assertTrue(whoParentToFkName.containsKey("Lead"));
            // ...with disambiguated FK names.
            assertEquals("FK_Task_WhoId_Contact", whoParentToFkName.get("Contact"));
            assertEquals("FK_Task_WhoId_Lead", whoParentToFkName.get("Lead"));
            // Single-target lookup keeps the un-suffixed FK name.
            assertEquals("FK_Task_AccountId", accountFk);
        }

        @Test
        void crossReferenceMatchesParentCaseInsensitivelyAndEmitsCanonicalName() throws Exception {
            SalesforceMetaData md = newMetaData();
            putDescribe(md, "Contact", CONTACT_DESCRIBE);

            // Caller lower-cases the parent identifier; must still resolve, with canonical casing.
            ResultSet rs = md.getCrossReference(null, null, "account", null, null, "Contact");
            assertTrue(rs.next());
            assertEquals("Account", rs.getString("PKTABLE_NAME"));
            assertEquals("PK_Account", rs.getString("PK_NAME"));
            assertEquals("AccountId", rs.getString("FKCOLUMN_NAME"));
            assertFalse(rs.next());
            rs.close();
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // F48 — INFORMATION_SCHEMA WHERE-clause validation and wildcard escaping
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class InformationSchemaFilter {

        @Test
        void noWhereClauseYieldsNullFilter() throws Exception {
            assertNull(extractFilter("SELECT * FROM INFORMATION_SCHEMA.TABLES"));
        }

        @Test
        void plainEqualityIsExtracted() throws Exception {
            assertEquals("Account",
                    extractFilter("SELECT * FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'Account'"));
        }

        @Test
        void wildcardCharactersInLiteralAreEscaped() throws Exception {
            // '_' in the literal must not act as a wildcard downstream.
            assertEquals("Order\\_Line\\_\\_c",
                    extractFilter("SELECT * FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'Order_Line__c'"));
        }

        @Test
        void likePredicateIsRejected() {
            InformationSchemaHandler handler = new InformationSchemaHandler(null);
            assertThrows(SQLException.class, () ->
                    handler.execute("SELECT * FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME LIKE 'Acc%'"));
        }

        @Test
        void additionalPredicateIsRejected() {
            InformationSchemaHandler handler = new InformationSchemaHandler(null);
            assertThrows(SQLException.class, () ->
                    handler.execute("SELECT * FROM INFORMATION_SCHEMA.COLUMNS "
                            + "WHERE TABLE_NAME = 'A' AND COLUMN_NAME = 'Id'"));
        }

        // R5 regression: common BI/metadata queries carry harmless extra conjuncts or trailing
        // clauses. These must still extract the TABLE_NAME filter, not throw.
        @Test
        void schemaEqualityConjunctIsTolerated() throws Exception {
            assertEquals("Account", extractFilter("SELECT * FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_SCHEMA = 'public' AND TABLE_NAME = 'Account'"));
        }

        @Test
        void catalogEqualityAndTrailingOrderByTolerated() throws Exception {
            assertEquals("Account", extractFilter("SELECT * FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_CATALOG = 'salesforce' AND TABLE_NAME = 'Account' ORDER BY TABLE_NAME"));
        }

        @Test
        void trailingLimitIsIgnored() throws Exception {
            assertEquals("Account", extractFilter(
                    "SELECT * FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'Account' LIMIT 10"));
        }

        @Test
        void topLevelOrIsRejected() {
            InformationSchemaHandler handler = new InformationSchemaHandler(null);
            assertThrows(SQLException.class, () ->
                    handler.execute("SELECT * FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_NAME = 'A' OR TABLE_NAME = 'B'"));
        }
    }
}
