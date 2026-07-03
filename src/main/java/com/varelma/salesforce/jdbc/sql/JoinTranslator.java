package com.varelma.salesforce.jdbc.sql;

import com.varelma.salesforce.jdbc.JsonUtil;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * Translates simple 2-table SQL JOINs to SOQL child-to-parent relationship queries
 * using dot notation, avoiding expensive client-side joins.
 * <p>
 * Supported patterns:
 * <ul>
 *   <li>INNER JOIN with {@code child.FKField = parent.Id}</li>
 *   <li>LEFT JOIN with {@code child.FKField = parent.Id}</li>
 * </ul>
 * <p>
 * Example translation:
 * <pre>
 * -- SQL:
 * SELECT a.Name, c.FirstName, c.LastName
 * FROM Account a JOIN Contact c ON c.AccountId = a.Id
 *
 * -- Generated SOQL (single query, Salesforce does the join):
 * SELECT Account.Name, FirstName, LastName FROM Contact
 * </pre>
 * <p>
 * Unsupported patterns (RIGHT, FULL, CROSS, multi-table, complex ON, GROUP BY with joins)
 * return {@code null} from {@link #analyze}, signalling the caller to fall back to
 * the client-side {@code QueryExecutor}.
 */
public class JoinTranslator {

    private JoinTranslator() {} // utility class

    // ═══════════════════════════════════════════════════════════════════
    // Resolver interface
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Resolves SOQL relationship names for reference fields.
     * Decoupled from SalesforceMetaData for testability.
     */
    @FunctionalInterface
    public interface RelationshipResolver {
        /**
         * Returns the SOQL relationship name for a reference field on the given object.
         * For example, resolve("Contact", "AccountId") should return "Account".
         *
         * @return relationship name, or null if the field is not a valid relationship
         */
        String resolve(String childObject, String fkFieldName) throws SQLException;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Analysis result
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Result of analyzing a JOIN for SOQL translation.
     *
     * @param childTable       the sObject with the foreign key (query root in SOQL)
     * @param childAlias       SQL alias for the child table
     * @param parentTable      the sObject referenced by the FK
     * @param parentAlias      SQL alias for the parent table
     * @param fkField          the reference field name on the child (e.g., "AccountId")
     * @param relationshipName the SOQL relationship name (e.g., "Account")
     * @param joinType         INNER or LEFT
     */
    public record JoinAnalysis(
            String childTable,
            String childAlias,
            String parentTable,
            String parentAlias,
            String fkField,
            String relationshipName,
            SqlAst.JoinType joinType
    ) {}

    // ═══════════════════════════════════════════════════════════════════
    // Analysis — determines if JOIN is translatable
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Analyses whether a SELECT with JOINs can be translated to a SOQL
     * child-to-parent relationship query.
     *
     * @return a {@link JoinAnalysis} if translatable, or {@code null} if the query
     *         must fall back to client-side execution
     */
    public static JoinAnalysis analyze(SqlAst.SelectStatement sel,
                                        RelationshipResolver resolver) throws SQLException {
        if (sel.from() == null) return null;

        // Criterion 1: exactly one join (2 tables)
        List<SqlAst.JoinClause> joins = sel.from().joins();
        if (joins.size() != 1) return null;

        SqlAst.JoinClause join = joins.get(0);

        // Criterion 2: INNER or LEFT only
        if (join.type() != SqlAst.JoinType.INNER && join.type() != SqlAst.JoinType.LEFT) {
            return null;
        }

        // Criterion 3: ON condition is a simple equality between two column refs
        if (!(join.on() instanceof SqlAst.BinaryExpr bin) || !"=".equals(bin.op())) {
            return null;
        }
        if (!(bin.left() instanceof SqlAst.ColumnRef leftCol)
                || !(bin.right() instanceof SqlAst.ColumnRef rightCol)) {
            return null;
        }

        // Criterion 7: no SOQL-incompatible expressions (CASE, CAST, ||, EXISTS, GROUP BY)
        if (sel.groupBy() != null && !sel.groupBy().isEmpty()) return null;
        if (containsUnsupportedExpr(sel)) return null;

        // DISTINCT has no SOQL relationship-query equivalent; the child-rooted query would return
        // duplicate rows. Fall back to the client-side QueryExecutor, which implements DISTINCT.
        if (sel.distinct()) return null;

        // HAVING is never emitted on this path (toSoql omits it), so accepting it would silently
        // drop the filter. It is also meaningless without GROUP BY, which is already rejected.
        if (sel.having() != null) return null;

        // Criterion 7b: every SELECT item must be a simple column or function reference.
        // buildSoqlColumnNames() and buildOutputColumnNames() must produce positionally
        // aligned lists; '*', table.*, and computed expressions would appear in one list
        // but not the other, corrupting the column→value mapping. Fall back to client-side.
        for (SqlAst.SelectItem item : sel.columns()) {
            if (!(item instanceof SqlAst.ExpressionItem ei)) return null; // AllColumns / TableAllColumns
            if (!(ei.expr() instanceof SqlAst.ColumnRef)
                    && !(ei.expr() instanceof SqlAst.FunctionCall)) {
                return null;
            }
        }

        // Build alias → table map
        SqlAst.TableRef primary = sel.from().primary();
        String primaryAlias = primary.alias() != null ? primary.alias() : primary.table();
        String joinAlias = join.table().alias() != null ? join.table().alias() : join.table().table();

        Map<String, String> aliasToTable = new LinkedHashMap<>();
        aliasToTable.put(primaryAlias, primary.table());
        aliasToTable.put(joinAlias, join.table().table());

        // Criterion 4 & 5: one side is alias.Id (parent), other is alias.fkField (child)
        String leftAlias = leftCol.table();
        String rightAlias = rightCol.table();
        String leftField = leftCol.column();
        String rightField = rightCol.column();

        String parentAlias, childAlias, fkField;

        if ("Id".equalsIgnoreCase(leftField) && leftAlias != null) {
            // left = parent.Id, right = child.fkField
            parentAlias = leftAlias;
            childAlias = rightAlias;
            fkField = rightField;
        } else if ("Id".equalsIgnoreCase(rightField) && rightAlias != null) {
            // right = parent.Id, left = child.fkField
            parentAlias = rightAlias;
            childAlias = leftAlias;
            fkField = leftField;
        } else {
            return null; // neither side is .Id
        }

        if (childAlias == null) return null;

        // A child-to-parent SOQL relationship query is rooted at the CHILD object, so it
        // returns one row per child. That matches a LEFT JOIN only when the child (FK
        // holder) is the driving/left table. For a parent-driven LEFT JOIN
        // (e.g. FROM Account a LEFT JOIN Contact c ON c.AccountId = a.Id) the child-rooted
        // query would silently drop parent rows that have no child, violating LEFT JOIN
        // semantics — so fall back to client-side execution, which pads correctly.
        if (join.type() == SqlAst.JoinType.LEFT && !childAlias.equalsIgnoreCase(primaryAlias)) {
            return null;
        }

        // Resolve actual table names
        String parentTable = aliasToTable.get(parentAlias);
        String childTable = aliasToTable.get(childAlias);
        if (parentTable == null || childTable == null) return null;

        // Criterion 6: resolver can find the relationship name
        String relationshipName = resolver.resolve(childTable, fkField);
        if (relationshipName == null) return null;

        return new JoinAnalysis(
                childTable, childAlias,
                parentTable, parentAlias,
                fkField, relationshipName,
                join.type());
    }

    // ═══════════════════════════════════════════════════════════════════
    // SOQL generation
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Generates a SOQL query from a translatable JOIN using child-to-parent dot notation.
     *
     * @param sel      the original SELECT statement (must have been validated by {@link #analyze})
     * @param analysis the analysis result from {@link #analyze}
     * @return the SOQL query string
     */
    public static String toSoql(SqlAst.SelectStatement sel, JoinAnalysis analysis) {
        StringBuilder sb = new StringBuilder("SELECT ");

        // Emit SELECT items with alias remapping
        emitSelectItems(sb, sel.columns(), analysis);

        // FROM child table
        sb.append(" FROM ").append(analysis.childTable());

        // WHERE. A child-rooted relationship query returns ALL child rows, including those whose
        // FK is null (parent object null). That matches LEFT JOIN, but an INNER JOIN must exclude
        // unmatched child rows, so AND-in 'fkField != null' for INNER joins.
        boolean innerFkFilter = analysis.joinType() == SqlAst.JoinType.INNER;
        if (sel.where() != null) {
            sb.append(" WHERE ");
            if (innerFkFilter) sb.append("(");
            emitExpression(sb, sel.where(), analysis);
            if (innerFkFilter) {
                sb.append(") AND ").append(analysis.fkField()).append(" != null");
            }
        } else if (innerFkFilter) {
            sb.append(" WHERE ").append(analysis.fkField()).append(" != null");
        }

        // ORDER BY
        if (sel.orderBy() != null && !sel.orderBy().isEmpty()) {
            sb.append(" ORDER BY ");
            for (int i = 0; i < sel.orderBy().size(); i++) {
                if (i > 0) sb.append(", ");
                SqlAst.OrderByItem item = sel.orderBy().get(i);
                emitExpression(sb, item.expr(), analysis);
                sb.append(item.ascending() ? " ASC" : " DESC");
                if (item.nullOrder() == SqlAst.NullOrder.FIRST) sb.append(" NULLS FIRST");
                else if (item.nullOrder() == SqlAst.NullOrder.LAST) sb.append(" NULLS LAST");
            }
        }

        // LIMIT
        if (sel.limit() != null) {
            sb.append(" LIMIT ").append(sel.limit());
        }

        // OFFSET
        if (sel.offset() != null) {
            sb.append(" OFFSET ").append(sel.offset());
        }

        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════════════
    // Output column names
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Builds output column names that match what the user's SQL expects.
     * Uses explicit aliases if provided, otherwise uses the SQL table-qualified name.
     */
    public static List<String> buildOutputColumnNames(
            List<SqlAst.SelectItem> items, JoinAnalysis analysis) {
        List<String> names = new ArrayList<>();
        int exprIdx = 0;
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.ExpressionItem ei) {
                if (ei.alias() != null) {
                    names.add(ei.alias());
                } else if (ei.expr() instanceof SqlAst.ColumnRef col) {
                    // Use the original SQL reference (e.g., "a.Name", "FirstName")
                    if (col.table() != null) {
                        names.add(col.table() + "." + col.column());
                    } else {
                        names.add(col.column());
                    }
                } else if (ei.expr() instanceof SqlAst.FunctionCall func) {
                    names.add(formatFunctionName(func));
                } else {
                    names.add("expr" + (exprIdx++));
                }
            } else if (item instanceof SqlAst.AllColumns) {
                names.add("*");
            } else if (item instanceof SqlAst.TableAllColumns tac) {
                names.add(tac.table() + ".*");
            }
        }
        return names;
    }

    /**
     * Returns the SOQL column names that will appear in the Salesforce response.
     * Used by the relationship-aware parser to know which columns to extract.
     * <p>
     * Parent columns → "RelationshipName.Field" (e.g., "Account.Name")
     * Child columns → "Field" (e.g., "FirstName")
     */
    public static List<String> buildSoqlColumnNames(
            List<SqlAst.SelectItem> items, JoinAnalysis analysis) {
        List<String> names = new ArrayList<>();
        int exprIdx = 0;
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.ExpressionItem ei
                    && ei.expr() instanceof SqlAst.ColumnRef col) {
                String remapped = remapColumn(col, analysis);
                names.add(remapped);
            } else if (item instanceof SqlAst.ExpressionItem ei
                    && ei.expr() instanceof SqlAst.FunctionCall) {
                // Salesforce returns unaliased aggregates keyed 'expr0'/'expr1'/... in select
                // order, NOT under the emitted expression text, so the response lookup key must
                // be the positional exprN name (the SQL-facing display name comes from
                // buildOutputColumnNames).
                names.add("expr" + (exprIdx++));
            }
        }
        return names;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Internal — SELECT item emission
    // ═══════════════════════════════════════════════════════════════════

    private static void emitSelectItems(StringBuilder sb,
                                         List<SqlAst.SelectItem> items,
                                         JoinAnalysis analysis) {
        boolean first = true;
        for (SqlAst.SelectItem item : items) {
            if (!first) sb.append(", ");
            first = false;

            if (item instanceof SqlAst.ExpressionItem ei) {
                emitExpression(sb, ei.expr(), analysis);
                // SOQL does not support column aliases — strip them
            } else if (item instanceof SqlAst.AllColumns) {
                sb.append("*");
            } else if (item instanceof SqlAst.TableAllColumns tac) {
                sb.append(tac.table()).append(".*");
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Internal — expression emission with alias remapping
    // ═══════════════════════════════════════════════════════════════════

    private static void emitExpression(StringBuilder sb,
                                        SqlAst.Expression expr,
                                        JoinAnalysis analysis) {
        if (expr instanceof SqlAst.ColumnRef col) {
            sb.append(remapColumn(col, analysis));
        } else if (expr instanceof SqlAst.Literal lit) {
            emitLiteral(sb, lit);
        } else if (expr instanceof SqlAst.Parameter) {
            sb.append("?");
        } else if (expr instanceof SqlAst.BinaryExpr bin) {
            emitExpression(sb, bin.left(), analysis);
            sb.append(" ").append(bin.op()).append(" ");
            emitExpression(sb, bin.right(), analysis);
        } else if (expr instanceof SqlAst.UnaryExpr un) {
            if ("NOT".equalsIgnoreCase(un.op())) {
                sb.append("NOT ");
            } else {
                sb.append(un.op());
            }
            emitExpression(sb, un.operand(), analysis);
        } else if (expr instanceof SqlAst.BetweenExpr bet) {
            if (bet.not()) sb.append("(");
            emitExpression(sb, bet.expr(), analysis);
            if (bet.not()) {
                sb.append(" < ");
                emitExpression(sb, bet.low(), analysis);
                sb.append(" OR ");
                emitExpression(sb, bet.expr(), analysis);
                sb.append(" > ");
                emitExpression(sb, bet.high(), analysis);
                sb.append(")");
            } else {
                sb.append(" >= ");
                emitExpression(sb, bet.low(), analysis);
                sb.append(" AND ");
                emitExpression(sb, bet.expr(), analysis);
                sb.append(" <= ");
                emitExpression(sb, bet.high(), analysis);
            }
        } else if (expr instanceof SqlAst.InExpr in) {
            emitExpression(sb, in.expr(), analysis);
            if (in.not()) sb.append(" NOT");
            sb.append(" IN (");
            for (int i = 0; i < in.values().size(); i++) {
                if (i > 0) sb.append(", ");
                emitExpression(sb, in.values().get(i), analysis);
            }
            sb.append(")");
        } else if (expr instanceof SqlAst.LikeExpr like) {
            // SOQL has no infix NOT LIKE (unlike NOT IN); the negation must wrap
            // the whole condition: (NOT field LIKE 'pattern').
            if (like.not()) sb.append("(NOT ");
            emitExpression(sb, like.expr(), analysis);
            sb.append(" LIKE ");
            emitLikePattern(sb, like.pattern(), analysis);
            if (like.not()) sb.append(")");
        } else if (expr instanceof SqlAst.IsNullExpr isNull) {
            emitExpression(sb, isNull.expr(), analysis);
            sb.append(isNull.not() ? " != null" : " = null");
        } else if (expr instanceof SqlAst.FunctionCall func) {
            if (isCountDistinct(func)) {
                // SOQL spells COUNT(DISTINCT field) as COUNT_DISTINCT(field).
                sb.append("COUNT_DISTINCT(");
                emitExpression(sb, func.args().get(0), analysis);
                sb.append(")");
                return;
            }
            sb.append(func.name()).append("(");
            // Non-count DISTINCT aggregates have no SOQL form; hasUnsupported() forces such
            // queries client-side, so DISTINCT is never emitted here.
            boolean isCountStar = "COUNT".equalsIgnoreCase(func.name())
                    && func.args().size() == 1
                    && func.args().get(0) instanceof SqlAst.ColumnRef cr
                    && "*".equals(cr.column());
            if (isCountStar) {
                sb.append("Id");
            } else {
                for (int i = 0; i < func.args().size(); i++) {
                    if (i > 0) sb.append(", ");
                    emitExpression(sb, func.args().get(i), analysis);
                }
            }
            sb.append(")");
        } else if (expr instanceof SqlAst.ParenExpr paren) {
            sb.append("(");
            emitExpression(sb, paren.inner(), analysis);
            sb.append(")");
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // Internal — column remapping
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Remaps a SQL column reference to SOQL:
     * <ul>
     *   <li>parentAlias.Field → relationshipName.Field</li>
     *   <li>childAlias.Field → Field</li>
     *   <li>unqualified Field → Field</li>
     * </ul>
     */
    static String remapColumn(SqlAst.ColumnRef col, JoinAnalysis analysis) {
        if (col.table() == null) {
            // Unqualified column — belongs to child table
            return col.column();
        }
        if (col.table().equalsIgnoreCase(analysis.parentAlias())) {
            // Parent alias → use relationship dot notation
            return analysis.relationshipName() + "." + col.column();
        }
        if (col.table().equalsIgnoreCase(analysis.childAlias())) {
            // Child alias → use direct field name
            return col.column();
        }
        // Unknown alias — return as-is
        return col.table() + "." + col.column();
    }

    // ═══════════════════════════════════════════════════════════════════
    // Internal — helpers
    // ═══════════════════════════════════════════════════════════════════

    private static void emitLiteral(StringBuilder sb, SqlAst.Literal lit) {
        switch (lit.type()) {
            case STRING -> sb.append(SoqlUtil.literal((String) lit.value()));
            case NUMBER -> sb.append(lit.value());
            case BOOLEAN -> sb.append(lit.value().toString().toUpperCase(java.util.Locale.ROOT));
            case NULL -> sb.append("null");
        }
    }

    /**
     * Emits a LIKE pattern. SOQL LIKE only applies to string fields and its pattern is always a
     * quoted string literal, so a date-shaped pattern must NOT be run through the date/dateTime
     * unquoting heuristic in {@link SoqlUtil#literal}. Non-literal patterns fall through to normal
     * emission.
     */
    private static void emitLikePattern(StringBuilder sb, SqlAst.Expression pattern,
                                        JoinAnalysis analysis) {
        if (pattern instanceof SqlAst.Literal lit && lit.type() == SqlAst.LiteralType.STRING) {
            sb.append(SoqlUtil.quote((String) lit.value()));
        } else {
            emitExpression(sb, pattern, analysis);
        }
    }

    /**
     * True if {@code func} is {@code COUNT(DISTINCT field)} — the only DISTINCT aggregate SOQL
     * can express (as {@code COUNT_DISTINCT(field)}).
     */
    private static boolean isCountDistinct(SqlAst.FunctionCall func) {
        return func.distinct()
                && "COUNT".equalsIgnoreCase(func.name())
                && func.args().size() == 1
                && func.args().get(0) instanceof SqlAst.ColumnRef cr
                && !"*".equals(cr.column());
    }

    private static String formatFunctionName(SqlAst.FunctionCall func) {
        StringBuilder sb = new StringBuilder(func.name()).append("(");
        if (func.distinct()) sb.append("DISTINCT ");
        for (int i = 0; i < func.args().size(); i++) {
            if (i > 0) sb.append(", ");
            SqlAst.Expression arg = func.args().get(i);
            if (arg instanceof SqlAst.ColumnRef col) {
                if (col.table() != null) sb.append(col.table()).append(".");
                sb.append(col.column());
            } else {
                sb.append("?");
            }
        }
        sb.append(")");
        return sb.toString();
    }

    /**
     * Checks if the SELECT statement contains expressions that SOQL cannot handle.
     */
    private static boolean containsUnsupportedExpr(SqlAst.SelectStatement sel) {
        for (SqlAst.SelectItem item : sel.columns()) {
            if (item instanceof SqlAst.ExpressionItem ei && hasUnsupported(ei.expr())) {
                return true;
            }
        }
        if (sel.where() != null && hasUnsupported(sel.where())) return true;
        if (sel.having() != null && hasUnsupported(sel.having())) return true;
        if (sel.orderBy() != null) {
            for (SqlAst.OrderByItem item : sel.orderBy()) {
                if (hasUnsupported(item.expr())) return true;
            }
        }
        return false;
    }

    // The only binary operators SOQL accepts in a WHERE/ORDER BY clause. Anything else
    // (arithmetic +, -, *, /, %, concat ||, ...) must force client-side execution rather
    // than emit invalid SOQL that Salesforce rejects.
    private static final java.util.Set<String> SOQL_BINARY_OPS = java.util.Set.of(
            "=", "!=", "<>", "<", ">", "<=", ">=", "AND", "OR");

    private static boolean hasUnsupported(SqlAst.Expression expr) {
        if (expr instanceof SqlAst.CaseExpr) return true;
        if (expr instanceof SqlAst.CastExpr) return true;
        if (expr instanceof SqlAst.ExistsExpr) return true;
        if (expr instanceof SqlAst.SubqueryExpr) return true;
        if (expr instanceof SqlAst.InSubquery) return true; // col IN (SELECT ...) — not SOQL-emittable here

        if (expr instanceof SqlAst.BinaryExpr bin) {
            if (!SOQL_BINARY_OPS.contains(bin.op().toUpperCase(java.util.Locale.ROOT))) return true;
            return hasUnsupported(bin.left()) || hasUnsupported(bin.right());
        }
        if (expr instanceof SqlAst.UnaryExpr un) return hasUnsupported(un.operand());
        if (expr instanceof SqlAst.ParenExpr paren) return hasUnsupported(paren.inner());
        if (expr instanceof SqlAst.FunctionCall func) {
            // COUNT(DISTINCT field) → COUNT_DISTINCT(field) is fine; any other DISTINCT aggregate
            // (SUM/AVG/MIN/MAX/... DISTINCT) has no SOQL form, so force client-side.
            if (func.distinct() && !isCountDistinct(func)) return true;
            for (SqlAst.Expression arg : func.args()) {
                if (hasUnsupported(arg)) return true;
            }
        }
        if (expr instanceof SqlAst.BetweenExpr bet) {
            return hasUnsupported(bet.expr()) || hasUnsupported(bet.low()) || hasUnsupported(bet.high());
        }
        if (expr instanceof SqlAst.InExpr in) {
            if (hasUnsupported(in.expr())) return true;
            for (SqlAst.Expression v : in.values()) {
                if (hasUnsupported(v)) return true;
            }
        }
        if (expr instanceof SqlAst.LikeExpr like) {
            return hasUnsupported(like.expr()) || hasUnsupported(like.pattern());
        }
        if (expr instanceof SqlAst.IsNullExpr isNull) return hasUnsupported(isNull.expr());
        return false;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Relationship-aware JSON parsing
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Parses SOQL relationship query results where parent fields are nested objects.
     * <p>
     * For a query like {@code SELECT Account.Name, FirstName FROM Contact}, Salesforce
     * returns:
     * <pre>
     * {"records":[{"Account":{"Name":"Acme"},"FirstName":"John"}]}
     * </pre>
     * This method flattens nested relationship objects so that "Account.Name" maps to "Acme".
     *
     * @param json             the full JSON response
     * @param soqlColumns      the SOQL column names (e.g., ["Account.Name", "FirstName"])
     * @param relationshipName the relationship name (e.g., "Account") for nested object extraction
     */
    public static List<Map<String, String>> parseRelationshipRecords(
            String json, List<String> soqlColumns, String relationshipName) {
        List<Map<String, String>> rows = new ArrayList<>();
        String prefix = relationshipName + ".";

        JsonUtil.forEachObjectInArrayPositioned(json, "records", (idx, recStart, recEnd) -> {
            // Single pass for outer scalars; second pass for the nested relationship object.
            Map<String, String> outerScalars = new LinkedHashMap<>(soqlColumns.size() * 2);
            JsonUtil.parseObjectFields(json, recStart, recEnd, outerScalars);

            Map<String, String> nestedScalars = null;
            int[] nestedRange = JsonUtil.findObjectFieldRange(json, recStart, recEnd, relationshipName);
            if (nestedRange != null) {
                nestedScalars = new LinkedHashMap<>();
                JsonUtil.parseObjectFields(json, nestedRange[0], nestedRange[1], nestedScalars);
            }

            // Assemble the output row in the order the caller asked for.
            Map<String, String> row = new LinkedHashMap<>(soqlColumns.size() * 2);
            for (String col : soqlColumns) {
                if (col.startsWith(prefix)) {
                    // Parent field — null when the relationship is absent (LEFT JOIN no match)
                    String fieldName = col.substring(prefix.length());
                    row.put(col, nestedScalars != null ? nestedScalars.get(fieldName) : null);
                } else {
                    row.put(col, outerScalars.get(col));
                }
            }
            rows.add(row);
            return true;
        });

        return rows;
    }

    /**
     * Extracts a nested JSON object by key name from a record.
     * Returns the nested object string (including braces), or null if the key
     * maps to JSON null or is not found.
     */
    public static String extractNestedObject(String record, String key) {
        int[] range = JsonUtil.findObjectFieldRange(record, 0, record.length() - 1, key);
        if (range == null) return null;
        return record.substring(range[0], range[1] + 1);
    }
}
