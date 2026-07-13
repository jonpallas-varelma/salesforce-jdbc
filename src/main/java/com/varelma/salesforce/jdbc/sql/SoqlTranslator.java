package com.varelma.salesforce.jdbc.sql;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Translates a parsed SQL AST into a SOQL query string.
 * <p>
 * This is the primary execution path — most queries pass through here and get
 * translated to SOQL that Salesforce can execute natively. Features that SOQL
 * cannot handle (JOINs, UNION, CASE, CAST, EXISTS, string concat) are flagged
 * via {@link TranslationResult#needsClientSide()} so the caller can delegate
 * to {@code QueryExecutor} instead.
 * <p>
 * Key translations:
 * <ul>
 *   <li>BETWEEN → rewritten to {@code >= AND <=}</li>
 *   <li>SELECT * → flagged for expansion by caller (needs describe)</li>
 *   <li>JOINs → flagged for client-side execution</li>
 *   <li>UNION/INTERSECT/EXCEPT → flagged for client-side execution</li>
 *   <li>CASE/CAST/EXISTS/|| → flagged for client-side execution</li>
 * </ul>
 * <p>
 * This class is stateless and therefore thread-safe: a single instance (including
 * {@code QueryExecutor}'s shared static one) may translate concurrently on any number
 * of threads. All per-translation state lives in a {@link PrimaryContext} passed down
 * the emission call chain.
 */
public class SoqlTranslator {

    /**
     * Result of translating an AST to SOQL.
     *
     * @param soql            the SOQL query string (null if needs client-side)
     * @param needsClientSide true if the query requires client-side execution
     * @param originalAst     the original AST (for client-side executor)
     * @param hasWildcard     true if SELECT * was used (caller must expand)
     * @param tableName       the primary table name (for SELECT * expansion)
     */
    public record TranslationResult(
            String soql,
            boolean needsClientSide,
            SqlAst.Statement originalAst,
            boolean hasWildcard,
            String tableName
    ) {}

    // The only binary operators SOQL accepts in a WHERE/HAVING/ORDER BY clause. Anything else
    // (arithmetic +, -, *, /, %, concat ||, ...) must force client-side execution rather than
    // emit invalid SOQL that Salesforce rejects. Mirrors JoinTranslator.SOQL_BINARY_OPS.
    private static final java.util.Set<String> SOQL_BINARY_OPS = java.util.Set.of(
            "=", "!=", "<>", "<", ">", "<=", ">=", "AND", "OR");

    /**
     * Primary (driving) table name and its alias for the SELECT being emitted. SOQL roots at
     * this object, so qualifiers matching either are stripped from column references (a real
     * Salesforce alias is not part of the SOQL grammar). Passed down the emission call chain
     * rather than held in instance fields so concurrent translations cannot corrupt each other;
     * subquery emission simply builds a fresh context for the subquery's own primary object.
     */
    private record PrimaryContext(String primaryTable, String primaryAlias) {
        static PrimaryContext of(SqlAst.SelectStatement sel) {
            return new PrimaryContext(
                    sel.from() != null ? sel.from().primary().table() : null,
                    sel.from() != null ? sel.from().primary().alias() : null);
        }
    }

    /**
     * Translates a SQL statement AST into a SOQL string.
     */
    public TranslationResult translate(SqlAst.Statement stmt) {
        if (stmt instanceof SqlAst.UnionStatement) {
            return new TranslationResult(null, true, stmt, false, null);
        }

        if (stmt instanceof SqlAst.SelectStatement sel) {
            return translateSelect(sel);
        }

        if (stmt instanceof SqlAst.InsertStatement ins) {
            // INSERT doesn't produce SOQL — handled directly by Statement
            return new TranslationResult(null, false, stmt, false, ins.table());
        }

        if (stmt instanceof SqlAst.UpdateStatement upd) {
            return new TranslationResult(null, false, stmt, false, upd.table());
        }

        if (stmt instanceof SqlAst.DeleteStatement del) {
            return new TranslationResult(null, false, stmt, false, del.table());
        }

        if (stmt instanceof SqlAst.MergeStatement merge) {
            // MERGE/UPSERT doesn't produce SOQL — handled directly by Statement
            return new TranslationResult(null, false, stmt, false, merge.table());
        }

        return new TranslationResult(null, true, stmt, false, null);
    }

    // ═══════════════════════════════════════════════════════════════════
    // SELECT translation
    // ═══════════════════════════════════════════════════════════════════

    private TranslationResult translateSelect(SqlAst.SelectStatement sel) {
        // The primary/driving table + alias travel down the emit chain so alias-qualified column
        // references can be stripped during emission (SOQL has no table alias, it roots at the
        // primary object).
        PrimaryContext ctx = PrimaryContext.of(sel);

        // Check for features requiring client-side execution
        if (requiresClientSide(sel)) {
            return new TranslationResult(null, true, sel, false,
                    sel.from() != null ? sel.from().primary().table() : null);
        }

        // Check for SELECT * — also 'primaryAlias.*' / 'primaryTable.*', which must be expanded
        // just like a bare '*' rather than emitted verbatim (invalid SOQL).
        boolean hasWildcard = sel.columns().stream().anyMatch(c ->
                c instanceof SqlAst.AllColumns
                        || (c instanceof SqlAst.TableAllColumns tac && matchesPrimary(tac.table(), ctx)));
        String tableName = sel.from() != null ? sel.from().primary().table() : null;

        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ");

        if (sel.distinct()) {
            // SOQL doesn't support DISTINCT directly — flag for client-side
            return new TranslationResult(null, true, sel, hasWildcard, tableName);
        }

        // Columns
        emitSelectItems(sb, sel.columns(), ctx);

        // FROM
        if (sel.from() != null) {
            validateIdentifier(sel.from().primary().table());
            sb.append(" FROM ").append(sel.from().primary().table());
        }

        // WHERE
        if (sel.where() != null) {
            sb.append(" WHERE ");
            emitExpression(sb, sel.where(), ctx);
        }

        // GROUP BY
        if (sel.groupBy() != null && !sel.groupBy().isEmpty()) {
            sb.append(" GROUP BY ");
            emitExpressionList(sb, sel.groupBy(), ctx);
        }

        // HAVING
        if (sel.having() != null) {
            sb.append(" HAVING ");
            emitExpression(sb, sel.having(), ctx);
        }

        // ORDER BY
        if (sel.orderBy() != null && !sel.orderBy().isEmpty()) {
            sb.append(" ORDER BY ");
            for (int i = 0; i < sel.orderBy().size(); i++) {
                if (i > 0) sb.append(", ");
                SqlAst.OrderByItem item = sel.orderBy().get(i);
                emitExpression(sb, item.expr(), ctx);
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

        return new TranslationResult(sb.toString(), false, sel, hasWildcard, tableName);
    }

    // ═══════════════════════════════════════════════════════════════════
    // Client-side detection
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Checks if a SELECT statement uses features that SOQL cannot handle,
     * requiring client-side execution.
     */
    private boolean requiresClientSide(SqlAst.SelectStatement sel) {
        // JOINs
        if (sel.from() != null && !sel.from().joins().isEmpty()) {
            return true;
        }

        // Check expressions for unsupported features
        if (sel.where() != null && exprRequiresClientSide(sel.where())) return true;
        if (sel.having() != null && exprRequiresClientSide(sel.having())) return true;

        // Check select items for CASE, CAST, ||, etc.
        for (SqlAst.SelectItem item : sel.columns()) {
            if (item instanceof SqlAst.ExpressionItem ei && exprRequiresClientSide(ei.expr())) {
                return true;
            }
        }

        // ORDER BY / GROUP BY accept full expressions in the parser; unsupported constructs there
        // (CASE, arithmetic, ||, ...) would emit invalid or truncated SOQL, so scan them too.
        if (sel.orderBy() != null) {
            for (SqlAst.OrderByItem item : sel.orderBy()) {
                if (exprRequiresClientSide(item.expr())) return true;
            }
        }
        if (sel.groupBy() != null) {
            for (SqlAst.Expression g : sel.groupBy()) {
                if (exprRequiresClientSide(g)) return true;
            }
        }

        return false;
    }

    /**
     * Recursively checks if an expression contains SOQL-incompatible features.
     * Note: BETWEEN is NOT flagged here because it's rewritten to >= AND <=.
     */
    private boolean exprRequiresClientSide(SqlAst.Expression expr) {
        if (expr instanceof SqlAst.CaseExpr) return true;
        if (expr instanceof SqlAst.CastExpr) return true;
        if (expr instanceof SqlAst.ExistsExpr) return true;

        if (expr instanceof SqlAst.BinaryExpr bin) {
            // Only comparison/logical operators are valid SOQL; arithmetic (+ - * /) and
            // concat (||) must go client-side rather than emit MALFORMED_QUERY.
            if (!SOQL_BINARY_OPS.contains(bin.op().toUpperCase(java.util.Locale.ROOT))) return true;
            return exprRequiresClientSide(bin.left()) || exprRequiresClientSide(bin.right());
        }

        if (expr instanceof SqlAst.UnaryExpr un) {
            return exprRequiresClientSide(un.operand());
        }

        if (expr instanceof SqlAst.BetweenExpr bet) {
            return exprRequiresClientSide(bet.expr())
                    || exprRequiresClientSide(bet.low())
                    || exprRequiresClientSide(bet.high());
        }

        if (expr instanceof SqlAst.InExpr in) {
            if (exprRequiresClientSide(in.expr())) return true;
            for (SqlAst.Expression v : in.values()) {
                if (exprRequiresClientSide(v)) return true;
            }
            return false;
        }

        if (expr instanceof SqlAst.LikeExpr like) {
            return exprRequiresClientSide(like.expr()) || exprRequiresClientSide(like.pattern());
        }

        if (expr instanceof SqlAst.IsNullExpr isNull) {
            return exprRequiresClientSide(isNull.expr());
        }

        if (expr instanceof SqlAst.ParenExpr paren) {
            return exprRequiresClientSide(paren.inner());
        }

        if (expr instanceof SqlAst.FunctionCall func) {
            // SOQL only expresses DISTINCT aggregation as COUNT_DISTINCT(field); COUNT(DISTINCT x)
            // and any other DISTINCT aggregate (SUM/AVG/MIN/MAX) have no SOQL form and must go
            // client-side. COUNT(DISTINCT field) is handled natively (emitted as COUNT_DISTINCT).
            if (func.distinct() && !isCountDistinct(func)) return true;
            for (SqlAst.Expression arg : func.args()) {
                if (exprRequiresClientSide(arg)) return true;
            }
            return false;
        }

        // SubqueryExpr in expressions (scalar subqueries) — SOQL doesn't support these
        if (expr instanceof SqlAst.SubqueryExpr) return true;

        // SOQL supports col IN (SELECT ...) semi-joins, but only for a plain SELECT with just
        // SELECT/FROM/WHERE. A set-operation subquery, or one carrying GROUP BY/HAVING/LIMIT/
        // OFFSET/DISTINCT/JOIN (all rejected or membership-altering in a semi-join), or a body
        // with an untranslatable expression, must fall back to client-side execution.
        if (expr instanceof SqlAst.InSubquery inSub) {
            if (!(inSub.subquery() instanceof SqlAst.SelectStatement sub)) return true;
            if (sub.distinct()) return true;
            if (sub.groupBy() != null && !sub.groupBy().isEmpty()) return true;
            if (sub.having() != null) return true;
            if (sub.limit() != null || sub.offset() != null) return true;
            if (sub.from() != null && !sub.from().joins().isEmpty()) return true;
            if (sub.where() != null && exprRequiresClientSide(sub.where())) return true;
            for (SqlAst.SelectItem it : sub.columns()) {
                if (it instanceof SqlAst.ExpressionItem ei && exprRequiresClientSide(ei.expr())) {
                    return true;
                }
            }
            return exprRequiresClientSide(inSub.expr());
        }

        return false;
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

    // ═══════════════════════════════════════════════════════════════════
    // SOQL emission
    // ═══════════════════════════════════════════════════════════════════

    private void emitSelectItems(StringBuilder sb, List<SqlAst.SelectItem> items, PrimaryContext ctx) {
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(", ");
            SqlAst.SelectItem item = items.get(i);

            if (item instanceof SqlAst.AllColumns) {
                sb.append("*"); // will be expanded by caller
            } else if (item instanceof SqlAst.TableAllColumns tac) {
                if (matchesPrimary(tac.table(), ctx)) {
                    // 'a.*' / 'Account.*' on the primary object → bare '*' for the caller to expand
                    sb.append("*");
                } else {
                    validateIdentifier(tac.table());
                    sb.append(tac.table()).append(".*");
                }
            } else if (item instanceof SqlAst.ExpressionItem ei) {
                emitExpression(sb, ei.expr(), ctx);
                // SOQL does not support column aliases — strip them
            }
        }
    }

    /**
     * Defence-in-depth: validate an identifier before it is concatenated into the SOQL string,
     * rejecting anything outside the Salesforce identifier grammar (which could break out of the
     * query). Identifiers reaching here come from the parser, so a failure indicates a crafted AST
     * or a parser gap; it is surfaced as an (unchecked) {@link SqlParseException} since the
     * translator's emit methods do not declare checked exceptions.
     */
    private static void validateIdentifier(String name) {
        try {
            SoqlUtil.requireValidIdentifier(name);
        } catch (SQLException e) {
            throw new SqlParseException(e.getMessage(), e);
        }
    }

    private void emitExpression(StringBuilder sb, SqlAst.Expression expr, PrimaryContext ctx) {
        if (expr instanceof SqlAst.ColumnRef col) {
            // Strip a qualifier that names the primary object/alias: SOQL roots at that object
            // and has no table alias, so 'a.Name' / 'Account.Name' on the primary must be 'Name'.
            if (col.table() != null && !matchesPrimary(col.table(), ctx)) {
                validateIdentifier(col.table());
                sb.append(col.table()).append(".");
            }
            if (!"*".equals(col.column())) validateIdentifier(col.column());
            sb.append(col.column());
        } else if (expr instanceof SqlAst.Literal lit) {
            emitLiteral(sb, lit);
        } else if (expr instanceof SqlAst.Parameter param) {
            // Parameters should have been resolved before reaching translator
            sb.append("?");
        } else if (expr instanceof SqlAst.BinaryExpr bin) {
            emitExpression(sb, bin.left(), ctx);
            sb.append(" ").append(bin.op()).append(" ");
            emitExpression(sb, bin.right(), ctx);
        } else if (expr instanceof SqlAst.UnaryExpr un) {
            if ("NOT".equalsIgnoreCase(un.op())) {
                sb.append("NOT ");
                emitExpression(sb, un.operand(), ctx);
            } else {
                sb.append(un.op());
                emitExpression(sb, un.operand(), ctx);
            }
        } else if (expr instanceof SqlAst.BetweenExpr bet) {
            // Rewrite BETWEEN to >= AND <=
            if (bet.not()) sb.append("(");
            emitExpression(sb, bet.expr(), ctx);
            if (bet.not()) {
                sb.append(" < ");
                emitExpression(sb, bet.low(), ctx);
                sb.append(" OR ");
                emitExpression(sb, bet.expr(), ctx);
                sb.append(" > ");
                emitExpression(sb, bet.high(), ctx);
                sb.append(")");
            } else {
                sb.append(" >= ");
                emitExpression(sb, bet.low(), ctx);
                sb.append(" AND ");
                emitExpression(sb, bet.expr(), ctx);
                sb.append(" <= ");
                emitExpression(sb, bet.high(), ctx);
            }
        } else if (expr instanceof SqlAst.InExpr in) {
            emitExpression(sb, in.expr(), ctx);
            if (in.not()) sb.append(" NOT");
            sb.append(" IN (");
            emitExpressionList(sb, in.values(), ctx);
            sb.append(")");
        } else if (expr instanceof SqlAst.InSubquery inSub) {
            emitExpression(sb, inSub.expr(), ctx);
            if (inSub.not()) sb.append(" NOT");
            sb.append(" IN (");
            emitSubSelect(sb, inSub.subquery());
            sb.append(")");
        } else if (expr instanceof SqlAst.LikeExpr like) {
            // SOQL has no infix NOT LIKE (unlike NOT IN); the negation must wrap
            // the whole condition: (NOT field LIKE 'pattern').
            if (like.not()) sb.append("(NOT ");
            emitExpression(sb, like.expr(), ctx);
            sb.append(" LIKE ");
            emitLikePattern(sb, like.pattern(), ctx);
            if (like.not()) sb.append(")");
        } else if (expr instanceof SqlAst.IsNullExpr isNull) {
            emitExpression(sb, isNull.expr(), ctx);
            sb.append(isNull.not() ? " != null" : " = null");
        } else if (expr instanceof SqlAst.FunctionCall func) {
            if (isCountDistinct(func)) {
                // SOQL spells COUNT(DISTINCT field) as COUNT_DISTINCT(field).
                sb.append("COUNT_DISTINCT(");
                emitExpression(sb, func.args().get(0), ctx);
                sb.append(")");
                return;
            }
            validateIdentifier(func.name());
            sb.append(func.name()).append("(");
            // Non-count DISTINCT aggregates are flagged client-side by exprRequiresClientSide,
            // so DISTINCT is never emitted here (SOQL has no such syntax).
            // SOQL: COUNT(*) must become COUNT(Id) — COUNT() only works as the
            // sole SELECT expression; when mixed with other fields or GROUP BY,
            // Salesforce requires COUNT(Id).
            boolean isCountStar = "COUNT".equals(func.name())
                    && func.args().size() == 1
                    && func.args().get(0) instanceof SqlAst.ColumnRef cr
                    && "*".equals(cr.column());
            if (isCountStar) {
                sb.append("Id");
            } else {
                for (int i = 0; i < func.args().size(); i++) {
                    if (i > 0) sb.append(", ");
                    emitExpression(sb, func.args().get(i), ctx);
                }
            }
            sb.append(")");
        } else if (expr instanceof SqlAst.ParenExpr paren) {
            sb.append("(");
            emitExpression(sb, paren.inner(), ctx);
            sb.append(")");
        } else {
            // CASE, CAST, EXISTS, SubqueryExpr should have been caught by requiresClientSide;
            // reaching here means a fallback-detection gap that would otherwise emit truncated
            // or invalid SOQL. Fail loudly instead.
            throw new SqlParseException(
                    "Expression cannot be translated to SOQL: " + expr.getClass().getSimpleName());
        }
    }

    /**
     * Emits a LIKE pattern. SOQL LIKE only applies to string fields and its pattern is always a
     * quoted string literal, so a date-shaped pattern must NOT be run through the date/dateTime
     * unquoting heuristic in {@link SoqlUtil#literal}. Non-literal patterns (e.g. a parameter)
     * fall through to normal emission.
     */
    private void emitLikePattern(StringBuilder sb, SqlAst.Expression pattern, PrimaryContext ctx) {
        if (pattern instanceof SqlAst.Literal lit && lit.type() == SqlAst.LiteralType.STRING) {
            sb.append(SoqlUtil.quote((String) lit.value()));
        } else {
            emitExpression(sb, pattern, ctx);
        }
    }

    private void emitLiteral(StringBuilder sb, SqlAst.Literal lit) {
        switch (lit.type()) {
            case STRING -> sb.append(SoqlUtil.literal((String) lit.value()));
            case NUMBER -> sb.append(lit.value());
            case BOOLEAN -> sb.append(lit.value().toString().toUpperCase(java.util.Locale.ROOT));
            case NULL -> sb.append("null");
        }
    }

    private void emitExpressionList(StringBuilder sb, List<SqlAst.Expression> exprs, PrimaryContext ctx) {
        for (int i = 0; i < exprs.size(); i++) {
            if (i > 0) sb.append(", ");
            emitExpression(sb, exprs.get(i), ctx);
        }
    }

    private void emitSubSelect(StringBuilder sb, SqlAst.Statement stmt) {
        if (!(stmt instanceof SqlAst.SelectStatement sel)) {
            // A set-operation (UNION/INTERSECT/EXCEPT) subquery cannot be expressed in SOQL.
            // requiresClientSide flags such queries before emission, so reaching here is a bug.
            throw new SqlParseException("Set-operation subqueries cannot be translated to SOQL");
        }
        // The subquery has its own primary object; emit against a fresh context so its column
        // qualifiers are stripped against the subquery's table, not the outer query's.
        PrimaryContext subCtx = PrimaryContext.of(sel);
        sb.append("SELECT ");
        emitSelectItems(sb, sel.columns(), subCtx);
        if (sel.from() != null) {
            validateIdentifier(sel.from().primary().table());
            sb.append(" FROM ").append(sel.from().primary().table());
        }
        if (sel.where() != null) {
            sb.append(" WHERE ");
            emitExpression(sb, sel.where(), subCtx);
        }
        // NOTE: SOQL forbids LIMIT/OFFSET (and GROUP BY/HAVING) in a semi-join subquery;
        // requiresClientSide routes any such subquery client-side, so none is emitted here.
    }

    /**
     * True if {@code qualifier} names the primary/driving object of the SELECT being emitted,
     * either by its table name or its SQL alias (case-insensitive). Such qualifiers are stripped
     * because SOQL roots at that object and does not support table aliases.
     */
    private static boolean matchesPrimary(String qualifier, PrimaryContext ctx) {
        if (qualifier == null) return false;
        if (ctx.primaryAlias() != null && qualifier.equalsIgnoreCase(ctx.primaryAlias())) return true;
        return ctx.primaryTable() != null && qualifier.equalsIgnoreCase(ctx.primaryTable());
    }
}
