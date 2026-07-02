package com.varelma.salesforce.jdbc.sql;

import java.util.ArrayList;
import java.util.List;

import static com.varelma.salesforce.jdbc.sql.SqlTokenType.*;

/**
 * Recursive descent SQL parser.
 * Converts a list of tokens from {@link SqlTokenizer} into an AST ({@link SqlAst}).
 * <p>
 * Supports SQL-92 DML, DDL, and Query syntax including:
 * </p>
 *
 * <h2>Supported SQL Statements</h2>
 * <ul>
 *   <li><strong>DML:</strong> SELECT, INSERT, UPDATE, DELETE, MERGE, UPSERT, CALL</li>
 *   <li><strong>DDL:</strong> CREATE TABLE, ALTER TABLE, DROP TABLE</li>
 * </ul>
 *
 * <h2>Query Features</h2>
 * <ul>
 *   <li>JOINs: INNER, LEFT, RIGHT, FULL OUTER, CROSS</li>
 *   <li>Set operations: UNION, INTERSECT, EXCEPT with ALL variant</li>
 *   <li>Subqueries in WHERE (IN/EXISTS) and SELECT (scalar) clauses. Note: derived-table
 *       subqueries in the FROM clause are not currently supported.</li>
 *   <li>Common table expressions: WITH clause</li>
 *   <li>Window functions: OVER, PARTITION BY, ORDER BY</li>
 *   <li>Aggregate functions: COUNT, SUM, AVG, MIN, MAX, GROUP_CONCAT, etc.</li>
 *   <li>Expressions: BETWEEN, IN, CASE/WHEN, CAST, arithmetic, string, and comparison operators</li>
 *   <li>Sorting and grouping: ORDER BY, GROUP BY, HAVING</li>
 *   <li>LIMIT and OFFSET clauses</li>
 * </ul>
 *
 * <h2>Parameter Binding</h2>
 * The parser automatically assigns indices to {@code ?} placeholders in the SQL,
 * which can be bound via {@link com.varelma.salesforce.jdbc.SalesforcePreparedStatement}.
 *
 * @see SqlTokenizer
 * @see SqlAst
 * @see SqlParseException
 */
public class SqlParser {

    private final List<SqlToken> tokens;
    private int pos;
    private int parameterIndex = 0;

    /**
     * Live recursion depth of the mutually-recursive expression grammar
     * (parseExpression / parseNot / parseUnary / parsePrimary). Guards against
     * a crafted query with deeply nested parentheses / NOT / unary operators
     * overflowing the JVM stack with an uncatchable {@link StackOverflowError};
     * instead a normal, catchable {@link SqlParseException} is thrown once the
     * limit is exceeded.
     */
    private int expressionDepth = 0;

    /** Maximum expression nesting depth before a {@link SqlParseException} is raised. */
    private static final int MAX_EXPRESSION_DEPTH = 500;

    public SqlParser(List<SqlToken> tokens) {
        this.tokens = tokens;
        this.pos = 0;
    }

    private void enterExpression() {
        if (++expressionDepth > MAX_EXPRESSION_DEPTH) {
            throw error("Expression nesting too deep (limit " + MAX_EXPRESSION_DEPTH + ")");
        }
    }

    private void leaveExpression() {
        expressionDepth--;
    }

    /**
     * Parses the token list into a top-level SQL statement.
     */
    public SqlAst.Statement parse() {
        SqlAst.Statement stmt = parseStatement();
        // Allow optional trailing semicolon
        if (check(SEMICOLON)) advance();
        expect(EOF, "Expected end of SQL");
        return stmt;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Statement dispatch
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.Statement parseStatement() {
        if (check(SELECT)) return parseSelectOrUnion();
        if (check(INSERT)) return parseInsert();
        if (check(UPDATE)) return parseUpdate();
        if (check(DELETE)) return parseDelete();
        if (check(CREATE)) return parseCreateTable();
        if (check(ALTER))  return parseAlterTable();
        if (check(DROP))   return parseDropTable();
        if (check(CALL))   return parseCall();
        if (check(MERGE))  return parseMerge();
        if (check(UPSERT)) return parseUpsert();

        throw error("Expected SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, CALL, MERGE, or UPSERT, got " + peek().type());
    }

    // ═══════════════════════════════════════════════════════════════════
    // SELECT [UNION/INTERSECT/EXCEPT]
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.Statement parseSelectOrUnion() {
        // UNION / EXCEPT bind more loosely than INTERSECT (SQL-92 precedence), so the
        // operands of UNION/EXCEPT are full INTERSECT-chains.
        SqlAst.Statement left = parseIntersect();

        while (check(UNION) || check(EXCEPT)) {
            SqlAst.SetOperationType opType;
            if (check(UNION)) {
                advance();
                opType = SqlAst.SetOperationType.UNION;
            } else {
                advance();
                opType = SqlAst.SetOperationType.EXCEPT;
            }

            boolean all = false;
            if (check(ALL)) {
                advance();
                all = true;
            }

            SqlAst.Statement right = parseIntersect();
            left = new SqlAst.UnionStatement(left, right, all, opType, null, null, null);
        }

        // A trailing ORDER BY / LIMIT / OFFSET applies to the whole (set-operation) result,
        // not just the final SELECT branch. The set-operation operands are parsed without
        // trailing clauses (parseSelectCore stops before ORDER/LIMIT/OFFSET), so we attach
        // them here to the top-level node.
        return attachTrailingClauses(left);
    }

    /**
     * Parses an INTERSECT-chain (higher precedence than UNION/EXCEPT).
     */
    private SqlAst.Statement parseIntersect() {
        SqlAst.Statement left = parseSelectCore();

        while (check(INTERSECT)) {
            advance();
            boolean all = false;
            if (check(ALL)) {
                advance();
                all = true;
            }
            SqlAst.Statement right = parseSelectCore();
            left = new SqlAst.UnionStatement(left, right, all, SqlAst.SetOperationType.INTERSECT, null, null, null);
        }

        return left;
    }

    /**
     * Parses a trailing ORDER BY / LIMIT / OFFSET (if any) and attaches it to the given
     * statement. For a bare SELECT the clauses live on the {@link SqlAst.SelectStatement};
     * for a set operation they live on the {@link SqlAst.UnionStatement} so the ordering
     * and limit apply to the combined result rather than the last branch.
     */
    private SqlAst.Statement attachTrailingClauses(SqlAst.Statement node) {
        List<SqlAst.OrderByItem> orderBy = null;
        if (check(ORDER)) {
            advance();
            expect(BY, "Expected BY after ORDER");
            orderBy = parseOrderByItems();
        }

        Integer limit = null;
        if (check(LIMIT)) {
            advance();
            limit = parseIntegerLiteral();
        }

        Integer offset = null;
        if (check(OFFSET)) {
            advance();
            offset = parseIntegerLiteral();
        }

        if (orderBy == null && limit == null && offset == null) {
            return node;
        }

        if (node instanceof SqlAst.SelectStatement sel) {
            return new SqlAst.SelectStatement(sel.distinct(), sel.columns(), sel.from(), sel.where(),
                    sel.groupBy(), sel.having(), orderBy, limit, offset);
        }
        if (node instanceof SqlAst.UnionStatement u) {
            return new SqlAst.UnionStatement(u.left(), u.right(), u.all(), u.type(), orderBy, limit, offset);
        }
        return node;
    }

    private SqlAst.SelectStatement parseSelectCore() {
        expect(SELECT, "Expected SELECT");

        // DISTINCT
        boolean distinct = false;
        if (check(DISTINCT)) {
            advance();
            distinct = true;
        }

        // Select items
        List<SqlAst.SelectItem> columns = parseSelectItems();

        // FROM clause
        SqlAst.FromClause from = null;
        if (check(FROM)) {
            advance();
            from = parseFromClause();
        }

        // WHERE clause
        SqlAst.Expression where = null;
        if (check(WHERE)) {
            advance();
            where = parseExpression();
        }

        // GROUP BY clause
        List<SqlAst.Expression> groupBy = null;
        if (check(GROUP)) {
            advance();
            expect(BY, "Expected BY after GROUP");
            groupBy = parseExpressionList();
        }

        // HAVING clause
        SqlAst.Expression having = null;
        if (check(HAVING)) {
            advance();
            having = parseExpression();
        }

        // ORDER BY / LIMIT / OFFSET are trailing clauses. They are parsed by the caller
        // (attachTrailingClauses) so that, in a set operation, they bind to the whole
        // result rather than to this individual SELECT branch (SQL-92 semantics).
        return new SqlAst.SelectStatement(distinct, columns, from, where, groupBy, having, null, null, null);
    }

    // ─── Select items ────────────────────────────────────────────────

    private List<SqlAst.SelectItem> parseSelectItems() {
        List<SqlAst.SelectItem> items = new ArrayList<>();
        items.add(parseSelectItem());
        while (check(COMMA)) {
            advance();
            items.add(parseSelectItem());
        }
        return items;
    }

    private SqlAst.SelectItem parseSelectItem() {
        // Check for * (all columns)
        if (check(STAR)) {
            advance();
            return new SqlAst.AllColumns();
        }

        // Check for table.* (e.g., a.*)
        if (check(IDENTIFIER) && peek(1) != null && peek(1).type() == DOT) {
            // Peek ahead to see if it's table.*
            if (peek(2) != null && peek(2).type() == STAR) {
                String table = advance().value();
                advance(); // dot
                advance(); // star
                return new SqlAst.TableAllColumns(table);
            }
        }

        // Expression [AS alias]
        SqlAst.Expression expr = parseExpression();
        String alias = null;

        if (check(AS)) {
            advance();
            alias = expectIdentifier("Expected alias after AS");
        } else if (check(IDENTIFIER) && !isReservedForClause(peek())) {
            // Implicit alias (no AS keyword)
            alias = advance().value();
        }

        return new SqlAst.ExpressionItem(expr, alias);
    }

    /**
     * Checks if a token is a keyword that starts a new clause,
     * so we don't mistakenly consume it as an alias.
     */
    private boolean isReservedForClause(SqlToken token) {
        return switch (token.type()) {
            case FROM, WHERE, GROUP, HAVING, ORDER, LIMIT, OFFSET,
                 UNION, INTERSECT, EXCEPT, ON, JOIN, INNER, LEFT,
                 RIGHT, FULL, CROSS, SET, INTO, VALUES -> true;
            default -> false;
        };
    }

    // ─── FROM clause ─────────────────────────────────────────────────

    private SqlAst.FromClause parseFromClause() {
        SqlAst.TableRef primary = parseTableRef();
        List<SqlAst.JoinClause> joins = new ArrayList<>();

        while (isJoinKeyword()) {
            joins.add(parseJoinClause());
        }

        return new SqlAst.FromClause(primary, joins);
    }

    private SqlAst.TableRef parseTableRef() {
        String table = expectIdentifier("Expected table name");
        String alias = null;

        if (check(AS)) {
            advance();
            alias = expectIdentifier("Expected alias after AS");
        } else if (check(IDENTIFIER) && !isReservedForClause(peek())) {
            alias = advance().value();
        }

        return new SqlAst.TableRef(table, alias);
    }

    private boolean isJoinKeyword() {
        SqlTokenType t = peek().type();
        return t == JOIN || t == INNER || t == LEFT || t == RIGHT || t == FULL || t == CROSS;
    }

    private SqlAst.JoinClause parseJoinClause() {
        SqlAst.JoinType joinType = SqlAst.JoinType.INNER; // default

        if (check(INNER)) {
            advance();
            joinType = SqlAst.JoinType.INNER;
        } else if (check(LEFT)) {
            advance();
            if (check(OUTER)) advance();
            joinType = SqlAst.JoinType.LEFT;
        } else if (check(RIGHT)) {
            advance();
            if (check(OUTER)) advance();
            joinType = SqlAst.JoinType.RIGHT;
        } else if (check(FULL)) {
            advance();
            if (check(OUTER)) advance();
            joinType = SqlAst.JoinType.FULL;
        } else if (check(CROSS)) {
            advance();
            joinType = SqlAst.JoinType.CROSS;
        }

        expect(JOIN, "Expected JOIN");

        SqlAst.TableRef table = parseTableRef();

        SqlAst.Expression on = null;
        if (joinType != SqlAst.JoinType.CROSS) {
            expect(ON, "Expected ON after JOIN table");
            on = parseExpression();
        }

        return new SqlAst.JoinClause(joinType, table, on);
    }

    // ─── ORDER BY items ──────────────────────────────────────────────

    private List<SqlAst.OrderByItem> parseOrderByItems() {
        List<SqlAst.OrderByItem> items = new ArrayList<>();
        items.add(parseOrderByItem());
        while (check(COMMA)) {
            advance();
            items.add(parseOrderByItem());
        }
        return items;
    }

    private SqlAst.OrderByItem parseOrderByItem() {
        SqlAst.Expression expr = parseExpression();
        boolean ascending = true;
        SqlAst.NullOrder nullOrder = SqlAst.NullOrder.DEFAULT;

        if (check(ASC)) {
            advance();
        } else if (check(DESC)) {
            advance();
            ascending = false;
        }

        if (check(NULLS)) {
            advance();
            if (check(FIRST)) {
                advance();
                nullOrder = SqlAst.NullOrder.FIRST;
            } else if (check(LAST)) {
                advance();
                nullOrder = SqlAst.NullOrder.LAST;
            } else {
                throw error("Expected FIRST or LAST after NULLS");
            }
        }

        return new SqlAst.OrderByItem(expr, ascending, nullOrder);
    }

    // ═══════════════════════════════════════════════════════════════════
    // INSERT
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.InsertStatement parseInsert() {
        expect(INSERT, "Expected INSERT");
        expect(INTO, "Expected INTO");

        String table = expectIdentifier("Expected table name");

        // Column list
        expect(LPAREN, "Expected (");
        List<String> columns = new ArrayList<>();
        columns.add(expectIdentifier("Expected column name"));
        while (check(COMMA)) {
            advance();
            columns.add(expectIdentifier("Expected column name"));
        }
        expect(RPAREN, "Expected )");

        // VALUES or SELECT
        if (check(VALUES)) {
            advance();
            List<List<SqlAst.Expression>> valueRows = new ArrayList<>();
            valueRows.add(parseValueRow());
            while (check(COMMA)) {
                advance();
                valueRows.add(parseValueRow());
            }
            return new SqlAst.InsertStatement(table, columns, valueRows, null);
        } else if (check(SELECT)) {
            // parseSelectOrUnion so INSERT ... SELECT ... UNION SELECT ... is accepted (M48).
            SqlAst.Statement selectSource = parseSelectOrUnion();
            return new SqlAst.InsertStatement(table, columns, null, selectSource);
        } else {
            throw error("Expected VALUES or SELECT after column list");
        }
    }

    private List<SqlAst.Expression> parseValueRow() {
        return parseValueTuple();
    }

    // ═══════════════════════════════════════════════════════════════════
    // UPDATE
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.UpdateStatement parseUpdate() {
        expect(UPDATE, "Expected UPDATE");
        String table = expectIdentifier("Expected table name");
        expect(SET, "Expected SET");

        List<SqlAst.SetClause> setClauses = new ArrayList<>();
        setClauses.add(parseSetClause());
        while (check(COMMA)) {
            advance();
            setClauses.add(parseSetClause());
        }

        SqlAst.Expression where = null;
        if (check(WHERE)) {
            advance();
            where = parseExpression();
        }

        return new SqlAst.UpdateStatement(table, setClauses, where);
    }

    private SqlAst.SetClause parseSetClause() {
        String column = expectIdentifier("Expected column name in SET clause");
        expect(EQ, "Expected = in SET clause");
        SqlAst.Expression value = parseExpression();
        return new SqlAst.SetClause(column, value);
    }

    // ═══════════════════════════════════════════════════════════════════
    // DELETE
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.DeleteStatement parseDelete() {
        expect(DELETE, "Expected DELETE");
        expect(FROM, "Expected FROM");
        String table = expectIdentifier("Expected table name");

        SqlAst.Expression where = null;
        if (check(WHERE)) {
            advance();
            where = parseExpression();
        }

        return new SqlAst.DeleteStatement(table, where);
    }

    // ═══════════════════════════════════════════════════════════════════
    // CREATE TABLE
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.CreateTableStatement parseCreateTable() {
        expect(CREATE, "Expected CREATE");
        expect(TABLE, "Expected TABLE");
        String table = expectIdentifier("Expected table name");

        expect(LPAREN, "Expected ( after table name");

        List<SqlAst.ColumnDefinition> columns = new ArrayList<>();
        List<SqlAst.TableConstraint> constraints = new ArrayList<>();

        // Parse column definitions and table constraints
        parseTableElement(columns, constraints);
        while (check(COMMA)) {
            advance();
            parseTableElement(columns, constraints);
        }

        expect(RPAREN, "Expected )");

        return new SqlAst.CreateTableStatement(table, columns, constraints);
    }

    /**
     * Parses a single table element — either a column definition or a table-level constraint.
     */
    private void parseTableElement(List<SqlAst.ColumnDefinition> columns,
                                    List<SqlAst.TableConstraint> constraints) {
        // Table-level constraints: PRIMARY KEY, UNIQUE, FOREIGN KEY, or CONSTRAINT name ...
        if (check(PRIMARY) || check(UNIQUE) || check(FOREIGN) || check(CONSTRAINT)) {
            constraints.add(parseTableConstraint());
        } else {
            columns.add(parseColumnDefinition());
        }
    }

    /**
     * Parses a column definition: columnName dataType [(length[,scale])] [NOT NULL] [DEFAULT value]
     */
    private SqlAst.ColumnDefinition parseColumnDefinition() {
        String name = expectIdentifier("Expected column name");
        String dataType = parseDataType();

        // Parse optional type parameters: (length) or (precision, scale)
        Integer length = null;
        Integer precision = null;
        Integer scale = null;
        if (check(LPAREN)) {
            advance();
            int firstVal = parseIntegerLiteral();
            if (check(COMMA)) {
                advance();
                int secondVal = parseIntegerLiteral();
                precision = firstVal;
                scale = secondVal;
            } else {
                length = firstVal;
            }
            expect(RPAREN, "Expected )");
        }

        // Parse NOT NULL
        boolean nullable = true;
        if (check(NOT)) {
            advance();
            expect(NULL, "Expected NULL after NOT");
            nullable = false;
        }

        // Parse DEFAULT value
        String defaultValue = null;
        if (check(DEFAULT)) {
            advance();
            if (check(STRING_LITERAL)) {
                defaultValue = advance().value();
            } else if (check(MINUS) || check(PLUS)) {
                // Signed numeric default (e.g. DEFAULT -5): the lexer emits the sign as a separate
                // operator token, so recombine it with the following numeric literal here.
                String sign = advance().value();
                if (!check(NUMBER_LITERAL)) throw error("Expected number after '" + sign + "' in DEFAULT");
                String num = advance().value();
                defaultValue = "-".equals(sign) ? "-" + num : num;
            } else if (check(NUMBER_LITERAL)) {
                defaultValue = advance().value();
            } else if (check(NULL)) {
                advance();
                defaultValue = null;
            } else if (check(TRUE)) {
                advance();
                defaultValue = "true";
            } else if (check(FALSE)) {
                advance();
                defaultValue = "false";
            } else {
                throw error("Expected default value");
            }
        }

        return new SqlAst.ColumnDefinition(name, dataType, length, precision, scale, nullable, defaultValue);
    }

    /**
     * Parses a SQL data type keyword: VARCHAR, INTEGER, DECIMAL, BOOLEAN, DATE, TIMESTAMP, TEXT, etc.
     */
    private String parseDataType() {
        SqlTokenType t = peek().type();
        return switch (t) {
            case VARCHAR, INT, INTEGER, BIGINT, SMALLINT,
                 FLOAT, DOUBLE, DECIMAL, NUMERIC,
                 BOOLEAN, DATE, TIMESTAMP, DATETIME,
                 TEXT, CLOB, BLOB -> advance().value().toUpperCase(java.util.Locale.ROOT);
            case IDENTIFIER -> advance().value().toUpperCase(java.util.Locale.ROOT);
            default -> throw error("Expected data type, got " + t);
        };
    }

    /**
     * Parses a table-level constraint:
     * PRIMARY KEY (col1, col2)
     * UNIQUE (col)
     * FOREIGN KEY (col) REFERENCES refTable(refCol)
     * CONSTRAINT name { PRIMARY KEY | UNIQUE | FOREIGN KEY } (cols) ...
     */
    private SqlAst.TableConstraint parseTableConstraint() {
        String constraintName = null;
        if (check(CONSTRAINT)) {
            advance();
            constraintName = expectIdentifier("Expected constraint name");
        }

        if (check(PRIMARY)) {
            advance();
            expect(KEY, "Expected KEY after PRIMARY");
            List<String> cols = parseColumnNameList();
            return new SqlAst.TableConstraint(SqlAst.ConstraintType.PRIMARY_KEY, constraintName, cols, null, null);
        }

        if (check(UNIQUE)) {
            advance();
            List<String> cols = parseColumnNameList();
            return new SqlAst.TableConstraint(SqlAst.ConstraintType.UNIQUE, constraintName, cols, null, null);
        }

        if (check(FOREIGN)) {
            advance();
            expect(KEY, "Expected KEY after FOREIGN");
            List<String> cols = parseColumnNameList();
            expect(REFERENCES, "Expected REFERENCES");
            String refTable = expectIdentifier("Expected reference table name");
            List<String> refCols = parseColumnNameList();
            return new SqlAst.TableConstraint(SqlAst.ConstraintType.FOREIGN_KEY, constraintName, cols, refTable, refCols);
        }

        throw error("Expected PRIMARY, UNIQUE, or FOREIGN after CONSTRAINT");
    }

    /**
     * Parses a parenthesized comma-separated list of column names: (col1, col2, ...)
     */
    private List<String> parseColumnNameList() {
        return parseInsertColumnList();
    }

    // ═══════════════════════════════════════════════════════════════════
    // ALTER TABLE
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.AlterTableStatement parseAlterTable() {
        expect(ALTER, "Expected ALTER");
        expect(TABLE, "Expected TABLE");
        String table = expectIdentifier("Expected table name");

        List<SqlAst.AlterAction> actions = new ArrayList<>();
        actions.add(parseAlterAction());
        // Support multiple actions separated by comma (some dialects allow this)
        while (check(COMMA)) {
            advance();
            actions.add(parseAlterAction());
        }

        return new SqlAst.AlterTableStatement(table, actions);
    }

    private SqlAst.AlterAction parseAlterAction() {
        if (check(ADD)) {
            advance();
            // Optional COLUMN keyword
            if (check(COLUMN)) advance();
            return new SqlAst.AddColumn(parseColumnDefinition());
        }

        if (check(DROP)) {
            advance();
            // Optional COLUMN keyword
            if (check(COLUMN)) advance();
            String colName = expectIdentifier("Expected column name");
            return new SqlAst.DropColumn(colName);
        }

        if (check(MODIFY)) {
            advance();
            // Optional COLUMN keyword
            if (check(COLUMN)) advance();
            return new SqlAst.ModifyColumn(parseColumnDefinition());
        }

        if (check(RENAME)) {
            advance();
            expect(COLUMN, "Expected COLUMN after RENAME");
            String oldName = expectIdentifier("Expected old column name");
            // Expect TO keyword — it's not a registered keyword, so it's an IDENTIFIER
            SqlToken toToken = peek();
            if (toToken.type() == IDENTIFIER && "TO".equalsIgnoreCase(toToken.value())) {
                advance();
            } else {
                throw error("Expected TO after old column name");
            }
            String newName = expectIdentifier("Expected new column name");
            return new SqlAst.RenameColumn(oldName, newName);
        }

        throw error("Expected ADD, DROP, MODIFY, or RENAME in ALTER TABLE");
    }

    // ═══════════════════════════════════════════════════════════════════
    // DROP TABLE
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.DropTableStatement parseDropTable() {
        expect(DROP, "Expected DROP");
        expect(TABLE, "Expected TABLE");

        boolean ifExists = false;
        if (check(IF)) {
            advance();
            // Expect EXISTS — not a keyword in some contexts, check as identifier
            SqlToken tok = peek();
            if (tok.type() == EXISTS) {
                advance();
                ifExists = true;
            } else if (tok.type() == IDENTIFIER && "EXISTS".equalsIgnoreCase(tok.value())) {
                advance();
                ifExists = true;
            } else {
                throw error("Expected EXISTS after IF");
            }
        }

        String table = expectIdentifier("Expected table name");
        return new SqlAst.DropTableStatement(table, ifExists);
    }

    // ═══════════════════════════════════════════════════════════════════
    // CALL
    // ═══════════════════════════════════════════════════════════════════

    private SqlAst.CallStatement parseCall() {
        expect(CALL, "Expected CALL");
        String procedureName = expectIdentifier("Expected procedure name");

        List<SqlAst.Expression> arguments = new ArrayList<>();
        if (check(LPAREN)) {
            advance();
            if (!check(RPAREN)) {
                arguments = parseExpressionList();
            }
            expect(RPAREN, "Expected )");
        }

        return new SqlAst.CallStatement(procedureName, arguments);
    }

    // ═══════════════════════════════════════════════════════════════════
    // MERGE INTO
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Parses MERGE INTO statement. Supports two syntax forms:
     * <pre>
     * -- Form 1: MERGE INTO with KEY clause
     * MERGE INTO table (col1, col2) KEY (keyCol) VALUES (v1, v2)[, ...]
     *
     * -- Form 2: MERGE INTO with USING/ON/WHEN (simplified standard SQL MERGE)
     * MERGE INTO table USING (VALUES (v1, v2)) AS src (c1, c2)
     *     ON keyField
     *     WHEN MATCHED THEN UPDATE SET col1 = val1
     *     WHEN NOT MATCHED THEN INSERT (col1, col2) VALUES (val1, val2)
     * </pre>
     * Both forms produce a {@link SqlAst.MergeStatement} that maps to Salesforce upsert.
     */
    private SqlAst.MergeStatement parseMerge() {
        expect(MERGE, "Expected MERGE");
        expect(INTO, "Expected INTO after MERGE");
        String table = expectIdentifier("Expected table name");

        // Form 2: MERGE INTO table USING ...
        if (check(USING)) {
            return parseMergeUsing(table);
        }

        // Form 1: MERGE INTO table (columns) KEY (keyCol) VALUES (...)
        List<String> columns = parseInsertColumnList();

        // Expect KEY (keyField)
        expect(KEY, "Expected KEY after column list");
        expect(LPAREN, "Expected ( after KEY");
        String keyField = expectIdentifier("Expected key field name");
        expect(RPAREN, "Expected ) after key field");

        // Expect VALUES
        List<List<SqlAst.Expression>> valueRows = parseValueRows();

        return new SqlAst.MergeStatement(table, columns, valueRows, keyField);
    }

    /**
     * Parses the simplified standard SQL MERGE ... USING ... ON ... WHEN ... syntax.
     * Extracts columns, values, and key field, then produces a MergeStatement.
     */
    private SqlAst.MergeStatement parseMergeUsing(String table) {
        expect(USING, "Expected USING");
        expect(LPAREN, "Expected ( after USING");
        expect(VALUES, "Expected VALUES after USING (");

        // Parse the source values: (val1, val2)
        List<List<SqlAst.Expression>> sourceRows = new ArrayList<>();
        sourceRows.add(parseValueTuple());
        while (check(COMMA)) {
            advance();
            sourceRows.add(parseValueTuple());
        }

        expect(RPAREN, "Expected ) after source values");

        // Optional AS alias (srcAlias)
        if (check(AS)) advance();
        // Skip source alias if present
        if (check(IDENTIFIER)) advance();

        // Optional source column aliases: (c1, c2)
        List<String> sourceColumnAliases = new ArrayList<>();
        if (check(LPAREN)) {
            advance();
            sourceColumnAliases.add(expectIdentifier("Expected source column alias"));
            while (check(COMMA)) {
                advance();
                sourceColumnAliases.add(expectIdentifier("Expected source column alias"));
            }
            expect(RPAREN, "Expected )");
        }

        // Expect ON keyField
        expect(ON, "Expected ON");
        String keyField = expectIdentifier("Expected key field name");

        // Parse WHEN MATCHED / WHEN NOT MATCHED clauses to extract columns
        List<String> columns = new ArrayList<>();
        List<List<SqlAst.Expression>> valueRows = new ArrayList<>();

        while (check(WHEN)) {
            advance();
            boolean notMatched = false;
            if (check(NOT)) {
                advance();
                notMatched = true;
            }
            expect(MATCHED, "Expected MATCHED");
            expect(THEN, "Expected THEN");

            if (notMatched) {
                // WHEN NOT MATCHED THEN INSERT (cols) VALUES (vals)
                expect(INSERT, "Expected INSERT");
                columns = parseInsertColumnList();
                expect(VALUES, "Expected VALUES");
                valueRows = new ArrayList<>();
                valueRows.add(parseValueTuple());
                while (check(COMMA)) {
                    advance();
                    valueRows.add(parseValueTuple());
                }
            } else {
                // WHEN MATCHED THEN UPDATE SET col = val, ...
                expect(UPDATE, "Expected UPDATE");
                expect(SET, "Expected SET");
                // Skip SET clauses — in Salesforce upsert, the same fields are used
                // We just need to consume tokens until next WHEN or end
                while (!check(WHEN) && !check(EOF) && !check(SEMICOLON)) {
                    advance();
                }
            }
        }

        // If no INSERT clause found, derive columns from source aliases
        if (columns.isEmpty() && !sourceColumnAliases.isEmpty()) {
            columns = sourceColumnAliases;
            valueRows = sourceRows;
        }
        // If still empty, try to use source rows directly
        if (valueRows.isEmpty()) {
            valueRows = sourceRows;
        }

        return new SqlAst.MergeStatement(table, columns, valueRows, keyField);
    }

    // ═══════════════════════════════════════════════════════════════════
    // UPSERT INTO
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Parses UPSERT INTO statement (Salesforce-friendly shorthand):
     * <pre>
     * UPSERT INTO table (col1, col2) VALUES (v1, v2)[, ...] ON keyField
     * </pre>
     * Maps directly to Salesforce's upsert REST endpoint.
     */
    private SqlAst.MergeStatement parseUpsert() {
        expect(UPSERT, "Expected UPSERT");
        expect(INTO, "Expected INTO after UPSERT");
        String table = expectIdentifier("Expected table name");

        List<String> columns = parseInsertColumnList();

        // Parse VALUES rows
        List<List<SqlAst.Expression>> valueRows = parseValueRows();

        // Expect ON keyField
        expect(ON, "Expected ON after VALUES");
        String keyField = expectIdentifier("Expected key field name");

        return new SqlAst.MergeStatement(table, columns, valueRows, keyField);
    }

    /**
     * Parses a parenthesized list of column names: (col1, col2, ...)
     * Used by INSERT, MERGE, and UPSERT.
     */
    private List<String> parseInsertColumnList() {
        expect(LPAREN, "Expected ( for column list");
        List<String> columns = new ArrayList<>();
        columns.add(expectIdentifier("Expected column name"));
        while (check(COMMA)) {
            advance();
            columns.add(expectIdentifier("Expected column name"));
        }
        expect(RPAREN, "Expected )");
        return columns;
    }

    /**
     * Parses a single value tuple: (val1, val2, ...)
     */
    private List<SqlAst.Expression> parseValueTuple() {
        expect(LPAREN, "Expected ( for value tuple");
        List<SqlAst.Expression> values = parseExpressionList();
        expect(RPAREN, "Expected )");
        return values;
    }

    /**
     * Parses VALUES (v1, v2)[, (v3, v4)] — one or more value rows.
     */
    private List<List<SqlAst.Expression>> parseValueRows() {
        expect(VALUES, "Expected VALUES");
        List<List<SqlAst.Expression>> rows = new ArrayList<>();
        rows.add(parseValueTuple());
        while (check(COMMA) && peekIsValueTuple()) {
            advance();
            rows.add(parseValueTuple());
        }
        return rows;
    }

    /**
     * Checks if the next tokens after COMMA look like a value tuple: (, not a column name.
     */
    private boolean peekIsValueTuple() {
        SqlToken next = peek(1);
        return next != null && next.type() == LPAREN;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Expression parsing (precedence climbing)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Top-level expression parser. Starts the precedence chain with OR.
     */
    public SqlAst.Expression parseExpression() {
        enterExpression();
        try {
            return parseOr();
        } finally {
            leaveExpression();
        }
    }

    private SqlAst.Expression parseOr() {
        SqlAst.Expression left = parseAnd();
        while (check(OR)) {
            advance();
            SqlAst.Expression right = parseAnd();
            left = new SqlAst.BinaryExpr(left, "OR", right);
        }
        return left;
    }

    private SqlAst.Expression parseAnd() {
        SqlAst.Expression left = parseNot();
        while (check(AND)) {
            advance();
            SqlAst.Expression right = parseNot();
            left = new SqlAst.BinaryExpr(left, "AND", right);
        }
        return left;
    }

    private SqlAst.Expression parseNot() {
        enterExpression();
        try {
            return parseNotInner();
        } finally {
            leaveExpression();
        }
    }

    private SqlAst.Expression parseNotInner() {
        if (check(NOT)) {
            advance();
            // NOT EXISTS (subquery)
            if (check(EXISTS)) {
                advance();
                expect(LPAREN, "Expected ( after EXISTS");
                SqlAst.Statement subquery = parseSelectOrUnion();
                expect(RPAREN, "Expected )");
                return new SqlAst.ExistsExpr(subquery, true);
            }
            SqlAst.Expression operand = parseNot(); // recursive for NOT NOT ...
            return new SqlAst.UnaryExpr("NOT", operand);
        }
        // EXISTS (subquery) without NOT
        if (check(EXISTS)) {
            advance();
            expect(LPAREN, "Expected ( after EXISTS");
            SqlAst.Statement subquery = parseSelectOrUnion();
            expect(RPAREN, "Expected )");
            return new SqlAst.ExistsExpr(subquery, false);
        }
        return parseComparison();
    }

    private SqlAst.Expression parseComparison() {
        SqlAst.Expression left = parseAddition();

        // IS [NOT] NULL
        if (check(IS)) {
            advance();
            boolean not = false;
            if (check(NOT)) {
                advance();
                not = true;
            }
            expect(NULL, "Expected NULL after IS [NOT]");
            return new SqlAst.IsNullExpr(left, not);
        }

        // Handle [NOT] BETWEEN / IN / LIKE
        boolean not = false;
        if (check(NOT)) {
            // Peek ahead: NOT BETWEEN, NOT IN, NOT LIKE
            SqlToken next = peek(1);
            if (next != null && (next.type() == BETWEEN || next.type() == IN || next.type() == LIKE)) {
                advance();
                not = true;
            }
        }

        // BETWEEN low AND high
        if (check(BETWEEN)) {
            advance();
            SqlAst.Expression low = parseAddition();
            expect(AND, "Expected AND in BETWEEN expression");
            SqlAst.Expression high = parseAddition();
            return new SqlAst.BetweenExpr(left, low, high, not);
        }

        // IN (values | subquery)
        if (check(IN)) {
            advance();
            expect(LPAREN, "Expected ( after IN");

            if (check(SELECT)) {
                SqlAst.Statement subquery = parseSelectOrUnion();
                expect(RPAREN, "Expected )");
                return new SqlAst.InSubquery(left, subquery, not);
            } else {
                List<SqlAst.Expression> values = parseExpressionList();
                expect(RPAREN, "Expected )");
                return new SqlAst.InExpr(left, values, not);
            }
        }

        // LIKE pattern
        if (check(LIKE)) {
            advance();
            SqlAst.Expression pattern = parseAddition();
            return new SqlAst.LikeExpr(left, pattern, not);
        }

        // Comparison operators: =, <>, !=, <, >, <=, >=
        if (isComparisonOp()) {
            String op = advance().value();
            SqlAst.Expression right = parseAddition();
            return new SqlAst.BinaryExpr(left, op, right);
        }

        return left;
    }

    private boolean isComparisonOp() {
        SqlTokenType t = peek().type();
        return t == EQ || t == NEQ || t == LT || t == GT || t == LTE || t == GTE;
    }

    private SqlAst.Expression parseAddition() {
        SqlAst.Expression left = parseMultiplication();
        while (check(PLUS) || check(MINUS) || check(CONCAT)) {
            String op = advance().value();
            SqlAst.Expression right = parseMultiplication();
            left = new SqlAst.BinaryExpr(left, op, right);
        }
        return left;
    }

    private SqlAst.Expression parseMultiplication() {
        SqlAst.Expression left = parseUnary();
        while (check(STAR) || check(SLASH)) {
            String op = advance().value();
            SqlAst.Expression right = parseUnary();
            left = new SqlAst.BinaryExpr(left, op, right);
        }
        return left;
    }

    private SqlAst.Expression parseUnary() {
        enterExpression();
        try {
            return parseUnaryInner();
        } finally {
            leaveExpression();
        }
    }

    private SqlAst.Expression parseUnaryInner() {
        if (check(MINUS)) {
            advance();
            // Recurse so unary minus composes (e.g. "- -x") and binds tighter than * and /.
            return new SqlAst.UnaryExpr("-", parseUnary());
        }
        if (check(PLUS)) {
            advance();
            return parseUnary(); // unary plus is transparent
        }
        return parsePrimary();
    }

    private SqlAst.Expression parsePrimary() {
        enterExpression();
        try {
            return parsePrimaryInner();
        } finally {
            leaveExpression();
        }
    }

    private SqlAst.Expression parsePrimaryInner() {
        // String literal
        if (check(STRING_LITERAL)) {
            SqlToken token = advance();
            return new SqlAst.Literal(token.value(), SqlAst.LiteralType.STRING);
        }

        // Number literal
        if (check(NUMBER_LITERAL)) {
            SqlToken token = advance();
            return new SqlAst.Literal(parseNumber(token.value()), SqlAst.LiteralType.NUMBER);
        }

        // Boolean literals
        if (check(TRUE)) {
            advance();
            return new SqlAst.Literal(true, SqlAst.LiteralType.BOOLEAN);
        }
        if (check(FALSE)) {
            advance();
            return new SqlAst.Literal(false, SqlAst.LiteralType.BOOLEAN);
        }

        // NULL literal
        if (check(NULL)) {
            advance();
            return new SqlAst.Literal(null, SqlAst.LiteralType.NULL);
        }

        // Parameter marker ?
        if (check(PARAMETER)) {
            advance();
            parameterIndex++;
            return new SqlAst.Parameter(parameterIndex);
        }

        // CASE expression
        if (check(CASE)) {
            return parseCaseExpression();
        }

        // CAST expression
        if (check(CAST)) {
            return parseCastExpression();
        }

        // Aggregate functions: COUNT, SUM, AVG, MIN, MAX
        if (isAggregateFunction()) {
            return parseFunctionCall();
        }

        // Parenthesized expression or subquery
        if (check(LPAREN)) {
            advance();
            if (check(SELECT)) {
                // parseSelectOrUnion so (SELECT ... UNION SELECT ...) is accepted as a subquery (M47).
                SqlAst.Statement subquery = parseSelectOrUnion();
                expect(RPAREN, "Expected )");
                return new SqlAst.SubqueryExpr(subquery);
            }
            SqlAst.Expression inner = parseExpression();
            expect(RPAREN, "Expected )");
            return new SqlAst.ParenExpr(inner);
        }

        // Identifier — could be column, table.column, or function call
        if (check(IDENTIFIER)) {
            SqlToken id = advance();

            // Function call: identifier(args)
            if (check(LPAREN)) {
                return parseFunctionCallWithName(id.value());
            }

            // table.column or table.*
            if (check(DOT)) {
                advance();
                if (check(STAR)) {
                    advance();
                    // This shouldn't appear in expression context normally,
                    // but handle gracefully
                    return new SqlAst.ColumnRef(id.value(), "*");
                }
                String column = expectIdentifier("Expected column name after dot");
                return new SqlAst.ColumnRef(id.value(), column);
            }

            // Simple column reference
            return new SqlAst.ColumnRef(null, id.value());
        }

        // STAR in expression context (e.g., COUNT(*))
        if (check(STAR)) {
            advance();
            return new SqlAst.ColumnRef(null, "*");
        }

        // Keyword used as a column/field name. Salesforce objects/fields routinely collide
        // with SQL keywords (e.g. Date on Task, Order/Group/Case objects, Type, Status), so
        // accept the same keyword set that expectIdentifier treats as an identifier when it
        // appears in expression/operand position.
        if (isAllowedAsIdentifier(peek().type())) {
            SqlToken id = advance();

            // Function call: keyword(args)
            if (check(LPAREN)) {
                return parseFunctionCallWithName(id.value());
            }

            // table.column or table.*
            if (check(DOT)) {
                advance();
                if (check(STAR)) {
                    advance();
                    return new SqlAst.ColumnRef(id.value(), "*");
                }
                String column = expectIdentifier("Expected column name after dot");
                return new SqlAst.ColumnRef(id.value(), column);
            }

            // Simple column reference
            return new SqlAst.ColumnRef(null, id.value());
        }

        throw error("Expected expression, got " + peek().type() + " '" + peek().value() + "'");
    }

    // ─── Function calls ──────────────────────────────────────────────

    private boolean isAggregateFunction() {
        SqlTokenType t = peek().type();
        return (t == COUNT || t == SUM || t == AVG || t == MIN || t == MAX)
                && peek(1) != null && peek(1).type() == LPAREN;
    }

    private SqlAst.FunctionCall parseFunctionCall() {
        // Pass the raw token text through; parseFunctionCallWithName normalises the case
        // once (with Locale.ROOT) so there is no redundant double-uppercase here.
        String name = advance().value();
        return parseFunctionCallWithName(name);
    }

    private SqlAst.FunctionCall parseFunctionCallWithName(String name) {
        expect(LPAREN, "Expected ( after function name");

        boolean distinct = false;
        List<SqlAst.Expression> args = new ArrayList<>();

        if (!check(RPAREN)) {
            // Check for DISTINCT
            if (check(DISTINCT)) {
                advance();
                distinct = true;
            }

            // Check for COUNT(*)
            if (check(STAR)) {
                advance();
                args.add(new SqlAst.ColumnRef(null, "*"));
            } else {
                args = parseExpressionList();
            }
        }

        expect(RPAREN, "Expected )");
        // Locale.ROOT so function names normalise consistently even on Turkish/Azeri JVMs,
        // where a default-locale toUpperCase() maps 'i' to a dotted 'İ' (e.g. 'min' -> 'MİN').
        return new SqlAst.FunctionCall(name.toUpperCase(java.util.Locale.ROOT), args, distinct);
    }

    // ─── CASE expression ─────────────────────────────────────────────

    private SqlAst.CaseExpr parseCaseExpression() {
        expect(CASE, "Expected CASE");

        SqlAst.Expression operand = null;
        // Check for simple CASE (CASE expr WHEN ...)
        if (!check(WHEN)) {
            operand = parseExpression();
        }

        List<SqlAst.WhenClause> whens = new ArrayList<>();
        while (check(WHEN)) {
            advance();
            SqlAst.Expression condition = parseExpression();
            expect(THEN, "Expected THEN");
            SqlAst.Expression result = parseExpression();
            whens.add(new SqlAst.WhenClause(condition, result));
        }

        SqlAst.Expression elseExpr = null;
        if (check(ELSE)) {
            advance();
            elseExpr = parseExpression();
        }

        expect(END, "Expected END");
        return new SqlAst.CaseExpr(operand, whens, elseExpr);
    }

    // ─── CAST expression ─────────────────────────────────────────────

    private SqlAst.CastExpr parseCastExpression() {
        expect(CAST, "Expected CAST");
        expect(LPAREN, "Expected (");
        SqlAst.Expression expr = parseExpression();
        expect(AS, "Expected AS");
        String targetType = expectIdentifier("Expected target type name");
        // Handle types with size like VARCHAR(255) or DECIMAL(10,2). Use checked reads so a
        // truncated or malformed type (e.g. "CAST(a AS VARCHAR(" or "VARCHAR(foo)") raises a
        // catchable SqlParseException rather than an IndexOutOfBoundsException that escapes
        // the JDBC layer.
        if (check(LPAREN)) {
            advance();
            if (!check(NUMBER_LITERAL)) {
                throw error("Expected numeric length in type parameter, got "
                        + peek().type() + " '" + peek().value() + "'");
            }
            targetType += "(" + advance().value();
            if (check(COMMA)) {
                advance();
                if (!check(NUMBER_LITERAL)) {
                    throw error("Expected numeric scale in type parameter, got "
                            + peek().type() + " '" + peek().value() + "'");
                }
                targetType += "," + advance().value();
            }
            expect(RPAREN, "Expected )");
            targetType += ")";
        }
        expect(RPAREN, "Expected )");
        return new SqlAst.CastExpr(expr, targetType);
    }

    // ─── Expression list ─────────────────────────────────────────────

    private List<SqlAst.Expression> parseExpressionList() {
        List<SqlAst.Expression> exprs = new ArrayList<>();
        exprs.add(parseExpression());
        while (check(COMMA)) {
            advance();
            exprs.add(parseExpression());
        }
        return exprs;
    }

    // ─── Helper: integer literal ─────────────────────────────────────

    private int parseIntegerLiteral() {
        if (check(NUMBER_LITERAL)) {
            String val = advance().value();
            try {
                return Integer.parseInt(val);
            } catch (NumberFormatException e) {
                throw error("Expected integer, got " + val);
            }
        }
        throw error("Expected integer literal");
    }

    // ─── Helper: parse number ────────────────────────────────────────

    private Number parseNumber(String s) {
        try {
            if (s.contains(".") || s.contains("e") || s.contains("E")) {
                // Salesforce numeric/currency fields support up to 18 significant digits,
                // which exceeds double's ~15-17. Parse with BigDecimal so high-precision
                // literals (e.g. 92233720368547758.08) are preserved exactly instead of being
                // silently corrupted by Double.parseDouble. Keep the historical Double
                // representation when it round-trips exactly, so ordinary short decimals
                // (42.5, 0.1) retain their previous type and rendering.
                java.math.BigDecimal bd = new java.math.BigDecimal(s);
                double d = bd.doubleValue();
                if (!Double.isInfinite(d)
                        && new java.math.BigDecimal(Double.toString(d)).compareTo(bd) == 0) {
                    return d;
                }
                return bd;
            }
            long lv = Long.parseLong(s);
            if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                return (int) lv;
            }
            return lv;
        } catch (NumberFormatException e) {
            throw error("Invalid number: " + s);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Token navigation helpers
    // ═══════════════════════════════════════════════════════════════════

    private SqlToken peek() {
        return tokens.get(pos);
    }

    private SqlToken peek(int offset) {
        int idx = pos + offset;
        if (idx >= 0 && idx < tokens.size()) {
            return tokens.get(idx);
        }
        return null;
    }

    private boolean check(SqlTokenType type) {
        return peek().type() == type;
    }

    private SqlToken advance() {
        SqlToken token = tokens.get(pos);
        pos++;
        return token;
    }

    private void expect(SqlTokenType type, String message) {
        if (!check(type)) {
            throw error(message + ", got " + peek().type() + " '" + peek().value() + "'");
        }
        advance();
    }

    private String expectIdentifier(String message) {
        // Accept IDENTIFIER and also keywords that might be used as identifiers
        // (e.g., table named "Order", column named "Name", etc.)
        if (check(IDENTIFIER)) {
            return advance().value();
        }
        // Allow certain keywords as identifiers (common in Salesforce)
        if (isAllowedAsIdentifier(peek().type())) {
            return advance().value();
        }
        throw error(message + ", got " + peek().type() + " '" + peek().value() + "'");
    }

    /**
     * Keywords that can also be used as identifiers.
     * Salesforce objects/fields often collide with SQL keywords (e.g., "Order", "Name", "Type").
     */
    private boolean isAllowedAsIdentifier(SqlTokenType type) {
        return switch (type) {
            case COUNT, SUM, AVG, MIN, MAX,  // aggregate names as identifiers
                 FIRST, LAST,                // NULLS FIRST/LAST but also field names
                 ASC, DESC,                  // occasionally used as identifiers
                 SET, ON, AS, BY, ALL,       // common Salesforce field/object names
                 TABLE, COLUMN, KEY, INDEX,  // DDL keywords that may be field names
                 ADD, MODIFY, RENAME,        // DDL action keywords as field names
                 DEFAULT, CASCADE, RESTRICT, // constraint keywords as field names
                 VARCHAR, INT, INTEGER,      // SQL type keywords as identifiers/CAST targets
                 BIGINT, SMALLINT,           // integer type keywords
                 FLOAT, DOUBLE, DECIMAL,     // floating-point type keywords
                 NUMERIC, BOOLEAN,           // numeric/boolean type keywords
                 DATE, TIMESTAMP, DATETIME,  // date/time type keywords
                 TEXT, CLOB, BLOB,           // text/binary type keywords
                 CALL, PROCEDURE,            // callable keywords as field names
                 ORDER, GROUP, CASE,         // standard Salesforce objects: Order, Group, Case
                 MERGE, UPSERT, MATCHED, USING // MERGE/UPSERT keywords as field names
                 -> true;
            default -> false;
        };
    }

    private SqlParseException error(String message) {
        SqlToken current = pos < tokens.size() ? tokens.get(pos) : tokens.get(tokens.size() - 1);
        return new SqlParseException(message + " at position " + current.position());
    }
}
