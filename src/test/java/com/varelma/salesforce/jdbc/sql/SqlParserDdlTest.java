package com.varelma.salesforce.jdbc.sql;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DDL (CREATE TABLE, ALTER TABLE, DROP TABLE) and CALL statement parsing.
 */
class SqlParserDdlTest {

    private SqlAst.Statement parse(String sql) {
        List<SqlToken> tokens = new SqlTokenizer(sql).tokenize();
        return new SqlParser(tokens).parse();
    }

    // ═══════════════════════════════════════════════════════════════════
    // CREATE TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class CreateTableTests {

        @Test
        void simpleCreateTable() {
            var stmt = parse("CREATE TABLE MyObject (Name VARCHAR(255), Amount DECIMAL(18,2))");
            assertInstanceOf(SqlAst.CreateTableStatement.class, stmt);
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("MyObject", create.table());
            assertEquals(2, create.columns().size());
            assertEquals("Name", create.columns().get(0).name());
            assertEquals("VARCHAR", create.columns().get(0).dataType());
            assertEquals(255, create.columns().get(0).length());
            assertEquals("Amount", create.columns().get(1).name());
            assertEquals("DECIMAL", create.columns().get(1).dataType());
            assertEquals(18, create.columns().get(1).precision());
            assertEquals(2, create.columns().get(1).scale());
        }

        @Test
        void createTableWithSuffix() {
            var stmt = parse("CREATE TABLE MyObject__c (Field__c VARCHAR(100))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("MyObject__c", create.table());
            assertEquals("Field__c", create.columns().get(0).name());
        }

        @Test
        void createTableNotNull() {
            var stmt = parse("CREATE TABLE T (Col1 INTEGER NOT NULL)");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertFalse(create.columns().get(0).nullable());
        }

        @Test
        void createTableWithDefault() {
            var stmt = parse("CREATE TABLE T (Status VARCHAR(50) DEFAULT 'Active')");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("Active", create.columns().get(0).defaultValue());
        }

        @Test
        void createTableBooleanDefault() {
            var stmt = parse("CREATE TABLE T (Active BOOLEAN DEFAULT TRUE)");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("BOOLEAN", create.columns().get(0).dataType());
            assertEquals("true", create.columns().get(0).defaultValue());
        }

        @Test
        void createTableNegativeNumericDefault() {
            // The lexer emits '-' as a separate operator token; the DEFAULT clause recombines it.
            var stmt = parse("CREATE TABLE T (Score INTEGER DEFAULT -5)");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("-5", create.columns().get(0).defaultValue());
        }

        @Test
        void createTableMultipleTypes() {
            var stmt = parse("CREATE TABLE T (A INT, B BIGINT, C FLOAT, D DOUBLE, E DATE, F TIMESTAMP, G TEXT, H BLOB)");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals(8, create.columns().size());
            assertEquals("INT", create.columns().get(0).dataType());
            assertEquals("BIGINT", create.columns().get(1).dataType());
            assertEquals("FLOAT", create.columns().get(2).dataType());
            assertEquals("DOUBLE", create.columns().get(3).dataType());
            assertEquals("DATE", create.columns().get(4).dataType());
            assertEquals("TIMESTAMP", create.columns().get(5).dataType());
            assertEquals("TEXT", create.columns().get(6).dataType());
            assertEquals("BLOB", create.columns().get(7).dataType());
        }

        @Test
        void createTableWithPrimaryKey() {
            var stmt = parse("CREATE TABLE T (Id INTEGER, Name VARCHAR(100), PRIMARY KEY (Id))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals(2, create.columns().size());
            assertEquals(1, create.constraints().size());
            assertEquals(SqlAst.ConstraintType.PRIMARY_KEY, create.constraints().get(0).type());
            assertEquals(List.of("Id"), create.constraints().get(0).columns());
        }

        @Test
        void createTableWithUniqueConstraint() {
            var stmt = parse("CREATE TABLE T (Email VARCHAR(255), UNIQUE (Email))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals(1, create.constraints().size());
            assertEquals(SqlAst.ConstraintType.UNIQUE, create.constraints().get(0).type());
        }

        @Test
        void createTableWithForeignKey() {
            var stmt = parse("CREATE TABLE T (ParentId INTEGER, FOREIGN KEY (ParentId) REFERENCES Parent (Id))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals(1, create.constraints().size());
            var fk = create.constraints().get(0);
            assertEquals(SqlAst.ConstraintType.FOREIGN_KEY, fk.type());
            assertEquals("Parent", fk.refTable());
            assertEquals(List.of("Id"), fk.refColumns());
        }

        @Test
        void createTableWithNamedConstraint() {
            var stmt = parse("CREATE TABLE T (Id INTEGER, CONSTRAINT pk_t PRIMARY KEY (Id))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("pk_t", create.constraints().get(0).name());
        }

        @Test
        void createTableNullableByDefault() {
            var stmt = parse("CREATE TABLE T (Name VARCHAR(100))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertTrue(create.columns().get(0).nullable());
        }

        @Test
        void createTableWithSemicolon() {
            var stmt = parse("CREATE TABLE T (A INTEGER);");
            assertInstanceOf(SqlAst.CreateTableStatement.class, stmt);
        }

        @Test
        void createTableSmallint() {
            var stmt = parse("CREATE TABLE T (Qty SMALLINT)");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("SMALLINT", create.columns().get(0).dataType());
        }

        @Test
        void createTableNumericWithPrecision() {
            var stmt = parse("CREATE TABLE T (Price NUMERIC(10, 4))");
            var create = (SqlAst.CreateTableStatement) stmt;
            assertEquals("NUMERIC", create.columns().get(0).dataType());
            assertEquals(10, create.columns().get(0).precision());
            assertEquals(4, create.columns().get(0).scale());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ALTER TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class AlterTableTests {

        @Test
        void alterTableAddColumn() {
            var stmt = parse("ALTER TABLE MyObject ADD COLUMN NewField VARCHAR(100)");
            assertInstanceOf(SqlAst.AlterTableStatement.class, stmt);
            var alter = (SqlAst.AlterTableStatement) stmt;
            assertEquals("MyObject", alter.table());
            assertEquals(1, alter.actions().size());
            assertInstanceOf(SqlAst.AddColumn.class, alter.actions().get(0));
            var add = (SqlAst.AddColumn) alter.actions().get(0);
            assertEquals("NewField", add.column().name());
            assertEquals("VARCHAR", add.column().dataType());
        }

        @Test
        void alterTableAddWithoutColumnKeyword() {
            var stmt = parse("ALTER TABLE T ADD Field1 INTEGER NOT NULL");
            var alter = (SqlAst.AlterTableStatement) stmt;
            var add = (SqlAst.AddColumn) alter.actions().get(0);
            assertEquals("Field1", add.column().name());
            assertFalse(add.column().nullable());
        }

        @Test
        void alterTableDropColumn() {
            var stmt = parse("ALTER TABLE T DROP COLUMN OldField");
            var alter = (SqlAst.AlterTableStatement) stmt;
            assertInstanceOf(SqlAst.DropColumn.class, alter.actions().get(0));
            assertEquals("OldField", ((SqlAst.DropColumn) alter.actions().get(0)).column());
        }

        @Test
        void alterTableDropWithoutColumnKeyword() {
            var stmt = parse("ALTER TABLE T DROP Field1");
            var alter = (SqlAst.AlterTableStatement) stmt;
            assertEquals("Field1", ((SqlAst.DropColumn) alter.actions().get(0)).column());
        }

        @Test
        void alterTableModifyColumn() {
            var stmt = parse("ALTER TABLE T MODIFY COLUMN Name VARCHAR(500)");
            var alter = (SqlAst.AlterTableStatement) stmt;
            assertInstanceOf(SqlAst.ModifyColumn.class, alter.actions().get(0));
            var mod = (SqlAst.ModifyColumn) alter.actions().get(0);
            assertEquals("Name", mod.column().name());
            assertEquals(500, mod.column().length());
        }

        @Test
        void alterTableRenameColumn() {
            var stmt = parse("ALTER TABLE T RENAME COLUMN OldName TO NewName");
            var alter = (SqlAst.AlterTableStatement) stmt;
            assertInstanceOf(SqlAst.RenameColumn.class, alter.actions().get(0));
            var rename = (SqlAst.RenameColumn) alter.actions().get(0);
            assertEquals("OldName", rename.oldName());
            assertEquals("NewName", rename.newName());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DROP TABLE
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class DropTableTests {

        @Test
        void simpleDropTable() {
            var stmt = parse("DROP TABLE MyObject");
            assertInstanceOf(SqlAst.DropTableStatement.class, stmt);
            var drop = (SqlAst.DropTableStatement) stmt;
            assertEquals("MyObject", drop.table());
            assertFalse(drop.ifExists());
        }

        @Test
        void dropTableIfExists() {
            var stmt = parse("DROP TABLE IF EXISTS MyObject");
            var drop = (SqlAst.DropTableStatement) stmt;
            assertEquals("MyObject", drop.table());
            assertTrue(drop.ifExists());
        }

        @Test
        void dropTableWithSuffix() {
            var stmt = parse("DROP TABLE MyObject__c");
            var drop = (SqlAst.DropTableStatement) stmt;
            assertEquals("MyObject__c", drop.table());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // CALL
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class CallTests {

        @Test
        void callNoArgs() {
            var stmt = parse("CALL myProcedure()");
            assertInstanceOf(SqlAst.CallStatement.class, stmt);
            var call = (SqlAst.CallStatement) stmt;
            assertEquals("myProcedure", call.procedureName());
            assertTrue(call.arguments().isEmpty());
        }

        @Test
        void callWithStringArg() {
            var stmt = parse("CALL myProc('hello')");
            var call = (SqlAst.CallStatement) stmt;
            assertEquals(1, call.arguments().size());
            assertInstanceOf(SqlAst.Literal.class, call.arguments().get(0));
            var lit = (SqlAst.Literal) call.arguments().get(0);
            assertEquals("hello", lit.value());
        }

        @Test
        void callWithMultipleArgs() {
            var stmt = parse("CALL myProc('arg1', 42, TRUE)");
            var call = (SqlAst.CallStatement) stmt;
            assertEquals(3, call.arguments().size());
        }

        @Test
        void callWithParameterMarkers() {
            var stmt = parse("CALL myProc(?, ?)");
            var call = (SqlAst.CallStatement) stmt;
            assertEquals(2, call.arguments().size());
            assertInstanceOf(SqlAst.Parameter.class, call.arguments().get(0));
        }

        @Test
        void callNoParens() {
            var stmt = parse("CALL myProcedure");
            var call = (SqlAst.CallStatement) stmt;
            assertEquals("myProcedure", call.procedureName());
            assertTrue(call.arguments().isEmpty());
        }

        @Test
        void callWithNullArg() {
            var stmt = parse("CALL myProc(NULL, 'test')");
            var call = (SqlAst.CallStatement) stmt;
            assertEquals(2, call.arguments().size());
            var nullLit = (SqlAst.Literal) call.arguments().get(0);
            assertEquals(SqlAst.LiteralType.NULL, nullLit.type());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Error cases
    // ═══════════════════════════════════════════════════════════════════

    @Nested
    class ErrorTests {

        @Test
        void createTableMissingParen() {
            assertThrows(SqlParseException.class, () -> parse("CREATE TABLE T"));
        }

        @Test
        void alterTableInvalidAction() {
            assertThrows(SqlParseException.class, () -> parse("ALTER TABLE T TRUNCATE"));
        }

        @Test
        void dropTableMissingName() {
            assertThrows(SqlParseException.class, () -> parse("DROP TABLE"));
        }
    }
}
