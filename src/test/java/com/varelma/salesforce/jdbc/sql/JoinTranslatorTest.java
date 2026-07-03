package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for JOIN-to-SOQL translation via child-to-parent dot notation.
 * Uses a mock RelationshipResolver to avoid needing a live Salesforce connection.
 */
class JoinTranslatorTest {

    // ═══════════════════════════════════════════════════════════════════
    // Helpers
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.SelectStatement parseSelect(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        SqlAst.Statement stmt = new SqlParser(tokens).parse();
        return (SqlAst.SelectStatement) stmt;
    }

    /**
     * Mock resolver that knows about standard Salesforce relationships.
     */
    private static final JoinTranslator.RelationshipResolver MOCK_RESOLVER = (childObject, fkFieldName) -> {
        // Contact.AccountId → "Account"
        if ("Contact".equalsIgnoreCase(childObject) && "AccountId".equalsIgnoreCase(fkFieldName)) {
            return "Account";
        }
        // Opportunity.AccountId → "Account"
        if ("Opportunity".equalsIgnoreCase(childObject) && "AccountId".equalsIgnoreCase(fkFieldName)) {
            return "Account";
        }
        // Contact.ReportsToId → "ReportsTo"
        if ("Contact".equalsIgnoreCase(childObject) && "ReportsToId".equalsIgnoreCase(fkFieldName)) {
            return "ReportsTo";
        }
        // Case.ContactId → "Contact"
        if ("Case".equalsIgnoreCase(childObject) && "ContactId".equalsIgnoreCase(fkFieldName)) {
            return "Contact";
        }
        return null; // unknown relationship
    };

    /** Resolver that always returns null (simulates unresolvable relationship). */
    private static final JoinTranslator.RelationshipResolver NULL_RESOLVER = (obj, fk) -> null;

    // ═══════════════════════════════════════════════════════════════════
    // Analysis — translatable cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class AnalyzeTranslatableTests {

        @Test
        void innerJoinChildToParent() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);

            assertNotNull(analysis);
            assertEquals("Contact", analysis.childTable());
            assertEquals("c", analysis.childAlias());
            assertEquals("Account", analysis.parentTable());
            assertEquals("a", analysis.parentAlias());
            assertEquals("AccountId", analysis.fkField());
            assertEquals("Account", analysis.relationshipName());
            assertEquals(SqlAst.JoinType.INNER, analysis.joinType());
        }

        @Test
        void leftJoinTranslatable() throws SQLException {
            // Child-driven LEFT JOIN: the FK holder (Contact) is the driving/left table, so a
            // child-rooted SOQL relationship query preserves LEFT JOIN semantics (all contacts,
            // optional parent).
            var sel = parseSelect(
                    "SELECT c.FirstName, a.Name FROM Contact c LEFT JOIN Account a ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);

            assertNotNull(analysis);
            assertEquals(SqlAst.JoinType.LEFT, analysis.joinType());
        }

        @Test
        void parentDrivenLeftJoinFallsBackToClientSide() throws SQLException {
            // Parent-driven LEFT JOIN: Account (parent) is the driving/left table. A child-rooted
            // SOQL query over Contact would drop accounts that have no contacts, violating LEFT
            // JOIN semantics — so analyze() must return null to force client-side execution.
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a LEFT JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void reversedOnCondition() throws SQLException {
            // ON a.Id = c.AccountId (parent.Id on the left side)
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON a.Id = c.AccountId");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);

            assertNotNull(analysis);
            assertEquals("Contact", analysis.childTable());
            assertEquals("Account", analysis.parentTable());
            assertEquals("AccountId", analysis.fkField());
        }

        @Test
        void joinWithoutExplicitAliases() throws SQLException {
            // Tables without aliases — table name is used as alias
            var sel = parseSelect(
                    "SELECT Account.Name, Contact.FirstName FROM Account JOIN Contact ON Contact.AccountId = Account.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);

            assertNotNull(analysis);
            assertEquals("Contact", analysis.childTable());
            assertEquals("Contact", analysis.childAlias());
            assertEquals("Account", analysis.parentTable());
            assertEquals("Account", analysis.parentAlias());
        }

        @Test
        void opportunityToAccount() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, o.StageName FROM Account a JOIN Opportunity o ON o.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);

            assertNotNull(analysis);
            assertEquals("Opportunity", analysis.childTable());
            assertEquals("Account", analysis.parentTable());
            assertEquals("Account", analysis.relationshipName());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Analysis — non-translatable cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class AnalyzeNotTranslatableTests {

        @Test
        void rightJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a RIGHT JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void fullJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a FULL JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void crossJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a CROSS JOIN Contact c");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void arithmeticInWhereFallsBack() throws SQLException {
            // 'a.Amount + 5 > 10' is not valid SOQL — must fall back to client-side, not emit it.
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id "
                    + "WHERE a.Amount + 5 > 10");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void inSubqueryInWhereFallsBack() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id "
                    + "WHERE a.Id IN (SELECT AccountId FROM Opportunity)");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void multiTableJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a " +
                    "JOIN Contact c ON c.AccountId = a.Id " +
                    "JOIN Opportunity o ON o.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void nonIdJoinNotTranslatable() throws SQLException {
            // Neither side is .Id
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.Email = a.Email__c");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void unresolvedRelationshipNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, NULL_RESOLVER));
        }

        @Test
        void complexOnConditionNotTranslatable() throws SQLException {
            // ON has AND — not a simple equality
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id AND c.IsActive = TRUE");
            // This parses as a BinaryExpr("AND", ...) at the top level, not a simple "=" of two ColumnRefs
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void groupByWithJoinNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, COUNT(c.Id) FROM Account a JOIN Contact c ON c.AccountId = a.Id GROUP BY a.Name");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }

        @Test
        void caseExprNotTranslatable() throws SQLException {
            var sel = parseSelect(
                    "SELECT CASE WHEN a.Name = 'Acme' THEN 'Yes' ELSE 'No' END FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            assertNull(JoinTranslator.analyze(sel, MOCK_RESOLVER));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // SOQL generation
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class SoqlGenerationTests {

        @Test
        void simpleInnerJoinSoql() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName, c.LastName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            assertNotNull(analysis);

            String soql = JoinTranslator.toSoql(sel, analysis);
            // INNER JOIN excludes child rows with a null FK (unmatched), so the child-rooted SOQL
            // AND-s in 'AccountId != null' (review fix F15).
            assertEquals("SELECT Account.Name, FirstName, LastName FROM Contact WHERE AccountId != null", soql);
        }

        @Test
        void leftJoinSoql() throws SQLException {
            // Child-driven LEFT JOIN (Contact is the driving table) — translatable to a
            // child-rooted SOQL where the parent (Account) fields are null when absent.
            var sel = parseSelect(
                    "SELECT c.FirstName, a.Name FROM Contact c LEFT JOIN Account a ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            assertNotNull(analysis);

            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT FirstName, Account.Name FROM Contact", soql);
        }

        @Test
        void joinWithWhereOnChild() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id WHERE c.LastName = 'Doe'");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE (LastName = 'Doe') AND AccountId != null", soql);
        }

        @Test
        void joinWithWhereOnParent() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id WHERE a.Industry = 'Tech'");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE (Account.Industry = 'Tech') AND AccountId != null", soql);
        }

        @Test
        void joinWithNotLikeWraps() throws SQLException {
            // SOQL rejects infix 'field NOT LIKE'; negation must wrap the condition.
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id "
                            + "WHERE c.LastName NOT LIKE 'Sim%'");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact "
                    + "WHERE ((NOT LastName LIKE 'Sim%')) AND AccountId != null", soql);
        }

        @Test
        void joinWithOrderBy() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id ORDER BY a.Name ASC");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE AccountId != null ORDER BY Account.Name ASC", soql);
        }

        @Test
        void joinWithLimit() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id LIMIT 10");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE AccountId != null LIMIT 10", soql);
        }

        @Test
        void joinWithLimitAndOffset() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id LIMIT 10 OFFSET 20");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE AccountId != null LIMIT 10 OFFSET 20", soql);
        }

        @Test
        void joinWithMultipleParentFields() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, a.Industry, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, Account.Industry, FirstName FROM Contact WHERE AccountId != null", soql);
        }

        @Test
        void unqualifiedColumnOnChild() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE AccountId != null", soql);
        }

        @Test
        void joinWithInClause() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id WHERE a.Industry IN ('Tech', 'Finance')");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            String soql = JoinTranslator.toSoql(sel, analysis);
            assertEquals("SELECT Account.Name, FirstName FROM Contact WHERE (Account.Industry IN ('Tech', 'Finance')) AND AccountId != null", soql);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Output column names
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class OutputColumnTests {

        @Test
        void outputColumnsMatchSqlAliases() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            List<String> output = JoinTranslator.buildOutputColumnNames(sel.columns(), analysis);

            assertEquals(2, output.size());
            assertEquals("a.Name", output.get(0));
            assertEquals("c.FirstName", output.get(1));
        }

        @Test
        void outputColumnsWithExplicitAlias() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name AS account_name, c.FirstName AS first FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            List<String> output = JoinTranslator.buildOutputColumnNames(sel.columns(), analysis);

            assertEquals(2, output.size());
            assertEquals("account_name", output.get(0));
            assertEquals("first", output.get(1));
        }

        @Test
        void soqlColumnNames() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name, a.Industry, c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            List<String> soqlCols = JoinTranslator.buildSoqlColumnNames(sel.columns(), analysis);

            assertEquals(3, soqlCols.size());
            assertEquals("Account.Name", soqlCols.get(0));
            assertEquals("Account.Industry", soqlCols.get(1));
            assertEquals("FirstName", soqlCols.get(2));
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Relationship-aware JSON parsing
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class RelationshipParsingTests {

        @Test
        void parseRelationshipRecord() {
            String json = "{\"totalSize\":1,\"done\":true,\"records\":["
                    + "{\"attributes\":{\"type\":\"Contact\"},\"Account\":{\"attributes\":{\"type\":\"Account\"},\"Name\":\"Acme\"},\"FirstName\":\"John\"}"
                    + "]}";
            List<String> cols = List.of("Account.Name", "FirstName");
            var rows = JoinTranslator.parseRelationshipRecords(json, cols, "Account");

            assertEquals(1, rows.size());
            assertEquals("Acme", rows.get(0).get("Account.Name"));
            assertEquals("John", rows.get(0).get("FirstName"));
        }

        @Test
        void parseRelationshipRecordNullParent() {
            // LEFT JOIN where Contact has no associated Account
            String json = "{\"totalSize\":1,\"done\":true,\"records\":["
                    + "{\"attributes\":{\"type\":\"Contact\"},\"Account\":null,\"FirstName\":\"Jane\"}"
                    + "]}";
            List<String> cols = List.of("Account.Name", "FirstName");
            var rows = JoinTranslator.parseRelationshipRecords(json, cols, "Account");

            assertEquals(1, rows.size());
            assertNull(rows.get(0).get("Account.Name"));
            assertEquals("Jane", rows.get(0).get("FirstName"));
        }

        @Test
        void parseMultipleRelationshipFields() {
            String json = "{\"totalSize\":1,\"done\":true,\"records\":["
                    + "{\"attributes\":{\"type\":\"Contact\"},"
                    + "\"Account\":{\"attributes\":{\"type\":\"Account\"},\"Name\":\"Globex\",\"Industry\":\"Tech\"},"
                    + "\"FirstName\":\"Alice\"}"
                    + "]}";
            List<String> cols = List.of("Account.Name", "Account.Industry", "FirstName");
            var rows = JoinTranslator.parseRelationshipRecords(json, cols, "Account");

            assertEquals(1, rows.size());
            assertEquals("Globex", rows.get(0).get("Account.Name"));
            assertEquals("Tech", rows.get(0).get("Account.Industry"));
            assertEquals("Alice", rows.get(0).get("FirstName"));
        }

        @Test
        void parseMultipleRecords() {
            String json = "{\"totalSize\":2,\"done\":true,\"records\":["
                    + "{\"attributes\":{\"type\":\"Contact\"},\"Account\":{\"attributes\":{\"type\":\"Account\"},\"Name\":\"Acme\"},\"FirstName\":\"John\"},"
                    + "{\"attributes\":{\"type\":\"Contact\"},\"Account\":{\"attributes\":{\"type\":\"Account\"},\"Name\":\"Globex\"},\"FirstName\":\"Jane\"}"
                    + "]}";
            List<String> cols = List.of("Account.Name", "FirstName");
            var rows = JoinTranslator.parseRelationshipRecords(json, cols, "Account");

            assertEquals(2, rows.size());
            assertEquals("Acme", rows.get(0).get("Account.Name"));
            assertEquals("John", rows.get(0).get("FirstName"));
            assertEquals("Globex", rows.get(1).get("Account.Name"));
            assertEquals("Jane", rows.get(1).get("FirstName"));
        }

        @Test
        void parseEmptyRecords() {
            String json = "{\"totalSize\":0,\"done\":true,\"records\":[]}";
            List<String> cols = List.of("Account.Name", "FirstName");
            var rows = JoinTranslator.parseRelationshipRecords(json, cols, "Account");

            assertEquals(0, rows.size());
        }

        @Test
        void extractNestedObjectPresent() {
            String record = "{\"Account\":{\"Name\":\"Acme\"},\"FirstName\":\"John\"}";
            String nested = JoinTranslator.extractNestedObject(record, "Account");
            assertNotNull(nested);
            assertTrue(nested.contains("\"Name\":\"Acme\""));
        }

        @Test
        void extractNestedObjectNull() {
            String record = "{\"Account\":null,\"FirstName\":\"John\"}";
            String nested = JoinTranslator.extractNestedObject(record, "Account");
            assertNull(nested);
        }

        @Test
        void extractNestedObjectMissing() {
            String record = "{\"FirstName\":\"John\"}";
            String nested = JoinTranslator.extractNestedObject(record, "Account");
            assertNull(nested);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Column remapping
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ColumnRemapTests {

        @Test
        void parentAliasRemappedToRelationship() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            var col = new SqlAst.ColumnRef("a", "Name");
            assertEquals("Account.Name", JoinTranslator.remapColumn(col, analysis));
        }

        @Test
        void childAliasRemappedToDirect() throws SQLException {
            var sel = parseSelect(
                    "SELECT c.FirstName FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            var col = new SqlAst.ColumnRef("c", "FirstName");
            assertEquals("FirstName", JoinTranslator.remapColumn(col, analysis));
        }

        @Test
        void unqualifiedColumnPassedThrough() throws SQLException {
            var sel = parseSelect(
                    "SELECT a.Name FROM Account a JOIN Contact c ON c.AccountId = a.Id");
            var analysis = JoinTranslator.analyze(sel, MOCK_RESOLVER);
            var col = new SqlAst.ColumnRef(null, "FirstName");
            assertEquals("FirstName", JoinTranslator.remapColumn(col, analysis));
        }
    }
}
