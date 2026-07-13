package com.varelma.salesforce.jdbc.sql;

import com.varelma.salesforce.jdbc.SalesforceResultSet;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Client-side query executor for SQL features that SOQL cannot handle natively.
 * <p>
 * Handles JOINs, UNION/INTERSECT/EXCEPT, CASE, CAST, DISTINCT, string concatenation,
 * and other SQL-92 features by executing multiple SOQL queries and combining results
 * in memory using standard relational algorithms.
 * <p>
 * Architecture:
 * <ul>
 *   <li>JOINs: fetch each table via SOQL, then hash-join in memory</li>
 *   <li>UNION/INTERSECT/EXCEPT: execute each sub-SELECT, combine result sets</li>
 *   <li>CASE/CAST/||: evaluate expressions client-side per row</li>
 *   <li>DISTINCT: post-deduplication on output rows</li>
 *   <li>GROUP BY + aggregates: client-side grouping and aggregate computation</li>
 * </ul>
 */
public class QueryExecutor {

    /**
     * Functional interface for executing a SOQL query string and returning a ResultSet.
     * Allows decoupling from SalesforceStatement for testability.
     */
    @FunctionalInterface
    public interface SoqlRunner {
        ResultSet run(String soql) throws SQLException;
    }

    /**
     * Functional interface for expanding {@code SELECT *} / {@code alias.*} to the concrete
     * field list of an sObject (typically backed by the Describe API). When absent, the
     * client-side path falls back to fetching only {@code Id}.
     */
    @FunctionalInterface
    public interface FieldExpander {
        List<String> expandWildcard(String objectName) throws SQLException;
    }

    private final SoqlRunner soqlRunner;
    private final FieldExpander fieldExpander;
    // Safe to share JVM-wide: SoqlTranslator is stateless (all per-translation state is
    // threaded through its emission call chain, never stored in instance fields).
    private static final SoqlTranslator TRANSLATOR = new SoqlTranslator();

    /**
     * Safety cap on how many rows a single client-side table fetch will materialise in
     * memory. Reaching it throws a clear {@link SQLException} rather than silently
     * truncating results (the previous behaviour was a hard {@code LIMIT 2000} baked into
     * the fetch SOQL, which dropped rows past 2000 without any indication).
     */
    static final int MAX_CLIENT_SIDE_ROWS = 50_000;

    private static void checkRowCap(int currentSize, String tableName) throws SQLException {
        if (currentSize >= MAX_CLIENT_SIDE_ROWS) {
            throw new SQLException("Client-side query exceeded the " + MAX_CLIENT_SIDE_ROWS
                    + "-row limit while reading '" + tableName + "'. Add a more selective WHERE"
                    + " clause, or push the query to SOQL. Results were not truncated silently.");
        }
    }

    /**
     * Cache of compiled LIKE patterns keyed by the raw SQL LIKE pattern string.
     * Avoids recompiling the same regex for every row evaluated — the previous
     * code called {@code String.matches("(?i)..." )} per row, which recompiles each time.
     * <p>
     * Bounded (access-ordered LRU) so a client-side {@code col LIKE ?} or {@code a LIKE b}
     * where the pattern is a bound parameter or a per-row column value cannot accumulate one
     * retained {@link Pattern} per distinct runtime value for the JVM lifetime (an unbounded
     * memory leak / OOM). Compiled patterns are cheap to recreate, so evicting the eldest is safe.
     */
    private static final int LIKE_PATTERN_CACHE_MAX = 512;
    private static final Map<String, Pattern> LIKE_PATTERN_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Pattern> eldest) {
                    return size() > LIKE_PATTERN_CACHE_MAX;
                }
            });

    private static Pattern compileLikePattern(String sqlPattern) {
        return LIKE_PATTERN_CACHE.computeIfAbsent(sqlPattern, p -> {
            // Translate a SQL LIKE pattern to a regex: '%' -> ".*", '_' -> ".", and every
            // other character emitted literally. The previous version only escaped '.',
            // leaving regex metacharacters like ( ) [ ] { } * + ? ^ $ | \ active, so a
            // pattern such as 'A(B%' matched as a regex group instead of literal text.
            //
            // Runs of consecutive '%' collapse to a single ".*": emitting adjacent ".*.*"
            // groups makes Java's backtracking engine explore O(n^k) partitions of the input
            // for k wildcards, i.e. catastrophic backtracking (ReDoS) on a pattern such as
            // '%%%%%%z' against a long non-matching value. A single ".*" is LIKE-equivalent.
            StringBuilder regex = new StringBuilder(p.length() * 2);
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                switch (c) {
                    case '%' -> { if (i == 0 || p.charAt(i - 1) != '%') regex.append(".*"); }
                    case '_' -> regex.append('.');
                    case '\\', '.', '[', ']', '{', '}', '(', ')', '*', '+', '-', '?', '^', '$', '|' ->
                            regex.append('\\').append(c);
                    default -> regex.append(c);
                }
            }
            return Pattern.compile("(?i)" + regex);
        });
    }

    /**
     * Creates a QueryExecutor with the given SOQL runner and no wildcard expander.
     * {@code SELECT *} on the client-side path falls back to fetching only {@code Id}.
     * Typically called as: {@code new QueryExecutor(this::executeSoqlQuery)}
     */
    public QueryExecutor(SoqlRunner soqlRunner) {
        this(soqlRunner, null);
    }

    /**
     * Creates a QueryExecutor with a SOQL runner and a field expander used to expand
     * {@code SELECT *} / {@code alias.*} to the real field list for client-side queries.
     */
    public QueryExecutor(SoqlRunner soqlRunner, FieldExpander fieldExpander) {
        this.soqlRunner = soqlRunner;
        this.fieldExpander = fieldExpander;
    }

    /**
     * Executes a SQL statement that requires client-side processing.
     *
     * @param stmt the parsed AST statement
     * @return ResultSet with the combined results
     * @throws SQLException if execution fails
     */
    public ResultSet execute(SqlAst.Statement stmt) throws SQLException {
        if (stmt instanceof SqlAst.SelectStatement sel) {
            return executeSelect(sel);
        } else if (stmt instanceof SqlAst.UnionStatement union) {
            return executeUnion(union);
        }
        throw new SQLException("Client-side execution not supported for: " + stmt.getClass().getSimpleName());
    }

    // ═══════════════════════════════════════════════════════════════════
    // SELECT execution
    // ═══════════════════════════════════════════════════════════════════

    private ResultSet executeSelect(SqlAst.SelectStatement sel) throws SQLException {
        List<Map<String, String>> rows;
        Map<String, String> aliasMap = buildAliasMap(sel);

        // Fetch rows — either via JOINs or simple fetch
        if (sel.from() != null && !sel.from().joins().isEmpty()) {
            rows = executeJoins(sel, aliasMap);
        } else {
            rows = fetchBaseData(sel);
        }

        // WHERE filter
        if (sel.where() != null) {
            rows = filterRows(rows, sel.where());
        }

        List<String> outputColumns = resolveOutputColumnNames(sel.columns());
        boolean hasGroupBy = sel.groupBy() != null && !sel.groupBy().isEmpty();
        boolean hasOrderBy = sel.orderBy() != null && !sel.orderBy().isEmpty();

        if (hasGroupBy || selectHasAggregate(sel)) {
            // GROUP BY / aggregate: produce the aggregated output rows first, then ORDER BY is
            // resolved against those OUTPUT rows (so ORDER BY COUNT(*) / SUM(x) works — these
            // aggregates only exist post-aggregation, keyed by their formatted output name).
            rows = hasGroupBy ? applyGroupBy(rows, sel, outputColumns)
                              : aggregateWholeSet(rows, sel, outputColumns);
            if (sel.distinct()) rows = removeDuplicates(rows, outputColumns);
            if (hasOrderBy) sortRows(rows, sel.orderBy(), null, true);
        } else {
            // Non-aggregate: ORDER BY runs BEFORE projection against the source rows, which still
            // carry every fetched column. This lets ORDER BY reference a fetched-but-unselected
            // column (dropped by projection) and resolves a SELECT alias to its source expression.
            if (hasOrderBy) {
                Map<String, SqlAst.Expression> aliasExprs = new HashMap<>();
                for (SqlAst.SelectItem item : sel.columns()) {
                    if (item instanceof SqlAst.ExpressionItem ei && ei.alias() != null) {
                        aliasExprs.put(ei.alias(), ei.expr());
                    }
                }
                sortRows(rows, sel.orderBy(), aliasExprs, false);
            }
            if (containsWildcard(sel.columns())) {
                // SELECT * / alias.*: expand the wildcard to the concrete fetched columns. Without
                // this, projectRows skipped the AllColumns item entirely and emitted empty rows
                // (so a client-side SELECT * returned no data). outputColumns is replaced with the
                // real, data-derived column list.
                List<String> expanded = new ArrayList<>();
                rows = projectWildcard(rows, sel.columns(), expanded);
                outputColumns = expanded;
            } else {
                // Project: evaluate expressions (CASE, CAST, ||) and set output column names
                rows = projectRows(rows, sel.columns(), outputColumns);
            }
            // DISTINCT after the (already ordered) projection; dedup keeps the first occurrence so
            // the ORDER BY ordering is preserved among the surviving rows.
            if (sel.distinct()) rows = removeDuplicates(rows, outputColumns);
        }

        // OFFSET + LIMIT
        int startIdx = sel.offset() != null ? Math.min(sel.offset(), rows.size()) : 0;
        int endIdx = sel.limit() != null ? Math.min(startIdx + sel.limit(), rows.size()) : rows.size();
        if (startIdx > 0 || endIdx < rows.size()) {
            rows = new ArrayList<>(rows.subList(startIdx, endIdx));
        }

        return new SalesforceResultSet(outputColumns, rows);
    }

    // ═══════════════════════════════════════════════════════════════════
    // UNION / INTERSECT / EXCEPT
    // ═══════════════════════════════════════════════════════════════════

    private ResultSet executeUnion(SqlAst.UnionStatement union) throws SQLException {
        ResultSet leftRs = executeSubStatement(union.left());
        ResultSet rightRs = executeSubStatement(union.right());

        // SQL set operations align branch columns by ORDINAL POSITION, not by name. Drain each
        // branch using its OWN metadata, then relabel the right branch's values onto the left
        // branch's column names positionally. Draining the right branch with the left branch's
        // names (the previous behaviour) threw "Column not found" when the names differed and,
        // worse, silently pulled values from the wrong positions when both names existed.
        List<String> columnNames = extractColumnNames(leftRs);
        List<Map<String, String>> leftRows = drainResultSet(leftRs, columnNames);
        List<String> rightColumnNames = extractColumnNames(rightRs);
        List<Map<String, String>> rightRaw = drainResultSet(rightRs, rightColumnNames);

        if (columnNames.size() != rightColumnNames.size()) {
            throw new SQLException("Set operation branches have different column counts: "
                    + columnNames.size() + " vs " + rightColumnNames.size());
        }
        List<Map<String, String>> rightRows = new ArrayList<>(rightRaw.size());
        for (Map<String, String> rr : rightRaw) {
            Map<String, String> relabeled = new LinkedHashMap<>();
            for (int i = 0; i < columnNames.size(); i++) {
                relabeled.put(columnNames.get(i), rr.get(rightColumnNames.get(i)));
            }
            rightRows.add(relabeled);
        }

        List<Map<String, String>> result;
        switch (union.type()) {
            case UNION -> {
                result = new ArrayList<>(leftRows);
                result.addAll(rightRows);
                if (!union.all()) {
                    result = removeDuplicates(result, columnNames);
                }
            }
            case INTERSECT -> {
                Set<String> rightKeys = new LinkedHashSet<>();
                for (Map<String, String> r : rightRows) rightKeys.add(rowKey(r, columnNames));
                result = new ArrayList<>();
                for (Map<String, String> r : leftRows) {
                    if (rightKeys.contains(rowKey(r, columnNames))) result.add(r);
                }
                // SQL-92 INTERSECT (without ALL) returns distinct rows.
                result = removeDuplicates(result, columnNames);
            }
            case EXCEPT -> {
                Set<String> rightKeys = new LinkedHashSet<>();
                for (Map<String, String> r : rightRows) rightKeys.add(rowKey(r, columnNames));
                result = new ArrayList<>();
                for (Map<String, String> r : leftRows) {
                    if (!rightKeys.contains(rowKey(r, columnNames))) result.add(r);
                }
                // SQL-92 EXCEPT (without ALL) returns distinct rows.
                result = removeDuplicates(result, columnNames);
            }
            default -> throw new SQLException("Unknown set operation: " + union.type());
        }

        // A trailing ORDER BY / OFFSET / LIMIT after a set operation applies to the WHOLE combined
        // result (SQL-92), not to either branch. The parser hoists these onto the UnionStatement
        // (see SqlParser.parseSelectOrUnion); apply them here against the output rows by column name.
        if (union.orderBy() != null && !union.orderBy().isEmpty()) {
            sortRows(result, union.orderBy(), null, true);
        }
        int startIdx = union.offset() != null ? Math.min(union.offset(), result.size()) : 0;
        int endIdx = union.limit() != null ? Math.min(startIdx + union.limit(), result.size()) : result.size();
        if (startIdx > 0 || endIdx < result.size()) {
            result = new ArrayList<>(result.subList(startIdx, endIdx));
        }

        return new SalesforceResultSet(columnNames, result);
    }

    /**
     * Executes a sub-statement (part of UNION, etc.), trying SOQL first.
     */
    private ResultSet executeSubStatement(SqlAst.Statement stmt) throws SQLException {
        if (stmt instanceof SqlAst.SelectStatement sel) {
            SoqlTranslator.TranslationResult tr = TRANSLATOR.translate(sel);
            if (!tr.needsClientSide() && tr.soql() != null) {
                return soqlRunner.run(tr.soql());
            }
            return executeSelect(sel);
        } else if (stmt instanceof SqlAst.UnionStatement u) {
            return executeUnion(u);
        }
        throw new SQLException("Cannot execute sub-statement: " + stmt.getClass().getSimpleName());
    }

    // ═══════════════════════════════════════════════════════════════════
    // JOIN execution
    // ═══════════════════════════════════════════════════════════════════

    private Map<String, String> buildAliasMap(SqlAst.SelectStatement sel) {
        Map<String, String> map = new LinkedHashMap<>();
        if (sel.from() != null) {
            SqlAst.TableRef primary = sel.from().primary();
            String alias = primary.alias() != null ? primary.alias() : primary.table();
            map.put(alias, primary.table());
            for (SqlAst.JoinClause join : sel.from().joins()) {
                String ja = join.table().alias() != null ? join.table().alias() : join.table().table();
                map.put(ja, join.table().table());
            }
        }
        return map;
    }

    private List<Map<String, String>> executeJoins(SqlAst.SelectStatement sel, Map<String, String> aliasMap) throws SQLException {
        SqlAst.FromClause from = sel.from();

        // Collect columns needed from each table alias
        Map<String, Set<String>> columnsPerAlias = collectColumnsPerAlias(sel, aliasMap);

        // Aliases whose columns must be expanded from a SELECT * / alias.* wildcard.
        Set<String> wildcardAliases = wildcardAliases(sel.columns());

        // WHERE pushdown for joins: split the top-level WHERE into AND-conjuncts and push each
        // conjunct that references only one alias into that table's SOQL fetch. filterRows in
        // executeSelect still applies the FULL where afterwards, so pushdown only ever narrows a
        // table's fetch. This is safe ONLY for a table that is never NULL-padded in the final
        // result: on an OUTER join, dropping a row from the nullable side turns a matched driving
        // row into an unmatched NULL-padded one, and a pushed predicate that is TRUE on NULL (e.g.
        // the anti-join `LEFT JOIN b ... WHERE b.Id IS NULL`) would then wrongly survive the
        // backstop filter. So we only push into an alias that no join can null-pad (see
        // aliasNeverNullPadded). Cross-alias conjuncts (join predicates) and unqualified columns
        // are never pushed. Every field a pushable conjunct names is already in that alias's fetch
        // column set (collectColumnsPerAlias), so pushdown introduces no new failure mode.
        List<SqlAst.Expression> whereConjuncts = new ArrayList<>();
        collectAndConjuncts(sel.where(), whereConjuncts);

        List<SqlAst.JoinClause> joins = from.joins();
        // suffixRightOrFull[i] = some join at index >= i is RIGHT or FULL (those null-pad the whole
        // accumulator built so far, i.e. the primary plus every already-joined table).
        boolean[] suffixRightOrFull = new boolean[joins.size() + 1];
        for (int i = joins.size() - 1; i >= 0; i--) {
            SqlAst.JoinType t = joins.get(i).type();
            suffixRightOrFull[i] = suffixRightOrFull[i + 1]
                    || t == SqlAst.JoinType.RIGHT || t == SqlAst.JoinType.FULL;
        }

        // Fetch primary table
        SqlAst.TableRef primary = from.primary();
        String primaryAlias = primary.alias() != null ? primary.alias() : primary.table();

        Set<String> primaryCols = columnsPerAlias.getOrDefault(primaryAlias, new LinkedHashSet<>());
        primaryCols.add("Id"); // always include Id
        if (needsWildcardExpansion(wildcardAliases, primaryAlias)) {
            primaryCols.addAll(fieldExpander.expandWildcard(primary.table()));
        }

        // The primary is null-padded iff any join in the chain is RIGHT or FULL.
        List<SqlAst.Expression> primaryPush = suffixRightOrFull[0]
                ? List.of() : pushableConjunctsFor(primaryAlias, whereConjuncts);
        List<Map<String, String>> result = fetchTableRows(primary.table(), primaryAlias, primaryCols, primaryPush);

        // Process each join
        for (int i = 0; i < joins.size(); i++) {
            SqlAst.JoinClause join = joins.get(i);
            String joinAlias = join.table().alias() != null ? join.table().alias() : join.table().table();
            Set<String> joinCols = columnsPerAlias.getOrDefault(joinAlias, new LinkedHashSet<>());
            joinCols.add("Id");
            if (needsWildcardExpansion(wildcardAliases, joinAlias)) {
                joinCols.addAll(fieldExpander.expandWildcard(join.table().table()));
            }

            // This table is null-padded if its own join preserves the OTHER side (LEFT/FULL null-pad
            // this right-hand table) or if any LATER join is RIGHT/FULL (null-padding the whole
            // accumulator, which by then includes this table). Only push when neither holds.
            boolean paddedByOwnJoin = join.type() == SqlAst.JoinType.LEFT || join.type() == SqlAst.JoinType.FULL;
            boolean neverNull = !paddedByOwnJoin && !suffixRightOrFull[i + 1];
            List<SqlAst.Expression> joinPush = neverNull
                    ? pushableConjunctsFor(joinAlias, whereConjuncts) : List.of();

            List<Map<String, String>> rightRows = fetchTableRows(join.table().table(), joinAlias, joinCols, joinPush);

            result = performJoin(result, rightRows, join.type(), join.on());
        }

        return result;
    }

    /** True if the SELECT list contains a {@code *} or {@code alias.*} wildcard. */
    private static boolean containsWildcard(List<SqlAst.SelectItem> items) {
        return items.stream().anyMatch(c ->
                c instanceof SqlAst.AllColumns || c instanceof SqlAst.TableAllColumns);
    }

    /**
     * Returns the set of aliases whose fields must be expanded from a wildcard: the sentinel
     * {@code "*"} for an unqualified {@code SELECT *} (meaning every joined alias), plus each
     * explicit {@code alias.*} table.
     */
    private static Set<String> wildcardAliases(List<SqlAst.SelectItem> items) {
        Set<String> aliases = new LinkedHashSet<>();
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.AllColumns) aliases.add("*");
            else if (item instanceof SqlAst.TableAllColumns tac) aliases.add(tac.table());
        }
        return aliases;
    }

    /** True if {@code alias} needs wildcard field expansion and an expander is available. */
    private boolean needsWildcardExpansion(Set<String> wildcardAliases, String alias) {
        return fieldExpander != null
                && (wildcardAliases.contains("*") || wildcardAliases.contains(alias));
    }

    /**
     * Fetches rows from a Salesforce table via SOQL, prefixing column names with the alias.
     * {@code pushWhere} carries the WHERE conjuncts that reference only this alias; they are pushed
     * into the SOQL fetch when translatable (see {@link #joinFetchSoql}).
     */
    private List<Map<String, String>> fetchTableRows(String tableName, String alias, Set<String> columns,
                                                     List<SqlAst.Expression> pushWhere) throws SQLException {
        // No hard SOQL LIMIT: the returned ResultSet paginates (follows nextRecordsUrl), so
        // we drain every matching row. A hard `LIMIT 2000` here silently dropped rows past
        // 2000 from JOIN inputs, corrupting results. MAX_CLIENT_SIDE_ROWS bounds memory and
        // fails loudly rather than truncating.
        String soql = joinFetchSoql(tableName, alias, columns, pushWhere);
        List<Map<String, String>> rows = new ArrayList<>();
        try (ResultSet rs = soqlRunner.run(soql)) {
            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();
            List<String> colNames = new ArrayList<>();
            for (int i = 1; i <= colCount; i++) {
                colNames.add(meta.getColumnName(i));
            }

            while (rs.next()) {
                checkRowCap(rows.size(), tableName);
                Map<String, String> row = new LinkedHashMap<>();
                for (String col : colNames) {
                    String val = rs.getString(col);
                    row.put(alias + "." + col, val); // prefixed (e.g., a.Name)
                    row.put(col, val);                // unprefixed (e.g., Name)
                }
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Performs a relational join between two row sets.
     * Supports INNER, LEFT, RIGHT, FULL, and CROSS join types.
     * <p>
     * Fast path: when the ON condition is a simple column equality
     * ({@code a.X = b.Y}), uses a hash join (O(N+M)) instead of the
     * nested-loop fallback (O(N*M)).
     */
    static List<Map<String, String>> performJoin(
            List<Map<String, String>> leftRows,
            List<Map<String, String>> rightRows,
            SqlAst.JoinType joinType,
            SqlAst.Expression onCondition) throws SQLException {

        // CROSS JOIN = cartesian product (no ON condition)
        if (joinType == SqlAst.JoinType.CROSS) {
            List<Map<String, String>> result = new ArrayList<>();
            for (Map<String, String> left : leftRows) {
                for (Map<String, String> right : rightRows) {
                    checkRowCap(result.size(), "join result");
                    result.add(mergeRows(left, right));
                }
            }
            return result;
        }

        // Fast path: simple column-equality ON → hash-join
        List<Map<String, String>> hashResult = tryHashJoin(leftRows, rightRows, joinType, onCondition);
        if (hashResult != null) return hashResult;

        return nestedLoopJoin(leftRows, rightRows, joinType, onCondition);
    }

    /** Normalizes a value to the canonical key used by {@link #evaluateBinaryValues} for equality. */
    private static String canonicalKey(String val) {
        if (val == null) return " NULL";
        // Numeric forms fold to a shared key (so '1' and '1.0' join), leading-zero codes stay
        // distinct — matching equality and the other value-identity operations.
        return numericKey(val);
    }

    /**
     * Attempts a hash join. Returns null if the ON condition is not an equi-join over one or more
     * column-equality conjuncts (signalling the caller to fall back to the nested-loop version).
     * <p>
     * Accepts parenthesized conditions ({@code (a.Id = c.AccountId)}) and AND-chains of column
     * equalities ({@code a.X = c.X AND a.Y = c.Y}) — both extremely common query shapes that the
     * old bare-{@code BinaryExpr} check rejected, silently degrading them to an O(N*M) nested loop.
     */
    private static List<Map<String, String>> tryHashJoin(
            List<Map<String, String>> leftRows,
            List<Map<String, String>> rightRows,
            SqlAst.JoinType joinType,
            SqlAst.Expression onCondition) throws SQLException {

        List<SqlAst.ColumnRef[]> equalities = new ArrayList<>();
        if (!collectEquiConjuncts(onCondition, equalities) || equalities.isEmpty()) {
            return null;
        }
        if (leftRows.isEmpty() || rightRows.isEmpty()) {
            // Empty side — nested loop handles outer-join padding correctly; defer.
            return null;
        }

        // Probe first row of each side to determine which column of each equality belongs where.
        Map<String, String> leftProbe = leftRows.get(0);
        Map<String, String> rightProbe = rightRows.get(0);
        List<String> leftKeys = new ArrayList<>(equalities.size());
        List<String> rightKeys = new ArrayList<>(equalities.size());
        for (SqlAst.ColumnRef[] eq : equalities) {
            String key1 = qualifiedName(eq[0]);
            String key2 = qualifiedName(eq[1]);
            if (leftProbe.containsKey(key1) && rightProbe.containsKey(key2)) {
                leftKeys.add(key1); rightKeys.add(key2);
            } else if (leftProbe.containsKey(key2) && rightProbe.containsKey(key1)) {
                leftKeys.add(key2); rightKeys.add(key1);
            } else {
                return null; // ambiguous — defer to nested loop
            }
        }

        // Build hash index on the right side using a composite key over all equality columns.
        // NULL join keys are never indexed: in SQL a NULL key matches nothing (NULL = NULL is
        // UNKNOWN), so such right rows are left unmatched (and surface only as RIGHT/FULL padding).
        Map<String, List<Integer>> rightIndex = new HashMap<>();
        for (int ri = 0; ri < rightRows.size(); ri++) {
            String rv = compositeJoinKey(rightRows.get(ri), rightKeys);
            if (rv == null) continue;
            rightIndex.computeIfAbsent(rv, kk -> new ArrayList<>()).add(ri);
        }

        List<Map<String, String>> result = new ArrayList<>();
        Set<Integer> matchedRight = new HashSet<>();

        for (Map<String, String> left : leftRows) {
            String lv = compositeJoinKey(left, leftKeys);
            // A NULL join key matches nothing (SQL three-valued logic); LEFT/FULL still pad.
            List<Integer> matches = lv == null ? null : rightIndex.get(lv);
            if (matches != null) {
                for (int ri : matches) {
                    checkRowCap(result.size(), "join result");
                    result.add(mergeRows(left, rightRows.get(ri)));
                    matchedRight.add(ri);
                }
            } else if (joinType == SqlAst.JoinType.LEFT || joinType == SqlAst.JoinType.FULL) {
                checkRowCap(result.size(), "join result");
                Map<String, String> combined = new LinkedHashMap<>(left);
                for (String rk : rightRows.get(0).keySet()) combined.putIfAbsent(rk, null);
                result.add(combined);
            }
        }

        if (joinType == SqlAst.JoinType.RIGHT || joinType == SqlAst.JoinType.FULL) {
            for (int ri = 0; ri < rightRows.size(); ri++) {
                if (!matchedRight.contains(ri)) {
                    checkRowCap(result.size(), "join result");
                    Map<String, String> combined = new LinkedHashMap<>();
                    for (String lk : leftRows.get(0).keySet()) combined.put(lk, null);
                    combined.putAll(rightRows.get(ri));
                    result.add(combined);
                }
            }
        }

        return result;
    }

    /**
     * Collects the column-equality conjuncts of a join ON condition into {@code out} (each entry a
     * {@code [leftCol, rightCol]} pair). Unwraps parentheses and recurses through AND. Returns false
     * (and leaves {@code out} unusable) if any leaf is not a {@code ColumnRef = ColumnRef} equality
     * or an AND of such — i.e. the condition is not a pure equi-join and must use the nested loop.
     */
    private static boolean collectEquiConjuncts(SqlAst.Expression expr, List<SqlAst.ColumnRef[]> out) {
        expr = unwrapParens(expr);
        if (!(expr instanceof SqlAst.BinaryExpr bin)) return false;
        if ("AND".equalsIgnoreCase(bin.op())) {
            return collectEquiConjuncts(bin.left(), out) && collectEquiConjuncts(bin.right(), out);
        }
        if ("=".equals(bin.op())
                && unwrapParens(bin.left()) instanceof SqlAst.ColumnRef lcol
                && unwrapParens(bin.right()) instanceof SqlAst.ColumnRef rcol) {
            out.add(new SqlAst.ColumnRef[]{lcol, rcol});
            return true;
        }
        return false;
    }

    private static SqlAst.Expression unwrapParens(SqlAst.Expression expr) {
        while (expr instanceof SqlAst.ParenExpr p) expr = p.inner();
        return expr;
    }

    private static String qualifiedName(SqlAst.ColumnRef c) {
        return c.table() != null ? c.table() + "." + c.column() : c.column();
    }

    /**
     * Builds a composite equality key over {@code keys} for a row, folding each component to its
     * canonical form. Returns null if any component is NULL (a NULL join key matches nothing).
     */
    private static String compositeJoinKey(Map<String, String> row, List<String> keys) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            String v = row.get(keys.get(i));
            if (v == null) return null;
            if (i > 0) sb.append('\0');
            sb.append(canonicalKey(v));
        }
        return sb.toString();
    }

    private static List<Map<String, String>> nestedLoopJoin(
            List<Map<String, String>> leftRows,
            List<Map<String, String>> rightRows,
            SqlAst.JoinType joinType,
            SqlAst.Expression onCondition) throws SQLException {

        List<Map<String, String>> result = new ArrayList<>();
        Set<Integer> matchedRight = new HashSet<>();

        for (Map<String, String> left : leftRows) {
            boolean hasMatch = false;
            for (int ri = 0; ri < rightRows.size(); ri++) {
                Map<String, String> right = rightRows.get(ri);
                // Test the ON predicate against a cheap chained view; only allocate the merged
                // LinkedHashMap when the pair actually matches (was allocated for every pair).
                if (evaluateBoolean(onCondition, chainedView(left, right))) {
                    checkRowCap(result.size(), "join result");
                    result.add(mergeRows(left, right));
                    hasMatch = true;
                    matchedRight.add(ri);
                }
            }

            if (!hasMatch && (joinType == SqlAst.JoinType.LEFT || joinType == SqlAst.JoinType.FULL)) {
                checkRowCap(result.size(), "join result");
                Map<String, String> combined = new LinkedHashMap<>(left);
                if (!rightRows.isEmpty()) {
                    for (String key : rightRows.get(0).keySet()) combined.putIfAbsent(key, null);
                }
                result.add(combined);
            }
        }

        if (joinType == SqlAst.JoinType.RIGHT || joinType == SqlAst.JoinType.FULL) {
            for (int ri = 0; ri < rightRows.size(); ri++) {
                if (!matchedRight.contains(ri)) {
                    checkRowCap(result.size(), "join result");
                    Map<String, String> combined = new LinkedHashMap<>();
                    if (!leftRows.isEmpty()) {
                        for (String key : leftRows.get(0).keySet()) combined.put(key, null);
                    }
                    combined.putAll(rightRows.get(ri));
                    result.add(combined);
                }
            }
        }

        return result;
    }

    /**
     * Merges a right row into a copy of the left row for join output. Qualified keys
     * ({@code alias.col}) are unique per table and always carried over. Bare (unqualified) keys
     * use first-wins ({@code putIfAbsent}): when two joined tables share a column name, an
     * unqualified reference resolves to the driving/left (primary) table rather than silently
     * taking whichever table merged last. A column present only on the right is still added
     * (it is absent on the left), so unqualified references to non-overlapping columns work.
     */
    private static Map<String, String> mergeRows(Map<String, String> left, Map<String, String> right) {
        Map<String, String> merged = new LinkedHashMap<>(left);
        for (Map.Entry<String, String> e : right.entrySet()) {
            if (e.getKey().indexOf('.') >= 0) {
                merged.put(e.getKey(), e.getValue());          // qualified: unique, always set
            } else {
                merged.putIfAbsent(e.getKey(), e.getValue());  // unqualified: primary/left wins
            }
        }
        return merged;
    }

    /**
     * A read-only view over two rows that resolves a column key against {@code left} first,
     * then {@code right}. Used to evaluate a join ON predicate without allocating a merged
     * copy for pairs that don't match. Only {@code get}/{@code containsKey} are exercised by
     * expression evaluation; {@code entrySet} is intentionally unsupported.
     */
    private static Map<String, String> chainedView(Map<String, String> left, Map<String, String> right) {
        return new java.util.AbstractMap<>() {
            @Override public String get(Object key) {
                String v = left.get(key);
                return (v != null || left.containsKey(key)) ? v : right.get(key);
            }
            @Override public boolean containsKey(Object key) {
                return left.containsKey(key) || right.containsKey(key);
            }
            @Override public java.util.Set<Entry<String, String>> entrySet() {
                throw new UnsupportedOperationException("chainedView is for predicate lookups only");
            }
        };
    }

    // ═══════════════════════════════════════════════════════════════════
    // Expression evaluation
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Evaluates an expression against a row, returning the result as an Object.
     * Returns String, Number (Double), Boolean, or null.
     */
    static Object evaluateExpression(SqlAst.Expression expr, Map<String, String> row) throws SQLException {
        if (expr instanceof SqlAst.Literal lit) {
            return switch (lit.type()) {
                case STRING -> lit.value();
                case NUMBER -> {
                    Object v = lit.value();
                    if (v instanceof Number n) yield n.doubleValue();
                    yield Double.parseDouble(v.toString());
                }
                case BOOLEAN -> Boolean.parseBoolean(lit.value().toString());
                case NULL -> null;
            };
        }

        if (expr instanceof SqlAst.ColumnRef col) {
            // Handle COUNT(*) special case — ColumnRef(null, "*")
            if ("*".equals(col.column())) return row.get("*");
            String key = col.table() != null ? col.table() + "." + col.column() : col.column();
            return row.get(key);
        }

        if (expr instanceof SqlAst.BinaryExpr bin) {
            return evaluateBinary(bin, row);
        }

        if (expr instanceof SqlAst.UnaryExpr un) {
            if ("NOT".equalsIgnoreCase(un.op())) {
                // Three-valued NOT: NOT UNKNOWN = UNKNOWN (null); otherwise negate. Using
                // toBooleanOrNull also fixes NOT on a non-Boolean truthy value (e.g. a "true"
                // string column), which the old `val instanceof Boolean` branch dropped to null.
                Boolean b = toBooleanOrNull(evaluateExpression(un.operand(), row));
                return b == null ? null : !b;
            }
            if ("-".equals(un.op())) {
                Object val = evaluateExpression(un.operand(), row);
                if (val instanceof Number n) return -n.doubleValue();
                if (val instanceof String s) {
                    try { return -Double.parseDouble(s); } catch (NumberFormatException e) { return null; }
                }
                return null;
            }
            return evaluateExpression(un.operand(), row);
        }

        if (expr instanceof SqlAst.ParenExpr paren) {
            return evaluateExpression(paren.inner(), row);
        }

        if (expr instanceof SqlAst.IsNullExpr isNull) {
            Object val = evaluateExpression(isNull.expr(), row);
            boolean result = (val == null);
            return isNull.not() ? !result : result;
        }

        if (expr instanceof SqlAst.CaseExpr caseExpr) {
            return evaluateCase(caseExpr, row);
        }

        if (expr instanceof SqlAst.CastExpr castExpr) {
            return evaluateCast(castExpr, row);
        }

        if (expr instanceof SqlAst.LikeExpr like) {
            Object val = evaluateExpression(like.expr(), row);
            Object pattern = evaluateExpression(like.pattern(), row);
            if (val == null || pattern == null) return null;
            boolean matches = compileLikePattern(pattern.toString()).matcher(val.toString()).matches();
            return like.not() ? !matches : matches;
        }

        if (expr instanceof SqlAst.InExpr inExpr) {
            Object val = evaluateExpression(inExpr.expr(), row);
            if (val == null) return null;

            // Fast path: a literal-only list (no NULL literal) is constant across rows, so build a
            // membership set once (cached, canonical-number-keyed) and probe it — O(rows) instead
            // of O(rows × listSize) re-evaluations, allocations and comparisons.
            Set<String> litSet = literalInSet(inExpr);
            if (litSet != null) {
                boolean member = litSet.contains(numericKey(val.toString()));
                return inExpr.not() ? !member : member;
            }

            // General path: element-wise three-valued equality (consistent with '=', so 1 matches
            // "1.0"). Track UNKNOWN so x IN (…, NULL) with no match yields UNKNOWN, not FALSE, and
            // NOT IN (…, NULL) therefore yields UNKNOWN, not TRUE.
            boolean sawUnknown = false;
            for (SqlAst.Expression v : inExpr.values()) {
                Object listVal = evaluateExpression(v, row);
                Object eq = evaluateBinaryValues("=", val, listVal);
                if (Boolean.TRUE.equals(eq)) return !inExpr.not();
                if (eq == null) sawUnknown = true;
            }
            if (sawUnknown) return null;
            return inExpr.not();
        }

        if (expr instanceof SqlAst.BetweenExpr bet) {
            Object val = evaluateExpression(bet.expr(), row);
            Object low = evaluateExpression(bet.low(), row);
            Object high = evaluateExpression(bet.high(), row);
            if (val == null || low == null || high == null) return null;
            // Use compareValues (numeric only when both operands are canonical numbers, otherwise
            // lexicographic) so string/date range predicates work instead of coercing every
            // non-numeric operand to 0.0 via toDouble (which made BETWEEN match every row).
            boolean result = compareValues(val, low) >= 0 && compareValues(val, high) <= 0;
            return bet.not() ? !result : result;
        }

        if (expr instanceof SqlAst.FunctionCall func) {
            return evaluateScalarFunction(func, row);
        }

        throw new SQLException("Cannot evaluate expression: " + expr.getClass().getSimpleName());
    }

    private static Object evaluateBinary(SqlAst.BinaryExpr bin, Map<String, String> row) throws SQLException {
        String op = bin.op();

        // Logical operators use Kleene three-valued logic (TRUE / FALSE / UNKNOWN), with UNKNOWN
        // represented as a null Boolean. Short-circuit on the dominating value: a FALSE operand
        // wins AND even when the other side is UNKNOWN, and a TRUE operand wins OR likewise. This
        // matters for negation — WHERE NOT (x = 5) with x NULL must yield UNKNOWN (row excluded),
        // not TRUE, which the old toBoolean-collapsing logic produced.
        if ("AND".equalsIgnoreCase(op)) {
            Boolean l = toBooleanOrNull(evaluateExpression(bin.left(), row));
            if (Boolean.FALSE.equals(l)) return false;                 // FALSE AND _ = FALSE
            Boolean r = toBooleanOrNull(evaluateExpression(bin.right(), row));
            if (Boolean.FALSE.equals(r)) return false;
            if (l == null || r == null) return null;                   // TRUE AND UNKNOWN = UNKNOWN
            return true;
        }
        if ("OR".equalsIgnoreCase(op)) {
            Boolean l = toBooleanOrNull(evaluateExpression(bin.left(), row));
            if (Boolean.TRUE.equals(l)) return true;                   // TRUE OR _ = TRUE
            Boolean r = toBooleanOrNull(evaluateExpression(bin.right(), row));
            if (Boolean.TRUE.equals(r)) return true;
            if (l == null || r == null) return null;                   // FALSE OR UNKNOWN = UNKNOWN
            return false;
        }

        Object left = evaluateExpression(bin.left(), row);
        Object right = evaluateExpression(bin.right(), row);
        return evaluateBinaryValues(op, left, right);
    }

    /**
     * Evaluates a binary operation on two already-evaluated values.
     * Package-private for reuse in GROUP BY HAVING evaluation.
     */
    static Object evaluateBinaryValues(String op, Object left, Object right) throws SQLException {
        // String concatenation
        if ("||".equals(op)) {
            return (left != null ? left.toString() : "") + (right != null ? right.toString() : "");
        }

        // Equality. Two refinements over the naive implementation:
        //  (1) Three-valued logic: any comparison with a NULL operand is UNKNOWN (returned as
        //      null), distinct from FALSE. Kleene AND/OR/NOT and the WHERE/ON/HAVING boundary
        //      (toBoolean maps null -> false) then treat it correctly. NULL = NULL is UNKNOWN.
        //  (2) Numeric coercion only when BOTH operands are *canonical* numbers. The old code
        //      parsed any parseable string as a number, so leading-zero codes like '01234' and
        //      '1234' (zip/account/external ids) compared equal. isCanonicalNumber keeps 1 = 1.0
        //      true while making '01234' = '1234' false.
        if ("=".equals(op)) {
            if (left == null || right == null) return null;
            String ls = left.toString(), rs = right.toString();
            if (isCanonicalNumber(ls) && isCanonicalNumber(rs)) {
                return Double.parseDouble(ls) == Double.parseDouble(rs);
            }
            return ls.equals(rs);
        }
        if ("<>".equals(op) || "!=".equals(op)) {
            if (left == null || right == null) return null;
            String ls = left.toString(), rs = right.toString();
            if (isCanonicalNumber(ls) && isCanonicalNumber(rs)) {
                return Double.parseDouble(ls) != Double.parseDouble(rs);
            }
            return !ls.equals(rs);
        }

        // Ordering comparisons — UNKNOWN when either operand is NULL. Use compareValues (numeric
        // only when BOTH operands are canonical numbers, otherwise lexicographic) rather than
        // toDouble, which returned 0 for any non-numeric string and thus made every date/string
        // range comparison degenerate to 0-vs-0. This also keeps WHERE consistent with ORDER BY.
        if ("<".equals(op) || ">".equals(op) || "<=".equals(op) || ">=".equals(op)) {
            if (left == null || right == null) return null;
            int c = compareValues(left, right);
            return switch (op) {
                case "<" -> c < 0;
                case ">" -> c > 0;
                case "<=" -> c <= 0;
                case ">=" -> c >= 0;
                default -> false;
            };
        }

        // Arithmetic
        if ("+".equals(op) || "-".equals(op) || "*".equals(op) || "/".equals(op)) {
            if (left == null || right == null) return null;
            double ld = toDouble(left), rd = toDouble(right);
            return switch (op) {
                case "+" -> ld + rd;
                case "-" -> ld - rd;
                case "*" -> ld * rd;
                case "/" -> rd != 0 ? ld / rd : null;
                default -> null;
            };
        }

        throw new SQLException("Unknown binary operator: " + op);
    }

    private static Object evaluateCase(SqlAst.CaseExpr caseExpr, Map<String, String> row) throws SQLException {
        if (caseExpr.operand() != null) {
            // Simple CASE: CASE expr WHEN val1 THEN result1 ...
            Object operand = evaluateExpression(caseExpr.operand(), row);
            for (SqlAst.WhenClause when : caseExpr.whens()) {
                Object whenVal = evaluateExpression(when.condition(), row);
                // Simple CASE matches via '=' semantics: canonical-number aware (so WHEN 1 matches
                // "1"), and NULL never matches (NULL = NULL is UNKNOWN, not a match).
                if (Boolean.TRUE.equals(evaluateBinaryValues("=", operand, whenVal))) {
                    return evaluateExpression(when.result(), row);
                }
            }
        } else {
            // Searched CASE: CASE WHEN condition1 THEN result1 ...
            for (SqlAst.WhenClause when : caseExpr.whens()) {
                if (toBoolean(evaluateExpression(when.condition(), row))) {
                    return evaluateExpression(when.result(), row);
                }
            }
        }
        // ELSE
        if (caseExpr.elseExpr() != null) {
            return evaluateExpression(caseExpr.elseExpr(), row);
        }
        return null;
    }

    private static Object evaluateCast(SqlAst.CastExpr castExpr, Map<String, String> row) throws SQLException {
        return castValue(evaluateExpression(castExpr.expr(), row), castExpr.targetType());
    }

    /** Applies a CAST to an already-evaluated value (shared by row and group-aggregate contexts). */
    static Object castValue(Object val, String targetType) {
        if (val == null) return null;
        return switch (targetType.toUpperCase()) {
            // Truncate via long, not int: a 32-bit (int) cast overflows/wraps for values
            // outside ±2.1e9 (common for currency/number fields), silently corrupting them.
            case "INTEGER", "INT" -> (double) ((long) toDouble(val));
            case "DOUBLE", "FLOAT", "DECIMAL", "NUMERIC" -> toDouble(val);
            case "VARCHAR", "CHAR", "STRING", "TEXT" -> val.toString();
            case "BOOLEAN" -> toBoolean(val);
            default -> val.toString();
        };
    }

    /**
     * Evaluates a scalar function (non-aggregate) in row context.
     */
    private static Object evaluateScalarFunction(SqlAst.FunctionCall func, Map<String, String> row) throws SQLException {
        String name = func.name().toUpperCase();

        if ("COALESCE".equals(name)) {
            for (SqlAst.Expression arg : func.args()) {
                Object val = evaluateExpression(arg, row);
                if (val != null) return val;
            }
            return null;
        }

        if ("NULLIF".equals(name) && func.args().size() == 2) {
            Object a = evaluateExpression(func.args().get(0), row);
            Object b = evaluateExpression(func.args().get(1), row);
            // Match via '=' semantics (canonical-number aware; NULL never matches) so NULLIF(x, 0)
            // with x="0" nullifies, and NULLIF(NULL, NULL) returns NULL (a) rather than matching.
            if (Boolean.TRUE.equals(evaluateBinaryValues("=", a, b))) return null;
            return a;
        }

        // For aggregate functions being evaluated per-row (outside GROUP BY context),
        // return the row's value for the argument column
        if (isAggregate(name) && !func.args().isEmpty()) {
            return evaluateExpression(func.args().get(0), row);
        }

        throw new SQLException("Unknown function: " + func.name());
    }

    // ═══════════════════════════════════════════════════════════════════
    // Boolean evaluation helper
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Evaluates an expression and coerces the result to boolean.
     */
    static boolean evaluateBoolean(SqlAst.Expression expr, Map<String, String> row) throws SQLException {
        return toBoolean(evaluateExpression(expr, row));
    }

    static boolean toBoolean(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0;
        return Boolean.parseBoolean(val.toString());
    }

    /**
     * Three-valued truthiness: returns {@code null} for SQL UNKNOWN (a null value), otherwise
     * the Boolean truth value. Used by the Kleene AND/OR/NOT evaluation; the WHERE/ON/HAVING
     * boundary instead uses {@link #toBoolean} which collapses UNKNOWN to false.
     */
    static Boolean toBooleanOrNull(Object val) {
        if (val == null) return null;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0;
        return Boolean.parseBoolean(val.toString());
    }

    /**
     * True when {@code s} is a number in <em>canonical</em> form, i.e. one where the textual
     * representation carries no information beyond its numeric value. Used to decide whether two
     * string operands may be compared numerically rather than as text.
     * <p>
     * Canonical means: parses as a double, no surrounding whitespace, no scientific notation,
     * and no redundant leading zeros (so {@code "0"} and {@code "0.5"} are canonical but
     * {@code "01234"} is not). This keeps {@code 1 = 1.0} true while preventing leading-zero
     * codes such as zip codes, account numbers, and external ids ({@code "01234" = "1234"}) from
     * being treated as equal numbers.
     */
    static boolean isCanonicalNumber(String s) {
        if (s == null || s.isEmpty()) return false;
        int i = 0, n = s.length();
        if (s.charAt(i) == '-' || s.charAt(i) == '+') i++;
        int intStart = i, intDigits = 0;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; intDigits++; }
        int fracDigits = 0;
        if (i < n && s.charAt(i) == '.') {
            i++;
            while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; fracDigits++; }
        }
        // Anything left over means whitespace, scientific notation, a type suffix (1d), hex,
        // Infinity/NaN, or other non-canonical text — all of which Double.parseDouble would
        // otherwise accept. A strict scan keeps this method intentionally narrow.
        if (i != n) return false;
        if (intDigits == 0 && fracDigits == 0) return false;          // no digits (e.g. "-", ".")
        if (intDigits > 1 && s.charAt(intStart) == '0') return false; // redundant leading zero "01234"
        return true;
    }

    /**
     * The canonical string key for a value, consistent with equality semantics: a canonical
     * number folds to its numeric form (so '1', '1.0' and '+1' share a key, and '-0' keys the
     * same as '0'), while everything else — including leading-zero codes like '01234' — keys as
     * its own text. Used by every value-identity operation (hash-join keys, DISTINCT, GROUP BY,
     * DISTINCT aggregates) so they all agree with {@link #evaluateBinaryValues} equality.
     */
    static String numericKey(String s) {
        if (s != null && isCanonicalNumber(s)) {
            // +0.0 normalises -0.0 to 0.0 so '-0' and '0' (which compare equal) share a key.
            return Double.toString(Double.parseDouble(s) + 0.0);
        }
        return s;
    }

    static double toDouble(Object val) {
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException e) { return 0; }
        }
        return 0;
    }

    /**
     * Bounded cache of membership sets for literal-only IN lists, keyed by the {@link SqlAst.InExpr}
     * node (records compare structurally, so identical IN lists share an entry). Bounded like the
     * LIKE cache so a stream of distinct literal IN lists cannot leak memory for the JVM lifetime.
     */
    private static final int IN_SET_CACHE_MAX = 512;
    private static final Map<SqlAst.InExpr, Set<String>> IN_SET_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<SqlAst.InExpr, Set<String>> eldest) {
                    return size() > IN_SET_CACHE_MAX;
                }
            });

    /**
     * Returns a canonical-key membership set for an IN list whose elements are all non-NULL
     * literals (constant across rows), or {@code null} if the list contains a non-literal or a NULL
     * literal (in which case the caller must use the general three-valued element-wise path).
     */
    private static Set<String> literalInSet(SqlAst.InExpr in) throws SQLException {
        for (SqlAst.Expression v : in.values()) {
            if (!(v instanceof SqlAst.Literal lit) || lit.type() == SqlAst.LiteralType.NULL) return null;
        }
        Set<String> set = IN_SET_CACHE.get(in);
        if (set == null) {
            set = new HashSet<>();
            for (SqlAst.Expression v : in.values()) {
                Object lv = evaluateExpression(v, Collections.emptyMap());
                if (lv != null) set.add(numericKey(lv.toString()));
            }
            IN_SET_CACHE.put(in, set);
        }
        return set;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Row filtering
    // ═══════════════════════════════════════════════════════════════════

    private List<Map<String, String>> filterRows(List<Map<String, String>> rows, SqlAst.Expression where) throws SQLException {
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            if (evaluateBoolean(where, row)) {
                result.add(row);
            }
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // Projection (SELECT list evaluation)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Resolves output column names from the SELECT items.
     */
    static List<String> resolveOutputColumnNames(List<SqlAst.SelectItem> items) {
        List<String> names = new ArrayList<>();
        int exprIdx = 0;
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.ExpressionItem ei) {
                if (ei.alias() != null) {
                    names.add(ei.alias());
                } else if (ei.expr() instanceof SqlAst.ColumnRef col) {
                    names.add(col.table() != null ? col.table() + "." + col.column() : col.column());
                } else if (ei.expr() instanceof SqlAst.FunctionCall func) {
                    // e.g., COUNT(Id) → "COUNT(Id)"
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
     * Projects rows to the output columns by evaluating each SELECT expression.
     */
    private List<Map<String, String>> projectRows(
            List<Map<String, String>> rows,
            List<SqlAst.SelectItem> items,
            List<String> outputNames) throws SQLException {
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            Map<String, String> projected = new LinkedHashMap<>();
            int nameIdx = 0;
            for (SqlAst.SelectItem item : items) {
                if (item instanceof SqlAst.ExpressionItem ei) {
                    Object val = evaluateExpression(ei.expr(), row);
                    String name = nameIdx < outputNames.size() ? outputNames.get(nameIdx) : "expr" + nameIdx;
                    projected.put(name, val != null ? formatValue(val) : null);
                    nameIdx++;
                }
            }
            result.add(projected);
        }
        return result;
    }

    /**
     * Projects rows when the SELECT list contains a wildcard ({@code *} or {@code alias.*}).
     * {@code AllColumns} emits every unqualified (bare) column in the row; {@code alias.*} emits
     * that table's {@code alias.col} columns under their bare names; regular expression items are
     * evaluated as in {@link #projectRows}. The resulting ordered column names are appended to
     * {@code outNames} (derived from the data so {@code SELECT *} reflects the real fields).
     */
    private List<Map<String, String>> projectWildcard(
            List<Map<String, String>> rows,
            List<SqlAst.SelectItem> items,
            List<String> outNames) throws SQLException {

        // First pass: derive the ordered output column names from the data + select items.
        LinkedHashSet<String> names = new LinkedHashSet<>();
        int exprIdx = 0;
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.AllColumns) {
                for (Map<String, String> r : rows)
                    for (String k : r.keySet()) if (k.indexOf('.') < 0) names.add(k);
            } else if (item instanceof SqlAst.TableAllColumns tac) {
                // Emit qualified names (alias.col) so overlapping columns across two table
                // wildcards (e.g. SELECT a.*, c.* where both have Id) don't collide into one.
                String prefix = tac.table() + ".";
                for (Map<String, String> r : rows)
                    for (String k : r.keySet()) if (k.startsWith(prefix)) names.add(k);
            } else if (item instanceof SqlAst.ExpressionItem ei) {
                if (ei.alias() != null) names.add(ei.alias());
                else if (ei.expr() instanceof SqlAst.ColumnRef col)
                    names.add(col.table() != null ? col.table() + "." + col.column() : col.column());
                else names.add("expr" + (exprIdx++));
            }
        }
        outNames.addAll(names);

        // Second pass: project each row to those names.
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            Map<String, String> projected = new LinkedHashMap<>();
            int ei2 = 0;
            for (SqlAst.SelectItem item : items) {
                if (item instanceof SqlAst.AllColumns) {
                    for (String k : row.keySet()) if (k.indexOf('.') < 0) projected.put(k, row.get(k));
                } else if (item instanceof SqlAst.TableAllColumns tac) {
                    String prefix = tac.table() + ".";
                    for (String k : row.keySet())
                        if (k.startsWith(prefix)) projected.put(k, row.get(k));
                } else if (item instanceof SqlAst.ExpressionItem ei) {
                    Object val = evaluateExpression(ei.expr(), row);
                    String name = ei.alias() != null ? ei.alias()
                            : (ei.expr() instanceof SqlAst.ColumnRef col
                                ? (col.table() != null ? col.table() + "." + col.column() : col.column())
                                : "expr" + (ei2++));
                    projected.put(name, val != null ? formatValue(val) : null);
                }
            }
            result.add(projected);
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // DISTINCT
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Removes duplicate rows based on the given column names.
     */
    static List<Map<String, String>> removeDuplicates(List<Map<String, String>> rows, List<String> columns) {
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, String>> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            String key = rowKey(row, columns);
            if (seen.add(key)) {
                result.add(row);
            }
        }
        return result;
    }

    static String rowKey(Map<String, String> row, List<String> columns) {
        StringBuilder key = new StringBuilder();
        for (String col : columns) {
            if (key.length() > 0) key.append("\0");
            String val = row.get(col);
            key.append(val != null ? numericKey(val) : "\1NULL");
        }
        return key.toString();
    }

    // ═══════════════════════════════════════════════════════════════════
    // ORDER BY
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Sorts rows by the ORDER BY items using decorate-sort-undecorate: each item's key is evaluated
     * exactly ONCE per row up front, rather than re-walking the expression AST twice on every one of
     * the O(n log n) comparisons.
     *
     * @param aliasExprs  in source mode, maps a SELECT alias to its underlying expression so
     *                    {@code ORDER BY <alias>} sorts by the source expression (null in output mode)
     * @param outputMode  true when sorting already-projected output rows (GROUP BY/aggregate): an
     *                    aggregate/column ORDER BY item resolves to its formatted output column name
     */
    private void sortRows(List<Map<String, String>> rows, List<SqlAst.OrderByItem> orderBy,
                          Map<String, SqlAst.Expression> aliasExprs, boolean outputMode) throws SQLException {
        final int n = orderBy.size();
        List<Object[]> decorated = new ArrayList<>(rows.size());
        for (Map<String, String> row : rows) {
            Object[] keys = new Object[n];
            for (int k = 0; k < n; k++) {
                keys[k] = sortKey(orderBy.get(k).expr(), row, aliasExprs, outputMode);
            }
            decorated.add(new Object[]{keys, row});
        }
        decorated.sort((da, db) -> {
            Object[] ka = (Object[]) da[0];
            Object[] kb = (Object[]) db[0];
            for (int k = 0; k < n; k++) {
                SqlAst.OrderByItem item = orderBy.get(k);
                Object va = ka[k], vb = kb[k];
                if (va == null && vb == null) continue;
                if (va == null) return item.nullOrder() == SqlAst.NullOrder.FIRST ? -1 : 1;
                if (vb == null) return item.nullOrder() == SqlAst.NullOrder.FIRST ? 1 : -1;
                int cmp = compareValues(va, vb);
                if (cmp != 0) return item.ascending() ? cmp : -cmp;
            }
            return 0;
        });
        for (int i = 0; i < decorated.size(); i++) {
            @SuppressWarnings("unchecked")
            Map<String, String> r = (Map<String, String>) decorated.get(i)[1];
            rows.set(i, r);
        }
    }

    /** Resolves the sort value for one ORDER BY expression against a row (see {@link #sortRows}). */
    private static Object sortKey(SqlAst.Expression expr, Map<String, String> row,
                                  Map<String, SqlAst.Expression> aliasExprs, boolean outputMode) throws SQLException {
        if (outputMode) {
            // Match aggregates / columns to their formatted output column name first (e.g. an
            // ORDER BY COUNT(*) item looks up the "COUNT(*)" column produced by aggregation),
            // falling back to direct evaluation only when the name is not an output column.
            String name = outputColumnName(expr);
            if (name != null && row.containsKey(name)) return row.get(name);
            return evaluateExpression(expr, row);
        }
        if (expr instanceof SqlAst.ColumnRef c && c.table() == null
                && aliasExprs != null && aliasExprs.containsKey(c.column())) {
            return evaluateExpression(aliasExprs.get(c.column()), row);
        }
        return evaluateExpression(expr, row);
    }

    /** The output column name an ORDER BY expression would map to, or null if it has none. */
    private static String outputColumnName(SqlAst.Expression expr) {
        if (expr instanceof SqlAst.FunctionCall f) return formatFunctionName(f);
        if (expr instanceof SqlAst.ColumnRef c) {
            return c.table() != null ? c.table() + "." + c.column() : c.column();
        }
        return null;
    }

    static int compareValues(Object a, Object b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;

        // Numeric ordering only when both are canonical numbers; otherwise lexicographic. This
        // keeps ORDER BY consistent with equality (see isCanonicalNumber) so leading-zero codes
        // sort as text rather than collapsing '01234' and '1234' to the same numeric rank.
        String as = a.toString(), bs = b.toString();
        if (isCanonicalNumber(as) && isCanonicalNumber(bs)) {
            return Double.compare(Double.parseDouble(as), Double.parseDouble(bs));
        }
        return as.compareTo(bs);
    }

    // ═══════════════════════════════════════════════════════════════════
    // GROUP BY + Aggregation
    // ═══════════════════════════════════════════════════════════════════

    private List<Map<String, String>> applyGroupBy(
            List<Map<String, String>> rows,
            SqlAst.SelectStatement sel,
            List<String> outputNames) throws SQLException {

        List<SqlAst.Expression> groupByExprs = sel.groupBy();

        // Group rows by key
        Map<String, List<Map<String, String>>> groups = new LinkedHashMap<>();
        for (Map<String, String> row : rows) {
            String key = computeGroupKey(row, groupByExprs);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }

        // Compute output for each group
        List<Map<String, String>> result = new ArrayList<>();
        for (List<Map<String, String>> groupRows : groups.values()) {
            Map<String, String> outputRow = new LinkedHashMap<>();
            int nameIdx = 0;

            for (SqlAst.SelectItem item : sel.columns()) {
                if (item instanceof SqlAst.ExpressionItem ei) {
                    Object val = evaluateGroupExpression(ei.expr(), groupRows);
                    String name = nameIdx < outputNames.size() ? outputNames.get(nameIdx) : "expr" + nameIdx;
                    outputRow.put(name, val != null ? formatValue(val) : null);
                    nameIdx++;
                }
            }

            // HAVING filter
            if (sel.having() != null) {
                Object havingResult = evaluateGroupExpression(sel.having(), groupRows);
                if (!toBoolean(havingResult)) continue;
            }

            result.add(outputRow);
        }

        return result;
    }

    /**
     * Evaluates an expression in aggregate context (for GROUP BY).
     * Aggregate functions operate on the entire group; other expressions use the first row.
     */
    private Object evaluateGroupExpression(SqlAst.Expression expr, List<Map<String, String>> group) throws SQLException {
        if (expr instanceof SqlAst.FunctionCall func && isAggregate(func.name().toUpperCase())) {
            return computeAggregate(func, group);
        }

        // No aggregate anywhere in this subtree: evaluate it directly against the first row (the
        // GROUP BY columns are constant across the group, so the first row is representative).
        if (!exprHasAggregate(expr)) {
            return group.isEmpty() ? null : evaluateExpression(expr, group.get(0));
        }

        // Aggregate nested inside a wrapper (COALESCE(SUM(x),0), -SUM(x), CASE/CAST/IS NULL over an
        // aggregate, HAVING NOT(COUNT(*)>5), ...): recurse so the aggregate is computed over the
        // whole group, then re-apply the wrapper's own semantics to the computed value(s). The
        // previous code only recursed into BinaryExpr/ParenExpr and evaluated every other wrapper
        // against the first row, unwrapping the aggregate to a single raw cell value.
        if (expr instanceof SqlAst.ParenExpr paren) {
            return evaluateGroupExpression(paren.inner(), group);
        }
        if (expr instanceof SqlAst.BinaryExpr bin) {
            String op = bin.op();
            if ("AND".equalsIgnoreCase(op) || "OR".equalsIgnoreCase(op)) {
                Boolean l = toBooleanOrNull(evaluateGroupExpression(bin.left(), group));
                Boolean r = toBooleanOrNull(evaluateGroupExpression(bin.right(), group));
                if ("AND".equalsIgnoreCase(op)) {
                    if (Boolean.FALSE.equals(l) || Boolean.FALSE.equals(r)) return false;
                    if (l == null || r == null) return null;
                    return true;
                }
                if (Boolean.TRUE.equals(l) || Boolean.TRUE.equals(r)) return true;
                if (l == null || r == null) return null;
                return false;
            }
            return evaluateBinaryValues(op, evaluateGroupExpression(bin.left(), group),
                    evaluateGroupExpression(bin.right(), group));
        }
        if (expr instanceof SqlAst.UnaryExpr un) {
            Object v = evaluateGroupExpression(un.operand(), group);
            if ("NOT".equalsIgnoreCase(un.op())) {
                Boolean b = toBooleanOrNull(v);
                return b == null ? null : !b;
            }
            if ("-".equals(un.op())) {
                if (v instanceof Number num) return -num.doubleValue();
                if (v instanceof String s) {
                    try { return -Double.parseDouble(s); } catch (NumberFormatException e) { return null; }
                }
                return null;
            }
            return v;
        }
        if (expr instanceof SqlAst.CastExpr cast) {
            return castValue(evaluateGroupExpression(cast.expr(), group), cast.targetType());
        }
        if (expr instanceof SqlAst.IsNullExpr isNull) {
            boolean result = evaluateGroupExpression(isNull.expr(), group) == null;
            return isNull.not() ? !result : result;
        }
        if (expr instanceof SqlAst.BetweenExpr bet) {
            Object v = evaluateGroupExpression(bet.expr(), group);
            Object lo = evaluateGroupExpression(bet.low(), group);
            Object hi = evaluateGroupExpression(bet.high(), group);
            if (v == null || lo == null || hi == null) return null;
            boolean result = compareValues(v, lo) >= 0 && compareValues(v, hi) <= 0;
            return bet.not() ? !result : result;
        }
        if (expr instanceof SqlAst.InExpr in) {
            Object v = evaluateGroupExpression(in.expr(), group);
            if (v == null) return null;
            boolean sawUnknown = false;
            for (SqlAst.Expression el : in.values()) {
                Object eq = evaluateBinaryValues("=", v, evaluateGroupExpression(el, group));
                if (Boolean.TRUE.equals(eq)) return !in.not();
                if (eq == null) sawUnknown = true;
            }
            if (sawUnknown) return null;
            return in.not();
        }
        if (expr instanceof SqlAst.LikeExpr like) {
            Object v = evaluateGroupExpression(like.expr(), group);
            Object pat = evaluateGroupExpression(like.pattern(), group);
            if (v == null || pat == null) return null;
            boolean matches = compileLikePattern(pat.toString()).matcher(v.toString()).matches();
            return like.not() ? !matches : matches;
        }
        if (expr instanceof SqlAst.CaseExpr caseExpr) {
            return evaluateGroupCase(caseExpr, group);
        }
        if (expr instanceof SqlAst.FunctionCall func) {
            String name = func.name().toUpperCase();
            if ("COALESCE".equals(name)) {
                for (SqlAst.Expression arg : func.args()) {
                    Object v = evaluateGroupExpression(arg, group);
                    if (v != null) return v;
                }
                return null;
            }
            if ("NULLIF".equals(name) && func.args().size() == 2) {
                Object a = evaluateGroupExpression(func.args().get(0), group);
                Object b = evaluateGroupExpression(func.args().get(1), group);
                if (Boolean.TRUE.equals(evaluateBinaryValues("=", a, b))) return null;
                return a;
            }
        }

        // Fallback: evaluate against the first row.
        return group.isEmpty() ? null : evaluateExpression(expr, group.get(0));
    }

    /** CASE evaluation in group-aggregate context (aggregates in operands/whens/else see the group). */
    private Object evaluateGroupCase(SqlAst.CaseExpr caseExpr, List<Map<String, String>> group) throws SQLException {
        if (caseExpr.operand() != null) {
            Object operand = evaluateGroupExpression(caseExpr.operand(), group);
            for (SqlAst.WhenClause when : caseExpr.whens()) {
                Object whenVal = evaluateGroupExpression(when.condition(), group);
                if (Boolean.TRUE.equals(evaluateBinaryValues("=", operand, whenVal))) {
                    return evaluateGroupExpression(when.result(), group);
                }
            }
        } else {
            for (SqlAst.WhenClause when : caseExpr.whens()) {
                if (toBoolean(evaluateGroupExpression(when.condition(), group))) {
                    return evaluateGroupExpression(when.result(), group);
                }
            }
        }
        if (caseExpr.elseExpr() != null) {
            return evaluateGroupExpression(caseExpr.elseExpr(), group);
        }
        return null;
    }

    /** Aggregates the entire row set as one group, producing exactly one output row (M14). */
    private List<Map<String, String>> aggregateWholeSet(
            List<Map<String, String>> rows, SqlAst.SelectStatement sel, List<String> outputNames)
            throws SQLException {
        // HAVING on the single group: if it fails, no rows.
        if (sel.having() != null && !toBoolean(evaluateGroupExpression(sel.having(), rows))) {
            return new ArrayList<>();
        }
        Map<String, String> outputRow = new LinkedHashMap<>();
        int nameIdx = 0;
        for (SqlAst.SelectItem item : sel.columns()) {
            if (item instanceof SqlAst.ExpressionItem ei) {
                Object val = evaluateGroupExpression(ei.expr(), rows);
                String name = nameIdx < outputNames.size() ? outputNames.get(nameIdx) : "expr" + nameIdx;
                outputRow.put(name, val != null ? formatValue(val) : null);
                nameIdx++;
            }
        }
        List<Map<String, String>> result = new ArrayList<>();
        result.add(outputRow);
        return result;
    }

    /** True if any SELECT item contains an aggregate function (COUNT/SUM/AVG/MIN/MAX). */
    private static boolean selectHasAggregate(SqlAst.SelectStatement sel) {
        for (SqlAst.SelectItem item : sel.columns()) {
            if (item instanceof SqlAst.ExpressionItem ei && exprHasAggregate(ei.expr())) return true;
        }
        return false;
    }

    private static boolean exprHasAggregate(SqlAst.Expression expr) {
        if (expr instanceof SqlAst.FunctionCall f) {
            if (isAggregate(f.name().toUpperCase())) return true;
            for (SqlAst.Expression a : f.args()) if (exprHasAggregate(a)) return true;
            return false;
        }
        if (expr instanceof SqlAst.BinaryExpr b) return exprHasAggregate(b.left()) || exprHasAggregate(b.right());
        if (expr instanceof SqlAst.ParenExpr p) return exprHasAggregate(p.inner());
        if (expr instanceof SqlAst.UnaryExpr u) return exprHasAggregate(u.operand());
        if (expr instanceof SqlAst.CastExpr c) return exprHasAggregate(c.expr());
        if (expr instanceof SqlAst.IsNullExpr n) return exprHasAggregate(n.expr());
        if (expr instanceof SqlAst.BetweenExpr bt)
            return exprHasAggregate(bt.expr()) || exprHasAggregate(bt.low()) || exprHasAggregate(bt.high());
        if (expr instanceof SqlAst.InExpr in) {
            if (exprHasAggregate(in.expr())) return true;
            for (SqlAst.Expression v : in.values()) if (exprHasAggregate(v)) return true;
            return false;
        }
        if (expr instanceof SqlAst.LikeExpr lk) return exprHasAggregate(lk.expr()) || exprHasAggregate(lk.pattern());
        if (expr instanceof SqlAst.CaseExpr ce) {
            if (ce.operand() != null && exprHasAggregate(ce.operand())) return true;
            for (SqlAst.WhenClause w : ce.whens()) {
                if (exprHasAggregate(w.condition()) || exprHasAggregate(w.result())) return true;
            }
            return ce.elseExpr() != null && exprHasAggregate(ce.elseExpr());
        }
        return false;
    }

    private static boolean isAggregate(String name) {
        return "COUNT".equals(name) || "SUM".equals(name) || "AVG".equals(name)
                || "MIN".equals(name) || "MAX".equals(name);
    }

    private Object computeAggregate(SqlAst.FunctionCall func, List<Map<String, String>> group) throws SQLException {
        String name = func.name().toUpperCase();
        List<SqlAst.Expression> args = func.args();

        // COUNT(DISTINCT col) / SUM(DISTINCT col) / AVG(DISTINCT col): reduce the group to one
        // row per distinct non-null argument value first. Previously func.distinct() was ignored,
        // so COUNT(DISTINCT x) counted all non-null values and SUM/AVG double-counted duplicates.
        if (func.distinct() && !args.isEmpty()) {
            boolean isCountStar = args.size() == 1
                    && args.get(0) instanceof SqlAst.ColumnRef c && "*".equals(c.column());
            if (!isCountStar) {
                group = distinctByArgument(group, args.get(0));
            }
        }

        if ("COUNT".equals(name)) {
            // COUNT(*) or COUNT() — count all rows
            if (args.isEmpty()) return (double) group.size();
            // COUNT(*) via ColumnRef(null, "*")
            if (args.size() == 1 && args.get(0) instanceof SqlAst.ColumnRef col && "*".equals(col.column())) {
                return (double) group.size();
            }
            // COUNT(column) — count non-null values
            long count = 0;
            for (Map<String, String> row : group) {
                Object val = evaluateExpression(args.get(0), row);
                if (val != null) count++;
            }
            return (double) count;
        }

        if ("SUM".equals(name) && !args.isEmpty()) {
            double sum = 0;
            boolean sawValue = false;
            for (Map<String, String> row : group) {
                Object val = evaluateExpression(args.get(0), row);
                if (val != null) { sum += toDouble(val); sawValue = true; }
            }
            // SQL: SUM over an empty set or an all-NULL group is NULL, not 0 (mirrors AVG below).
            return sawValue ? sum : null;
        }

        if ("AVG".equals(name) && !args.isEmpty()) {
            double sum = 0;
            int count = 0;
            for (Map<String, String> row : group) {
                Object val = evaluateExpression(args.get(0), row);
                if (val != null) { sum += toDouble(val); count++; }
            }
            return count > 0 ? sum / count : null;
        }

        if ("MIN".equals(name) && !args.isEmpty()) {
            Object min = null;
            for (Map<String, String> row : group) {
                Object val = evaluateExpression(args.get(0), row);
                if (val != null && (min == null || compareValues(val, min) < 0)) min = val;
            }
            return min;
        }

        if ("MAX".equals(name) && !args.isEmpty()) {
            Object max = null;
            for (Map<String, String> row : group) {
                Object val = evaluateExpression(args.get(0), row);
                if (val != null && (max == null || compareValues(val, max) > 0)) max = val;
            }
            return max;
        }

        return null;
    }

    /** Keeps one row per distinct non-null value of {@code arg} (NULLs excluded, as DISTINCT aggregates require). */
    private List<Map<String, String>> distinctByArgument(
            List<Map<String, String>> group, SqlAst.Expression arg) throws SQLException {
        List<Map<String, String>> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, String> row : group) {
            Object val = evaluateExpression(arg, row);
            if (val == null) continue;
            // 1 and 1.0 are the same value; but only fold canonical numbers so DISTINCT counts
            // leading-zero codes ('01234' vs '1234') as distinct, consistent with equality.
            String key = numericKey(val.toString());
            if (seen.add(key)) result.add(row);
        }
        return result;
    }

    private String computeGroupKey(Map<String, String> row, List<SqlAst.Expression> groupByExprs) throws SQLException {
        StringBuilder key = new StringBuilder();
        for (SqlAst.Expression expr : groupByExprs) {
            if (key.length() > 0) key.append("\0");
            Object val = evaluateExpression(expr, row);
            key.append(val != null ? numericKey(val.toString()) : "\1NULL");
        }
        return key.toString();
    }

    // ═══════════════════════════════════════════════════════════════════
    // Column reference collection (for JOIN optimization)
    // ═══════════════════════════════════════════════════════════════════

    private Map<String, Set<String>> collectColumnsPerAlias(SqlAst.SelectStatement sel, Map<String, String> aliasMap) {
        Map<String, Set<String>> result = new HashMap<>();
        String defaultAlias = aliasMap.keySet().iterator().next();

        collectFromSelectItems(sel.columns(), result, defaultAlias);
        if (sel.where() != null) collectFromExpression(sel.where(), result, defaultAlias);
        if (sel.having() != null) collectFromExpression(sel.having(), result, defaultAlias);
        if (sel.orderBy() != null) {
            for (SqlAst.OrderByItem item : sel.orderBy()) collectFromExpression(item.expr(), result, defaultAlias);
        }
        if (sel.groupBy() != null) {
            for (SqlAst.Expression expr : sel.groupBy()) collectFromExpression(expr, result, defaultAlias);
        }
        if (sel.from() != null) {
            for (SqlAst.JoinClause join : sel.from().joins()) {
                if (join.on() != null) collectFromExpression(join.on(), result, defaultAlias);
            }
        }

        return result;
    }

    private void collectFromSelectItems(List<SqlAst.SelectItem> items, Map<String, Set<String>> result, String defaultAlias) {
        for (SqlAst.SelectItem item : items) {
            if (item instanceof SqlAst.ExpressionItem ei) {
                collectFromExpression(ei.expr(), result, defaultAlias);
            }
        }
    }

    private void collectFromExpression(SqlAst.Expression expr, Map<String, Set<String>> result, String defaultAlias) {
        // Alias-aware column collection (JOIN column pruning): group each referenced column under
        // its qualifying alias, or the default (driving) alias when unqualified. The '*' pseudo-
        // column is skipped here (it cannot be requested as a literal SOQL field).
        ExpressionWalker.forEachColumnRef(expr, col -> {
            if (!"*".equals(col.column())) {
                String alias = col.table() != null ? col.table() : defaultAlias;
                result.computeIfAbsent(alias, k -> new LinkedHashSet<>()).add(col.column());
            }
        });
    }

    // ═══════════════════════════════════════════════════════════════════
    // Fetch base data (non-JOIN queries needing client-side)
    // ═══════════════════════════════════════════════════════════════════

    private List<Map<String, String>> fetchBaseData(SqlAst.SelectStatement sel) throws SQLException {
        String tableName = sel.from() != null ? sel.from().primary().table() : null;
        if (tableName == null) throw new SQLException("No FROM clause in query");

        // Collect all column names referenced in the query
        Set<String> neededColumns = new LinkedHashSet<>();
        collectColumnNames(sel, neededColumns);
        neededColumns.remove("*"); // can't query * as literal column name

        // SELECT * (or table.*) on the client-side path: expand the wildcard to the real field
        // list via the describe-backed expander, rather than silently fetching only Id (which
        // dropped every other column). Falls back to Id-only when no expander is wired.
        if (containsWildcard(sel.columns()) && fieldExpander != null) {
            neededColumns.addAll(fieldExpander.expandWildcard(tableName));
        }

        if (neededColumns.isEmpty()) neededColumns.add("Id");

        // No hard SOQL LIMIT — drain the paginating ResultSet so client-side operators
        // (DISTINCT, GROUP BY, CASE, subqueries, ...) see every row. The old `LIMIT 2000`
        // silently truncated, producing wrong results. MAX_CLIENT_SIDE_ROWS bounds memory.
        //
        // WHERE pushdown: the client-side path is frequently entered because of the SELECT list
        // alone (CASE/CAST/||/DISTINCT) while the WHERE is fully SOQL-translatable. Fetching the
        // whole table and discarding almost all of it client-side is the dominant cost (and trips
        // the row cap on large objects). So try to translate the WHERE to SOQL and push it into the
        // fetch; filterRows in executeSelect still runs as a backstop for anything not pushed.
        String soql = pushdownFetchSoql(sel, tableName, neededColumns);
        List<Map<String, String>> rows = new ArrayList<>();
        try (ResultSet rs = soqlRunner.run(soql)) {
            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();
            List<String> colNames = new ArrayList<>();
            for (int i = 1; i <= colCount; i++) colNames.add(meta.getColumnName(i));

            while (rs.next()) {
                checkRowCap(rows.size(), tableName);
                Map<String, String> row = new LinkedHashMap<>();
                for (String col : colNames) row.put(col, rs.getString(col));
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Builds the fetch SOQL for a single-table client-side query, pushing the WHERE clause into
     * SOQL when it is fully translatable. Returns {@code SELECT cols FROM table [WHERE ...]}.
     * <p>
     * The WHERE is pushed by translating a synthetic {@code SELECT <cols> FROM <table> WHERE
     * <where>} through the existing {@link SoqlTranslator}: if the translator can emit it entirely
     * (no client-side-only feature in the WHERE), its SOQL — which includes the pushed WHERE — is
     * used. Any non-translatable WHERE falls back to a WHERE-less fetch, with {@code filterRows}
     * still applying the predicate client-side. This turns full-table scans (and hard row-cap
     * failures) into selective server-side fetches for the common "client-side SELECT list, plain
     * WHERE" shape.
     */
    private String pushdownFetchSoql(SqlAst.SelectStatement sel, String tableName, Set<String> neededColumns) {
        String baseSoql = "SELECT " + String.join(", ", neededColumns) + " FROM " + tableName;
        if (sel.where() == null || sel.from() == null) return baseSoql;
        try {
            List<SqlAst.SelectItem> probeCols = new ArrayList<>();
            for (String c : neededColumns) {
                probeCols.add(new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, c), null));
            }
            // Reuse the real primary TableRef (carrying its alias) so the translator strips
            // alias-qualified WHERE columns (a.Id -> Id) correctly. No joins, no other clauses.
            SqlAst.FromClause from = new SqlAst.FromClause(sel.from().primary(), List.of());
            SqlAst.SelectStatement probe = new SqlAst.SelectStatement(
                    false, probeCols, from, sel.where(), null, null, null, null, null);
            SoqlTranslator.TranslationResult tr = TRANSLATOR.translate(probe);
            if (!tr.needsClientSide() && tr.soql() != null) {
                return tr.soql();
            }
        } catch (RuntimeException e) {
            // Translation is best-effort: any failure just means "not pushable" — fall back below.
        }
        return baseSoql;
    }

    /**
     * Builds the fetch SOQL for one join input table, pushing the given alias-only WHERE conjuncts
     * into SOQL when they are fully translatable. Returns {@code SELECT cols FROM table [WHERE ...]}.
     * The conjuncts are AND-combined and translated through the same {@link SoqlTranslator} used for
     * single-table pushdown (the alias-qualified WHERE columns are stripped against the table's own
     * alias). Any non-translatable predicate falls back to a WHERE-less fetch; {@code filterRows}
     * still applies the full predicate client-side.
     */
    private String joinFetchSoql(String tableName, String alias, Set<String> columns,
                                 List<SqlAst.Expression> pushWhere) {
        String base = "SELECT " + String.join(", ", columns) + " FROM " + tableName;
        if (pushWhere == null || pushWhere.isEmpty()) return base;
        try {
            List<SqlAst.SelectItem> cols = new ArrayList<>();
            for (String c : columns) {
                cols.add(new SqlAst.ExpressionItem(new SqlAst.ColumnRef(null, c), null));
            }
            SqlAst.FromClause from = new SqlAst.FromClause(new SqlAst.TableRef(tableName, alias), List.of());
            SqlAst.SelectStatement probe = new SqlAst.SelectStatement(
                    false, cols, from, andAll(pushWhere), null, null, null, null, null);
            SoqlTranslator.TranslationResult tr = TRANSLATOR.translate(probe);
            if (!tr.needsClientSide() && tr.soql() != null) {
                return tr.soql();
            }
        } catch (RuntimeException e) {
            // best-effort: any failure just means "not pushable" — fall back to the WHERE-less fetch.
        }
        return base;
    }

    /** Splits a WHERE expression into its top-level AND conjuncts (descending through parentheses). */
    private static void collectAndConjuncts(SqlAst.Expression expr, List<SqlAst.Expression> out) {
        if (expr == null) return;
        SqlAst.Expression e = expr;
        while (e instanceof SqlAst.ParenExpr p) e = p.inner();
        if (e instanceof SqlAst.BinaryExpr b && "AND".equalsIgnoreCase(b.op())) {
            collectAndConjuncts(b.left(), out);
            collectAndConjuncts(b.right(), out);
        } else {
            out.add(e);
        }
    }

    /** AND-combines a non-empty conjunct list back into a single expression. */
    private static SqlAst.Expression andAll(List<SqlAst.Expression> exprs) {
        SqlAst.Expression acc = exprs.get(0);
        for (int i = 1; i < exprs.size(); i++) {
            acc = new SqlAst.BinaryExpr(acc, "AND", exprs.get(i));
        }
        return acc;
    }

    /**
     * Returns the conjuncts that reference ONLY the given alias's columns and can be pushed into
     * that table's SOQL fetch. Conjuncts with an unqualified column, a column of another alias, or
     * no visible column are not pushed (they stay for the client-side {@code filterRows} backstop).
     */
    private static List<SqlAst.Expression> pushableConjunctsFor(String alias, List<SqlAst.Expression> conjuncts) {
        List<SqlAst.Expression> out = new ArrayList<>();
        for (SqlAst.Expression c : conjuncts) {
            if (alias.equals(soleAliasOf(c))) out.add(c);
        }
        return out;
    }

    /**
     * If every column reference in {@code expr} is qualified with the same alias (and there is at
     * least one), returns that alias; otherwise null (unqualified, spanning multiple aliases, or no
     * column reference visible to the walker — e.g. a subquery predicate).
     */
    private static String soleAliasOf(SqlAst.Expression expr) {
        String[] found = {null};
        boolean[] ok = {true};
        ExpressionWalker.forEachColumnRef(expr, col -> {
            if (!ok[0]) return;
            if ("*".equals(col.column()) || col.table() == null) { ok[0] = false; return; }
            if (found[0] == null) found[0] = col.table();
            else if (!found[0].equals(col.table())) ok[0] = false;
        });
        return (ok[0] && found[0] != null) ? found[0] : null;
    }

    private void collectColumnNames(SqlAst.SelectStatement sel, Set<String> columns) {
        for (SqlAst.SelectItem item : sel.columns()) {
            if (item instanceof SqlAst.ExpressionItem ei) collectColumnNamesFromExpr(ei.expr(), columns);
        }
        if (sel.where() != null) collectColumnNamesFromExpr(sel.where(), columns);
        if (sel.having() != null) collectColumnNamesFromExpr(sel.having(), columns);
        if (sel.orderBy() != null) {
            for (SqlAst.OrderByItem item : sel.orderBy()) collectColumnNamesFromExpr(item.expr(), columns);
        }
        if (sel.groupBy() != null) {
            for (SqlAst.Expression expr : sel.groupBy()) collectColumnNamesFromExpr(expr, columns);
        }
    }

    private void collectColumnNamesFromExpr(SqlAst.Expression expr, Set<String> columns) {
        // Unqualified column-name collection for single-table fetches. '*' is kept here and later
        // stripped by the caller (fetchBaseData removes it before building the SOQL field list).
        ExpressionWalker.forEachColumnRef(expr, col -> columns.add(col.column()));
    }

    // ═══════════════════════════════════════════════════════════════════
    // Utility
    // ═══════════════════════════════════════════════════════════════════

    private List<String> extractColumnNames(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) names.add(meta.getColumnName(i));
        return names;
    }

    private List<Map<String, String>> drainResultSet(ResultSet rs, List<String> columns) throws SQLException {
        List<Map<String, String>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, String> row = new LinkedHashMap<>();
            for (String col : columns) row.put(col, rs.getString(col));
            rows.add(row);
        }
        rs.close();
        return rows;
    }

    /**
     * Formats a value for storage as a string in the result row.
     * Integers are formatted without decimal point (e.g., 5.0 → "5").
     */
    static String formatValue(Object val) {
        if (val instanceof Double d) {
            if (d == Math.floor(d) && !Double.isInfinite(d) && !Double.isNaN(d)) {
                // Only narrow to long inside its representable range: any whole-valued double at or
                // beyond 2^63 casts to Long.MAX_VALUE, so a real magnitude like 1e20 would print as
                // "9223372036854775807". Beyond that range, emit the exact integer via BigDecimal.
                if (Math.abs(d) < 9.223372036854776E18) {
                    return String.valueOf((long) d.doubleValue());
                }
                return new java.math.BigDecimal(d).toBigInteger().toString();
            }
        }
        if (val instanceof Boolean b) {
            return b.toString();
        }
        return val.toString();
    }
}
