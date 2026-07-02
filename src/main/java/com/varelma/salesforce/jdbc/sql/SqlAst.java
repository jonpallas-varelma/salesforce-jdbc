package com.varelma.salesforce.jdbc.sql;

import java.util.List;

/**
 * Abstract Syntax Tree nodes for SQL statements.
 * <p>
 * This class defines a sealed hierarchy of immutable record types representing
 * parsed SQL statements and their components. The AST is produced by {@link SqlParser}
 * and consumed by {@link SoqlTranslator} and {@link QueryExecutor}.
 * </p>
 *
 * <h2>AST Structure</h2>
 * <ul>
 *   <li><strong>Statements:</strong> {@link Statement} is the top-level sealed interface
 *       with implementations for SELECT, INSERT, UPDATE, DELETE, UNION, and DDL statements.</li>
 *   <li><strong>Expressions:</strong> {@link Expression} represents value expressions including
 *       literals, identifiers, operators, functions, and subqueries.</li>
 *   <li><strong>Clauses:</strong> Helper records for FROM, WHERE, GROUP BY, ORDER BY, etc.</li>
 * </ul>
 *
 * <h2>Immutability</h2>
 * All nodes use Java records and are immutable. This ensures thread-safe AST sharing
 * across the SQL processing pipeline.
 *
 * <h2>Usage</h2>
 * The typical flow is:
 * <pre>
 * String sql = "SELECT id, name FROM Account WHERE Industry = 'Tech'";
 * List&lt;SqlToken&gt; tokens = new SqlTokenizer(sql).tokenize();
 * SqlAst.SelectStatement ast = (SqlAst.SelectStatement) new SqlParser(tokens).parse();
 * String soql = new SoqlTranslator().translate(ast);
 * </pre>
 *
 * @see SqlParser
 * @see SoqlTranslator
 * @see QueryExecutor
 */
public final class SqlAst {

    private SqlAst() {} // utility class

    // ═══════════════════════════════════════════════════════════════════
    // Top-level statements
    // ═══════════════════════════════════════════════════════════════════

    /** Marker interface for all SQL statement types. */
    public sealed interface Statement permits
            SelectStatement, InsertStatement, UpdateStatement, DeleteStatement, UnionStatement,
            CreateTableStatement, AlterTableStatement, DropTableStatement, CallStatement,
            MergeStatement {}

    public record SelectStatement(
            boolean distinct,
            List<SelectItem> columns,
            FromClause from,
            Expression where,
            List<Expression> groupBy,
            Expression having,
            List<OrderByItem> orderBy,
            Integer limit,
            Integer offset
    ) implements Statement {}

    public record InsertStatement(
            String table,
            List<String> columns,
            List<List<Expression>> valueRows,   // for INSERT ... VALUES
            Statement selectSource               // for INSERT ... SELECT[/UNION] (null if VALUES)
    ) implements Statement {}

    public record UpdateStatement(
            String table,
            List<SetClause> setClauses,
            Expression where
    ) implements Statement {}

    public record DeleteStatement(
            String table,
            Expression where
    ) implements Statement {}

    public record UnionStatement(
            Statement left,
            Statement right,
            boolean all,
            SetOperationType type,
            List<OrderByItem> orderBy,   // trailing ORDER BY applied to the whole set result (null if none)
            Integer limit,               // trailing LIMIT applied to the whole set result (null if none)
            Integer offset               // trailing OFFSET applied to the whole set result (null if none)
    ) implements Statement {}

    // ═══════════════════════════════════════════════════════════════════
    // DDL statements
    // ═══════════════════════════════════════════════════════════════════

    public record CreateTableStatement(
            String table,
            List<ColumnDefinition> columns,
            List<TableConstraint> constraints
    ) implements Statement {}

    public record ColumnDefinition(
            String name,
            String dataType,
            Integer length,
            Integer precision,
            Integer scale,
            boolean nullable,
            String defaultValue
    ) {}

    public record TableConstraint(
            ConstraintType type,
            String name,
            List<String> columns,
            String refTable,
            List<String> refColumns
    ) {}

    public enum ConstraintType { PRIMARY_KEY, UNIQUE, FOREIGN_KEY }

    public record AlterTableStatement(
            String table,
            List<AlterAction> actions
    ) implements Statement {}

    public sealed interface AlterAction permits AddColumn, DropColumn, RenameColumn, ModifyColumn {}

    public record AddColumn(ColumnDefinition column) implements AlterAction {}
    public record DropColumn(String column) implements AlterAction {}
    public record RenameColumn(String oldName, String newName) implements AlterAction {}
    public record ModifyColumn(ColumnDefinition column) implements AlterAction {}

    public record DropTableStatement(
            String table,
            boolean ifExists
    ) implements Statement {}

    // ═══════════════════════════════════════════════════════════════════
    // Callable statement
    // ═══════════════════════════════════════════════════════════════════

    public record CallStatement(
            String procedureName,
            List<Expression> arguments
    ) implements Statement {}

    // ═══════════════════════════════════════════════════════════════════
    // MERGE / UPSERT statement
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Represents both MERGE INTO and UPSERT INTO statements.
     * Both map to Salesforce's native upsert endpoint:
     * {@code PATCH /services/data/v62.0/sobjects/{Object}/{KeyField}/{KeyValue}}
     * <p>
     * Supported SQL syntaxes:
     * <pre>
     * -- MERGE INTO syntax (SQL-standard flavor)
     * MERGE INTO Account (ExternalId__c, Name, Industry)
     *     KEY (ExternalId__c)
     *     VALUES ('EXT001', 'Acme', 'Tech')
     *
     * -- UPSERT INTO syntax (Salesforce-friendly shorthand)
     * UPSERT INTO Account (ExternalId__c, Name, Industry)
     *     VALUES ('EXT001', 'Acme', 'Tech')
     *     ON ExternalId__c
     *
     * -- MERGE INTO with USING/ON/WHEN (simplified SQL-standard MERGE)
     * MERGE INTO Account USING (VALUES ('EXT001', 'Acme'))
     *     ON ExternalId__c
     *     WHEN MATCHED THEN UPDATE SET Name = 'Acme'
     *     WHEN NOT MATCHED THEN INSERT (ExternalId__c, Name) VALUES ('EXT001', 'Acme')
     * </pre>
     *
     * @param table        target sObject name (e.g., "Account")
     * @param columns      column names for the values
     * @param valueRows    one or more rows of values
     * @param keyField     external ID field for upsert matching (e.g., "ExternalId__c")
     */
    public record MergeStatement(
            String table,
            List<String> columns,
            List<List<Expression>> valueRows,
            String keyField
    ) implements Statement {}

    // ═══════════════════════════════════════════════════════════════════
    // SELECT components
    // ═══════════════════════════════════════════════════════════════════

    /** A single item in the SELECT list. */
    public sealed interface SelectItem permits AllColumns, TableAllColumns, ExpressionItem {}

    /** SELECT * */
    public record AllColumns() implements SelectItem {}

    /** SELECT t.* */
    public record TableAllColumns(String table) implements SelectItem {}

    /** SELECT expr [AS alias] */
    public record ExpressionItem(Expression expr, String alias) implements SelectItem {}

    public record FromClause(TableRef primary, List<JoinClause> joins) {}

    public record TableRef(String table, String alias) {}

    public record JoinClause(JoinType type, TableRef table, Expression on) {}

    public enum JoinType { INNER, LEFT, RIGHT, FULL, CROSS }

    public record OrderByItem(Expression expr, boolean ascending, NullOrder nullOrder) {}

    public enum NullOrder { FIRST, LAST, DEFAULT }

    public record SetClause(String column, Expression value) {}

    public enum SetOperationType { UNION, INTERSECT, EXCEPT }

    // ═══════════════════════════════════════════════════════════════════
    // Expressions
    // ═══════════════════════════════════════════════════════════════════

    /** Marker interface for all expression types. */
    public sealed interface Expression permits
            ColumnRef, Literal, Parameter, BinaryExpr, UnaryExpr,
            BetweenExpr, InExpr, InSubquery, ExistsExpr, LikeExpr, IsNullExpr,
            FunctionCall, CaseExpr, CastExpr, SubqueryExpr, ParenExpr {}

    /** A column reference: [table.]column */
    public record ColumnRef(String table, String column) implements Expression {}

    /** A literal value: string, number, boolean, or null */
    public record Literal(Object value, LiteralType type) implements Expression {}

    public enum LiteralType { STRING, NUMBER, BOOLEAN, NULL }

    /** A ? parameter marker with its 1-based index */
    public record Parameter(int index) implements Expression {}

    /** Binary expression: left op right (e.g., a + b, x = 5, a AND b) */
    public record BinaryExpr(Expression left, String op, Expression right) implements Expression {}

    /** Unary expression: op operand (e.g., -x, NOT cond) */
    public record UnaryExpr(String op, Expression operand) implements Expression {}

    /** expr [NOT] BETWEEN low AND high */
    public record BetweenExpr(Expression expr, Expression low, Expression high, boolean not) implements Expression {}

    /** expr [NOT] IN (val1, val2, ...) */
    public record InExpr(Expression expr, List<Expression> values, boolean not) implements Expression {}

    /** expr [NOT] IN (subquery) — subquery may be a SELECT or a UNION/INTERSECT/EXCEPT. */
    public record InSubquery(Expression expr, Statement subquery, boolean not) implements Expression {}

    /** [NOT] EXISTS (subquery) — subquery may be a SELECT or a set operation. */
    public record ExistsExpr(Statement subquery, boolean not) implements Expression {}

    /** expr [NOT] LIKE pattern */
    public record LikeExpr(Expression expr, Expression pattern, boolean not) implements Expression {}

    /** expr IS [NOT] NULL */
    public record IsNullExpr(Expression expr, boolean not) implements Expression {}

    /** function(args) e.g. COUNT(*), SUM(Amount), COUNT(DISTINCT Name) */
    public record FunctionCall(String name, List<Expression> args, boolean distinct) implements Expression {}

    /** CASE [expr] WHEN cond THEN result ... [ELSE default] END */
    public record CaseExpr(
            Expression operand,         // null for searched CASE
            List<WhenClause> whens,
            Expression elseExpr         // null if no ELSE
    ) implements Expression {}

    public record WhenClause(Expression condition, Expression result) {}

    /** CAST(expr AS type) */
    public record CastExpr(Expression expr, String targetType) implements Expression {}

    /** A subquery expression used as a value: (SELECT ...) — may also wrap a set operation. */
    public record SubqueryExpr(Statement subquery) implements Expression {}

    /** Parenthesized expression: (expr) */
    public record ParenExpr(Expression inner) implements Expression {}
}
