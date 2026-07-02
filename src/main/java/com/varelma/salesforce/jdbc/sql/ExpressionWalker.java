package com.varelma.salesforce.jdbc.sql;

import java.util.function.Consumer;

/**
 * Single-source traversal of {@link SqlAst.Expression} trees.
 * <p>
 * Centralising the recursion removes the drift risk of multiple hand-rolled walkers, where a new
 * expression node added to one walker but forgotten in another silently caused missing column
 * collection. {@link #forEachColumnRef} visits every {@link SqlAst.ColumnRef} reachable through
 * value sub-expressions, in depth-first left-to-right order.
 * <p>
 * Subquery-bearing nodes ({@link SqlAst.InSubquery}, {@link SqlAst.ExistsExpr},
 * {@link SqlAst.SubqueryExpr}) and value leaves ({@link SqlAst.Literal}, {@link SqlAst.Parameter})
 * are intentionally <em>not</em> descended into — matching the column-collection semantics of the
 * walkers this replaces, which never reached into subqueries.
 */
final class ExpressionWalker {

    private ExpressionWalker() {}

    /**
     * Invokes {@code action} for each {@link SqlAst.ColumnRef} in {@code expr}. The caller supplies
     * any filtering (e.g. skipping the {@code *} pseudo-column) in its action.
     */
    static void forEachColumnRef(SqlAst.Expression expr, Consumer<SqlAst.ColumnRef> action) {
        if (expr == null) return;
        if (expr instanceof SqlAst.ColumnRef col) {
            action.accept(col);
        } else if (expr instanceof SqlAst.BinaryExpr bin) {
            forEachColumnRef(bin.left(), action);
            forEachColumnRef(bin.right(), action);
        } else if (expr instanceof SqlAst.UnaryExpr un) {
            forEachColumnRef(un.operand(), action);
        } else if (expr instanceof SqlAst.ParenExpr paren) {
            forEachColumnRef(paren.inner(), action);
        } else if (expr instanceof SqlAst.FunctionCall func) {
            for (SqlAst.Expression arg : func.args()) forEachColumnRef(arg, action);
        } else if (expr instanceof SqlAst.CaseExpr ce) {
            if (ce.operand() != null) forEachColumnRef(ce.operand(), action);
            for (SqlAst.WhenClause w : ce.whens()) {
                forEachColumnRef(w.condition(), action);
                forEachColumnRef(w.result(), action);
            }
            if (ce.elseExpr() != null) forEachColumnRef(ce.elseExpr(), action);
        } else if (expr instanceof SqlAst.CastExpr ce) {
            forEachColumnRef(ce.expr(), action);
        } else if (expr instanceof SqlAst.BetweenExpr bet) {
            forEachColumnRef(bet.expr(), action);
            forEachColumnRef(bet.low(), action);
            forEachColumnRef(bet.high(), action);
        } else if (expr instanceof SqlAst.InExpr in) {
            forEachColumnRef(in.expr(), action);
            for (SqlAst.Expression v : in.values()) forEachColumnRef(v, action);
        } else if (expr instanceof SqlAst.LikeExpr like) {
            forEachColumnRef(like.expr(), action);
            forEachColumnRef(like.pattern(), action);
        } else if (expr instanceof SqlAst.IsNullExpr isNull) {
            forEachColumnRef(isNull.expr(), action);
        }
        // Literal, Parameter, InSubquery, ExistsExpr, SubqueryExpr: leaves for column collection.
    }
}
