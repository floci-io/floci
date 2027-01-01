package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.closingParen;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.isSymbol;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.aliasStart;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.firstPositive;

/**
 * Rewrites Redshift PartiQL path navigation ({@code doc.a[0].b}, {@code doc['k']}, {@code JSON_PARSE(...).a})
 * and lax scalar casts ({@code ::type}, {@code CAST(... AS type)}) on {@code SUPER} values into calls on
 * {@code floci_internal.super_field}, {@code floci_internal.super_subscript}, and {@code floci_internal.super_to_*}.
 * Array unnesting in {@code FROM} ({@code FROM orders o, o.items i AT idx}) becomes a call on
 * {@code floci_internal.super_unnest} or {@code floci_internal.super_unnest_at}, whose element column has the
 * name of the element alias, so {@code i} reads as a value and {@code i.i} names it without ambiguity.
 */
public final class RedshiftSuperSqlRewriter {

    private static final int MAX_DEPTH = 64;

    private static final Pattern PURE_TABLE_DDL_PROBE = Pattern.compile(
            "(?is)^\\s*(?:(?:--[^\\n]*\\n)|(?:/\\*.*?\\*/)|\\s)*(?:CREATE|ALTER|DROP)\\s+"
                    + "(?:(?:GLOBAL|LOCAL)\\s+)?(?:(?:TEMP|TEMPORARY|UNLOGGED)\\s+)?TABLE\\b");
    private static final Pattern AS_QUERY_PROBE = Pattern.compile(
            "(?is)\\bAS\\s*\\(?\\s*(?:SELECT|WITH)\\b");
    private static final Pattern CAST_KEYWORD_PROBE = Pattern.compile("(?i)\\bCAST\\s*\\(");
    private static final Pattern JSON_PARSE_PROBE = Pattern.compile("(?i)\\bJSON_PARSE\\s*\\(");

    private static final Set<String> CLAUSE_TERMINATORS = Set.of(
            "from", "where", "group", "having", "order", "limit", "offset", "fetch",
            "union", "intersect", "except", "window", "into", "values", "returning", "for", "set");

    private static final Set<String> TABLE_REF_KEYWORDS = Set.of(
            "from", "join", "into", "update", "table");

    private static final Set<String> JOIN_KEYWORDS = Set.of(
            "join", "inner", "left", "right", "full", "cross", "natural");

    private static final Set<String> SET_OPERATORS = Set.of("union", "intersect", "except");

    record TableRef(String schema, String table) {
    }

    @FunctionalInterface
    interface SuperColumnResolver {
        SuperColumnResolver EMPTY = (schema, table) -> Set.of();

        Set<String> superColumns(String schema, String table);

        default List<String> allColumns(String schema, String table) {
            return List.of();
        }
    }

    private record LaxCast(String helperFn, String fullTypeSql, boolean hasModifier,
                           Integer numericPrecision, Integer numericScale, int endIndex) {
    }

    private record ChainResult(int endIndex, String rewrittenSql, boolean navigated) {
    }

    private record UnnestItem(int baseEnd, int pathEnd, Token alias, Token indexAlias, int nextIndex) {
    }

    private record TableColumns(Set<String> superCols, List<String> allCols) {
        static final TableColumns EMPTY = new TableColumns(Set.of(), List.of());
    }

    private static final class Scope {
        final Scope parent;
        final Map<String, Set<String>> cteSuperColumns;
        final Map<String, Set<String>> aliases = new HashMap<>();
        final Map<String, Set<String>> allAliasColumns = new HashMap<>();
        final Map<String, List<String>> orderedAliasColumns = new LinkedHashMap<>();
        final Map<String, Set<String>> qualifiedTables = new HashMap<>();
        final Set<String> tableNames = new HashSet<>();
        final Set<String> elementAliases = new HashSet<>();

        Scope(Scope parent, Map<String, Set<String>> cteSuperColumns) {
            this.parent = parent;
            this.cteSuperColumns = cteSuperColumns;
        }

        void registerAlias(String alias, Set<String> superCols) {
            registerAlias(alias, superCols, List.of());
        }

        void registerAlias(String alias, Set<String> superCols, List<String> allCols) {
            tableNames.add(alias);
            aliases.put(alias, superCols == null ? Set.of() : Set.copyOf(superCols));
            if (allCols != null && !allCols.isEmpty()) {
                allAliasColumns.put(alias, Set.copyOf(allCols));
                orderedAliasColumns.put(alias, List.copyOf(allCols));
            }
        }

        void registerElement(String alias, String indexAlias) {
            registerAlias(alias, Set.of(alias), indexAlias == null ? List.of(alias) : List.of(alias, indexAlias));
            elementAliases.add(alias);
        }

        boolean isElementAlias(String name) {
            Scope cur = this;
            while (cur != null) {
                if (cur.tableNames.contains(name)) {
                    return cur.elementAliases.contains(name);
                }
                cur = cur.parent;
            }
            return false;
        }

        boolean hasSuperColumn(String col) {
            for (Set<String> cols : aliases.values()) {
                if (cols.contains(col)) {
                    return true;
                }
            }
            return false;
        }

        boolean hasAnyColumn(String col) {
            if (hasSuperColumn(col)) {
                return true;
            }
            for (Set<String> cols : allAliasColumns.values()) {
                if (cols.contains(col)) {
                    return true;
                }
            }
            return false;
        }

        boolean isElementAliasForExpr(String name, boolean followedByDot) {
            Scope cur = this;
            while (cur != null) {
                if (cur.tableNames.contains(name)) {
                    return cur.elementAliases.contains(name);
                }
                if (cur.hasSuperColumn(name) || (!followedByDot && cur.hasAnyColumn(name))) {
                    return false;
                }
                cur = cur.parent;
            }
            return false;
        }

        void registerQualified(String schema, String table, Set<String> superCols) {
            String key = schema + "\0" + table;
            qualifiedTables.put(key, superCols == null ? Set.of() : Set.copyOf(superCols));
        }

        boolean isSuperColumnOfAlias(String alias, String col) {
            Scope cur = this;
            while (cur != null) {
                Set<String> cols = cur.aliases.get(alias);
                if (cols != null) {
                    return cols.contains(col);
                }
                cur = cur.parent;
            }
            return false;
        }

        boolean isSuperColumnOfQualified(String schema, String table, String col) {
            String key = schema + "\0" + table;
            Scope cur = this;
            while (cur != null) {
                Set<String> cols = cur.qualifiedTables.get(key);
                if (cols != null) {
                    return cols.contains(col);
                }
                cur = cur.parent;
            }
            return false;
        }

        boolean isUnqualifiedSuperColumn(String col) {
            Scope cur = this;
            while (cur != null) {
                if (cur.tableNames.contains(col)) {
                    return false;
                }
                if (cur.hasSuperColumn(col)) {
                    return true;
                }
                if (cur.hasAnyColumn(col)) {
                    return false;
                }
                cur = cur.parent;
            }
            return false;
        }

        Set<String> allSuperColumnsForAlias(String alias) {
            Scope cur = this;
            while (cur != null) {
                Set<String> cols = cur.aliases.get(alias);
                if (cols != null) {
                    return cols;
                }
                cur = cur.parent;
            }
            return Set.of();
        }

        Set<String> allSuperColumns() {
            Set<String> all = new HashSet<>();
            for (Set<String> cols : aliases.values()) {
                all.addAll(cols);
            }
            return all;
        }

        List<String> allOrderedColumns() {
            List<String> all = new ArrayList<>();
            for (List<String> cols : orderedAliasColumns.values()) {
                all.addAll(cols);
            }
            return all;
        }

        List<String> orderedColumnsForAlias(String alias) {
            Scope cur = this;
            while (cur != null) {
                List<String> cols = cur.orderedAliasColumns.get(alias);
                if (cols != null) {
                    return cols;
                }
                cur = cur.parent;
            }
            return List.of();
        }
    }

    private RedshiftSuperSqlRewriter() {
    }

    static boolean mightContainSuperNavigation(String sql) {
        if (sql == null || sql.isEmpty()) {
            return false;
        }
        boolean multiStatement = sql.indexOf(';') >= 0;
        if (!multiStatement && PURE_TABLE_DDL_PROBE.matcher(sql).find() && !AS_QUERY_PROBE.matcher(sql).find()) {
            return false;
        }
        if (sql.indexOf('[') >= 0
                || sql.contains("::")
                || CAST_KEYWORD_PROBE.matcher(sql).find()
                || JSON_PARSE_PROBE.matcher(sql).find()) {
            return true;
        }
        if (sql.indexOf('.') < 0) {
            return false;
        }
        return hasNonTableDot(tokenize(sql));
    }

    private static boolean hasNonTableDot(List<Token> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            if (!isSymbol(tokens.get(i), ".")) {
                continue;
            }
            boolean isSchemaDotTable = i >= 2
                    && isIdent(tokens.get(i - 1))
                    && i + 1 < tokens.size() && isIdent(tokens.get(i + 1))
                    && (i + 2 >= tokens.size() || !isSymbol(tokens.get(i + 2), "."))
                    && tokens.get(i - 2).kind() == Kind.WORD
                    && TABLE_REF_KEYWORDS.contains(tokens.get(i - 2).identifier())
                    && !isUsedAsTableAlias(tokens, tokens.get(i - 1).identifier());
            if (!isSchemaDotTable) {
                return true;
            }
        }
        return false;
    }

    /** Whether a name also stands on its own in the statement, as the alias of {@code FROM t o JOIN o.items i} does. */
    private static boolean isUsedAsTableAlias(List<Token> tokens, String name) {
        for (int i = 0; i < tokens.size(); i++) {
            if (isIdent(tokens.get(i)) && name.equals(tokens.get(i).identifier())
                    && (i + 1 >= tokens.size() || !isSymbol(tokens.get(i + 1), "."))) {
                return true;
            }
        }
        return false;
    }

    static List<Token> tokenize(String sql) {
        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        for (Token tok : tokens) {
            if (tok.kind() == Kind.INVALID) {
                return RedshiftAuditSql.tokens(sql, true);
            }
        }
        return tokens;
    }

    static Set<TableRef> extractTableReferences(String sql) {
        if (sql == null || sql.isEmpty()) {
            return Set.of();
        }
        List<Token> tokens = tokenize(sql);
        Set<TableRef> refs = new LinkedHashSet<>();
        List<Range> statements = splitStatements(tokens);
        for (Range stmt : statements) {
            Set<String> cteNames = new HashSet<>();
            collectTableRefs(tokens, stmt.start, stmt.end, cteNames, refs);
        }
        return refs;
    }

    static String rewrite(String sql, SuperColumnResolver resolver) {
        if (!mightContainSuperNavigation(sql)) {
            return sql;
        }
        SuperColumnResolver baseResolver = resolver == null ? SuperColumnResolver.EMPTY : resolver;
        List<Token> tokens = tokenize(sql);
        if (tokens.isEmpty()) {
            return sql;
        }
        List<Replacement> replacements = new ArrayList<>();
        List<Range> statements = splitStatements(tokens);
        Map<TableRef, TableColumns> batchCreatedTables = new HashMap<>();
        SuperColumnResolver effectiveResolver = withBatchTables(baseResolver, batchCreatedTables);
        for (Range stmt : statements) {
            recordBatchCreateTable(tokens, stmt.start, stmt.end, batchCreatedTables);
            rewriteStatement(sql, tokens, stmt.start, stmt.end, effectiveResolver,
                    new HashMap<>(), null, 0, replacements);
        }
        return applyReplacements(sql, replacements);
    }

    private static SuperColumnResolver withBatchTables(SuperColumnResolver base,
                                                       Map<TableRef, TableColumns> created) {
        return new SuperColumnResolver() {
            @Override
            public Set<String> superColumns(String schema, String table) {
                if (!created.isEmpty()) {
                    TableColumns batch = created.get(new TableRef(schema, table));
                    if (batch != null) {
                        return batch.superCols();
                    }
                    if (schema == null) {
                        TableColumns temp = created.get(new TableRef("pg_temp", table));
                        if (temp != null) {
                            return temp.superCols();
                        }
                    }
                }
                return base.superColumns(schema, table);
            }

            @Override
            public List<String> allColumns(String schema, String table) {
                if (!created.isEmpty()) {
                    TableColumns batch = created.get(new TableRef(schema, table));
                    if (batch != null) {
                        return batch.allCols();
                    }
                    if (schema == null) {
                        TableColumns temp = created.get(new TableRef("pg_temp", table));
                        if (temp != null) {
                            return temp.allCols();
                        }
                    }
                }
                return base.allColumns(schema, table);
            }
        };
    }

    private static void recordBatchCreateTable(List<Token> tokens, int start, int end,
                                               Map<TableRef, TableColumns> created) {
        int i = start;
        if (i >= end || !tokens.get(i).keyword("CREATE")) {
            return;
        }
        i++;
        boolean isTemp = false;
        while (i < end && (tokens.get(i).keyword("GLOBAL") || tokens.get(i).keyword("LOCAL")
                || tokens.get(i).keyword("TEMP") || tokens.get(i).keyword("TEMPORARY")
                || tokens.get(i).keyword("UNLOGGED"))) {
            if (tokens.get(i).keyword("TEMP") || tokens.get(i).keyword("TEMPORARY")) {
                isTemp = true;
            }
            i++;
        }
        if (i >= end || !tokens.get(i).keyword("TABLE")) {
            return;
        }
        i++;
        if (i + 2 < end && tokens.get(i).keyword("IF") && tokens.get(i + 1).keyword("NOT")
                && tokens.get(i + 2).keyword("EXISTS")) {
            i += 3;
        }
        TableParsed parsed = parseTableName(tokens, i, end);
        if (parsed == null) {
            return;
        }
        i = parsed.nextIndex;
        if (i >= end || !isSymbol(tokens.get(i), "(")) {
            return;
        }
        int close = closingParen(tokens, i, end);
        if (close < 0) {
            return;
        }
        List<Range> defs = splitTopLevelComma(tokens, i + 1, close);
        Set<String> superCols = new HashSet<>();
        List<String> allCols = new ArrayList<>();
        for (Range def : defs) {
            if (def.end - def.start < 2 || !isIdent(tokens.get(def.start))) {
                continue;
            }
            Token first = tokens.get(def.start);
            if (first.keyword("CONSTRAINT") || first.keyword("PRIMARY") || first.keyword("UNIQUE")
                    || first.keyword("FOREIGN") || first.keyword("CHECK") || first.keyword("EXCLUDE")) {
                continue;
            }
            String colName = first.identifier();
            allCols.add(colName);
            Token typeTok = tokens.get(def.start + 1);
            if (typeTok.keyword("SUPER")
                    || (def.start + 3 < def.end && typeTok.keyword("PG_CATALOG")
                    && isSymbol(tokens.get(def.start + 2), ".")
                    && tokens.get(def.start + 3).keyword("SUPER"))) {
                superCols.add(colName);
            }
        }
        String schema = parsed.schema != null ? parsed.schema : (isTemp ? "pg_temp" : null);
        created.put(new TableRef(schema, parsed.table),
                new TableColumns(Collections.unmodifiableSet(superCols), Collections.unmodifiableList(allCols)));
    }

    private record Range(int start, int end) {
    }

    private static List<Range> splitStatements(List<Token> tokens) {
        List<Range> ranges = new ArrayList<>();
        int start = 0;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            if (isSymbol(tok, "(")) {
                depth++;
            } else if (isSymbol(tok, ")")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && isSymbol(tok, ";")) {
                if (i > start) {
                    ranges.add(new Range(start, i));
                }
                start = i + 1;
            }
        }
        if (start < tokens.size()) {
            ranges.add(new Range(start, tokens.size()));
        }
        return ranges;
    }

    private static void collectTableRefs(List<Token> tokens, int start, int end,
                                         Set<String> cteNames, Set<TableRef> refs) {
        int i = start;
        while (i < end) {
            Token tok = tokens.get(i);
            if (!isPrecededByDot(tokens, i) && tok.keyword("WITH")) {
                int afterWith = tryCollectWithCtes(tokens, i, end, cteNames, refs);
                if (afterWith > i) {
                    i = afterWith;
                    continue;
                }
                i++;
                continue;
            }
            if (!isPrecededByDot(tokens, i)
                    && (tok.keyword("FROM") || tok.keyword("JOIN") || tok.keyword("USING"))) {
                if (tok.keyword("FROM") && isExtractFrom(tokens, i)) {
                    i++;
                    continue;
                }
                i++;
                i = collectFromListRefs(tokens, i, end, cteNames, refs, tok.keyword("JOIN"));
                continue;
            }
            if (!isPrecededByDot(tokens, i) && tok.keyword("UPDATE")) {
                i++;
                if (i < end && tokens.get(i).keyword("ONLY")) {
                    i++;
                }
                TableParsed parsed = parseTableName(tokens, i, end);
                if (parsed != null) {
                    if (parsed.schema != null || !cteNames.contains(parsed.table)) {
                        refs.add(new TableRef(parsed.schema, parsed.table));
                    }
                    i = parsed.nextIndex;
                }
                continue;
            }
            if (isSymbol(tok, "(")) {
                int close = closingParen(tokens, i, end);
                if (close < 0) {
                    return;
                }
                collectTableRefs(tokens, i + 1, close, cteNames, refs);
                i = close + 1;
                continue;
            }
            i++;
        }
    }

    private static boolean isExtractFrom(List<Token> tokens, int fromIndex) {
        int depth = 0;
        for (int j = fromIndex - 1; j >= 0; j--) {
            Token t = tokens.get(j);
            if (isSymbol(t, ")")) {
                depth++;
            } else if (isSymbol(t, "(")) {
                if (depth == 0) {
                    return j > 0 && (tokens.get(j - 1).keyword("EXTRACT")
                            || tokens.get(j - 1).keyword("TRIM")
                            || tokens.get(j - 1).keyword("SUBSTRING")
                            || tokens.get(j - 1).keyword("OVERLAY"));
                }
                depth--;
            } else if (depth == 0 && (t.keyword("SELECT") || t.keyword("DELETE")
                    || t.keyword("UPDATE") || t.keyword("COPY"))) {
                return false;
            }
        }
        return false;
    }

    /**
     * Parses a real CTE {@code WITH [RECURSIVE] name [(cols)] AS [NOT] [MATERIALIZED] (...)}.
     * Returns {@code withIdx} unchanged when {@code WITH} belongs to {@code WITH TIME ZONE} or
     * {@code WITH ORDINALITY} so the caller does not swallow following {@code FROM} clauses.
     */
    private static int tryCollectWithCtes(List<Token> tokens, int withIdx, int end,
                                          Set<String> cteNames, Set<TableRef> refs) {
        int i = withIdx + 1;
        boolean recursive = i < end && tokens.get(i).keyword("RECURSIVE");
        if (recursive) {
            i++;
        }
        if (i >= end || !isIdent(tokens.get(i))) {
            return withIdx;
        }
        boolean matchedAny = false;
        while (i < end && isIdent(tokens.get(i))) {
            String cteName = tokens.get(i).identifier();
            int cursor = i + 1;
            if (cursor < end && isSymbol(tokens.get(cursor), "(")) {
                int close = closingParen(tokens, cursor, end);
                if (close < 0) {
                    return matchedAny ? i : withIdx;
                }
                cursor = close + 1;
            }
            if (cursor >= end || !tokens.get(cursor).keyword("AS")) {
                return matchedAny ? i : withIdx;
            }
            cursor++;
            while (cursor < end && (tokens.get(cursor).keyword("MATERIALIZED")
                    || tokens.get(cursor).keyword("NOT"))) {
                cursor++;
            }
            if (cursor >= end || !isSymbol(tokens.get(cursor), "(")) {
                return matchedAny ? i : withIdx;
            }
            int close = closingParen(tokens, cursor, end);
            if (close < 0) {
                return end;
            }
            matchedAny = true;
            if (recursive) {
                cteNames.add(cteName);
            }
            collectTableRefs(tokens, cursor + 1, close, new HashSet<>(cteNames), refs);
            cteNames.add(cteName);
            i = close + 1;
            if (i < end && isSymbol(tokens.get(i), ",")) {
                i++;
            } else {
                break;
            }
        }
        return matchedAny ? i : withIdx;
    }

    private static int collectFromListRefs(List<Token> tokens, int start, int end,
                                           Set<String> cteNames, Set<TableRef> refs, boolean singleItem) {
        int i = start;
        while (i < end) {
            Token tok = tokens.get(i);
            if (isSymbol(tok, ")")) {
                return i;
            }
            if (tok.keyword("LATERAL") || tok.keyword("ONLY")) {
                i++;
                continue;
            }
            if (isSymbol(tok, "(")) {
                int close = closingParen(tokens, i, end);
                if (close < 0) {
                    return end;
                }
                collectTableRefs(tokens, i + 1, close, cteNames, refs);
                i = close + 1;
            } else if (isIdent(tok)) {
                TableParsed parsed = parseTableName(tokens, i, end);
                if (parsed == null) {
                    return i;
                }
                i = skipNavigationPath(tokens, parsed.nextIndex, end);
                // Skip function call in FROM (e.g., generate_series(1, 10))
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    i = close + 1;
                } else if (parsed.schema != null || !cteNames.contains(parsed.table)) {
                    refs.add(new TableRef(parsed.schema, parsed.table));
                }
            } else {
                return i;
            }

            // Skip optional alias
            if (i < end && tokens.get(i).keyword("AS")) {
                i++;
                if (i < end && isIdent(tokens.get(i))) {
                    i++;
                }
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    i = close + 1;
                }
            } else if (i < end && isIdent(tokens.get(i)) && !isStopWord(tokens.get(i))) {
                i++;
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    i = close + 1;
                }
            }

            if (i + 1 < end && tokens.get(i).keyword("AT") && isIdent(tokens.get(i + 1))) {
                i += 2;
            }

            if (singleItem) {
                return i;
            }
            if (i < end && isSymbol(tokens.get(i), ",")) {
                i++;
                continue;
            }
            if (i < end && isJoinKeyword(tokens.get(i))) {
                return i;
            }
            return i;
        }
        return i;
    }

    private static int skipNavigationPath(List<Token> tokens, int start, int end) {
        int i = start;
        int next;
        while (i < end && (next = nextNavigationStep(tokens, i, end)) > 0) {
            i = next;
        }
        return i;
    }

    private static int nextNavigationStep(List<Token> tokens, int i, int end) {
        if (i >= end) {
            return -1;
        }
        if (isSymbol(tokens.get(i), ".") && i + 1 < end && isIdent(tokens.get(i + 1))) {
            return i + 2;
        }
        if (isSymbol(tokens.get(i), "[")) {
            int close = findMatchingBracket(tokens, i, end);
            return close >= 0 ? close + 1 : -1;
        }
        return -1;
    }

    private record TableParsed(String schema, String table, int nextIndex) {
    }

    private static TableParsed parseTableName(List<Token> tokens, int start, int end) {
        if (start >= end || !isIdent(tokens.get(start))) {
            return null;
        }
        String first = tokens.get(start).identifier();
        int i = start + 1;
        if (i + 1 < end && isSymbol(tokens.get(i), ".") && isIdent(tokens.get(i + 1))) {
            String second = tokens.get(i + 1).identifier();
            i += 2;
            // Support 3-part catalog.schema.table
            if (i + 1 < end && isSymbol(tokens.get(i), ".") && isIdent(tokens.get(i + 1))) {
                return new TableParsed(second, tokens.get(i + 1).identifier(), i + 2);
            }
            return new TableParsed(first, second, i);
        }
        return new TableParsed(null, first, i);
    }

    private static void rewriteStatement(String sql, List<Token> tokens, int start, int end,
                                         SuperColumnResolver resolver,
                                         Map<String, Set<String>> outerCtes,
                                         Scope parentScope, int depth,
                                         List<Replacement> replacements) {
        if (depth >= MAX_DEPTH || start >= end) {
            return;
        }
        int i = start;
        Map<String, Set<String>> cteMap = new HashMap<>(outerCtes);

        // Handle CREATE [TEMP] TABLE ... AS ... / CREATE [OR REPLACE] VIEW ... AS ...
        if (tokens.get(i).keyword("CREATE")) {
            int asIdx = findTopLevelAsQuery(tokens, i, end);
            if (asIdx >= 0) {
                rewriteStatement(sql, tokens, asIdx, end, resolver, cteMap, parentScope, depth + 1, replacements);
            }
            return;
        }

        // Parse leading WITH clause if present before dispatching INSERT / UPDATE / DELETE / SELECT
        i = parseWithClause(sql, tokens, i, end, resolver, cteMap, parentScope, depth, replacements);
        if (i < 0 || i >= end) {
            return;
        }
        if (tokens.get(i).keyword("INSERT")) {
            rewriteInsert(sql, tokens, i, end, resolver, cteMap, parentScope, depth, replacements);
            return;
        }
        if (tokens.get(i).keyword("UPDATE")) {
            rewriteUpdate(sql, tokens, i, end, resolver, cteMap, parentScope, depth, replacements);
            return;
        }
        if (tokens.get(i).keyword("DELETE")) {
            rewriteDelete(sql, tokens, i, end, resolver, cteMap, parentScope, depth, replacements);
            return;
        }

        // Split top-level set operations (UNION / INTERSECT / EXCEPT)
        List<Range> branches = splitSetOperations(tokens, i, end);
        for (Range branch : branches) {
            rewriteQueryBranch(sql, tokens, branch.start, branch.end, resolver, cteMap,
                    parentScope, depth, replacements);
        }
    }

    private static void rewriteInsert(String sql, List<Token> tokens, int start, int end,
                                      SuperColumnResolver resolver, Map<String, Set<String>> cteMap,
                                      Scope parentScope, int depth, List<Replacement> replacements) {
        int queryStart = findInsertQueryStart(tokens, start, end);
        if (queryStart >= 0) {
            rewriteStatement(sql, tokens, queryStart, end, resolver, cteMap, parentScope, depth + 1, replacements);
            return;
        }
        int valuesIdx = findTopLevelKeyword(tokens, start + 1, end, "values");
        int retIdx = findTopLevelKeyword(tokens, start + 1, end, "returning");
        Scope fallback = new Scope(parentScope, cteMap);
        if (valuesIdx >= 0) {
            int valuesEnd = firstPositive(retIdx, end);
            rewriteExpressions(sql, tokens, valuesIdx + 1, valuesEnd, resolver, fallback, depth + 1, replacements);
        }
        if (retIdx >= 0) {
            Scope targetScope = new Scope(parentScope, cteMap);
            int intoIdx = findTopLevelKeyword(tokens, start + 1, retIdx, "into");
            if (intoIdx >= 0) {
                TableParsed target = parseTableName(tokens, intoIdx + 1, retIdx);
                if (target != null) {
                    Set<String> cols = resolveTableSuperColumns(target, cteMap, resolver);
                    if (target.schema != null) {
                        targetScope.registerQualified(target.schema, target.table, cols);
                    }
                    targetScope.registerAlias(target.table, cols);
                }
            }
            rewriteExpressions(sql, tokens, retIdx + 1, end, resolver, targetScope, depth + 1, replacements);
        }
    }

    private static int findTopLevelAsQuery(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start; i < end - 1; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(")) {
                depth++;
            } else if (isSymbol(t, ")")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && !isPrecededByDot(tokens, i) && t.keyword("AS")) {
                int j = i + 1;
                while (j < end && isSymbol(tokens.get(j), "(")) {
                    j++;
                }
                if (j < end && (tokens.get(j).keyword("SELECT") || tokens.get(j).keyword("WITH"))) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    private static int findInsertQueryStart(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start + 1; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(")) {
                depth++;
            } else if (isSymbol(t, ")")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && (t.keyword("SELECT") || t.keyword("WITH"))) {
                return i;
            }
        }
        return -1;
    }

    private static void rewriteUpdate(String sql, List<Token> tokens, int start, int end,
                                      SuperColumnResolver resolver, Map<String, Set<String>> cteMap,
                                      Scope parentScope, int depth, List<Replacement> replacements) {
        Scope scope = new Scope(parentScope, cteMap);
        int i = start + 1;
        if (i < end && tokens.get(i).keyword("ONLY")) {
            i++;
        }
        TableParsed target = parseTableName(tokens, i, end);
        if (target != null) {
            Set<String> cols = resolveTableSuperColumns(target, cteMap, resolver);
            if (target.schema != null) {
                scope.registerQualified(target.schema, target.table, cols);
            }
            scope.registerAlias(target.table, cols);
            i = target.nextIndex;
            if (i < end && tokens.get(i).keyword("AS")) {
                i++;
                if (i < end && isIdent(tokens.get(i))) {
                    scope.registerAlias(tokens.get(i).identifier(), cols);
                    i++;
                }
            } else if (i < end && isIdent(tokens.get(i)) && !tokens.get(i).keyword("SET")) {
                scope.registerAlias(tokens.get(i).identifier(), cols);
                i++;
            }
        }

        // First scan FROM clause if present to populate scope before rewriting SET / WHERE
        int fromIdx = findTopLevelKeyword(tokens, i, end, "from");
        if (fromIdx >= 0) {
            populateScopeFromClause(sql, tokens, fromIdx + 1, end, resolver, cteMap,
                    scope, depth, replacements, true);
        }

        int setIdx = findTopLevelKeyword(tokens, i, end, "set");
        int whereIdx = findTopLevelKeyword(tokens, i, end, "where");
        int retIdx = findTopLevelKeyword(tokens, i, end, "returning");

        if (setIdx >= 0) {
            int setEnd = firstPositive(fromIdx, whereIdx, retIdx, end);
            rewriteSetClause(sql, tokens, setIdx + 1, setEnd, resolver, scope, depth, replacements);
        }
        if (whereIdx >= 0) {
            int whereEnd = firstPositive(retIdx, end);
            rewriteExpressions(sql, tokens, whereIdx + 1, whereEnd, resolver, scope, depth, replacements);
        }
        if (retIdx >= 0) {
            rewriteExpressions(sql, tokens, retIdx + 1, end, resolver, scope, depth, replacements);
        }
    }

    private static void rewriteSetClause(String sql, List<Token> tokens, int start, int end,
                                         SuperColumnResolver resolver, Scope scope, int depth,
                                         List<Replacement> replacements) {
        int i = start;
        while (i < end) {
            int eq = -1;
            int d = 0;
            for (int j = i; j < end; j++) {
                Token t = tokens.get(j);
                if (isSymbol(t, "(")) {
                    d++;
                } else if (isSymbol(t, ")")) {
                    if (d > 0) {
                        d--;
                    }
                } else if (d == 0 && isSymbol(t, "=")) {
                    eq = j;
                    break;
                }
            }
            if (eq < 0) {
                return;
            }
            int rhsStart = eq + 1;
            int rhsEnd = end;
            d = 0;
            for (int j = rhsStart; j < end; j++) {
                Token t = tokens.get(j);
                if (isSymbol(t, "(")) {
                    d++;
                } else if (isSymbol(t, ")")) {
                    if (d > 0) {
                        d--;
                    }
                } else if (d == 0 && isSymbol(t, ",")) {
                    rhsEnd = j;
                    break;
                }
            }
            rewriteExpressions(sql, tokens, rhsStart, rhsEnd, resolver, scope, depth, replacements);
            i = rhsEnd + 1;
        }
    }

    private static void rewriteDelete(String sql, List<Token> tokens, int start, int end,
                                      SuperColumnResolver resolver, Map<String, Set<String>> cteMap,
                                      Scope parentScope, int depth, List<Replacement> replacements) {
        Scope scope = new Scope(parentScope, cteMap);
        int fromIdx = findTopLevelKeyword(tokens, start, end, "from");
        int usingIdx = findTopLevelKeyword(tokens, start, end, "using");
        int whereIdx = findTopLevelKeyword(tokens, start, end, "where");
        int retIdx = findTopLevelKeyword(tokens, start, end, "returning");

        if (fromIdx >= 0) {
            int fromEnd = firstPositive(usingIdx, whereIdx, retIdx, end);
            populateScopeFromClause(sql, tokens, fromIdx + 1, fromEnd, resolver, cteMap,
                    scope, depth, replacements, true);
        }
        if (usingIdx >= 0) {
            int usingEnd = firstPositive(whereIdx, retIdx, end);
            populateScopeFromClause(sql, tokens, usingIdx + 1, usingEnd, resolver, cteMap,
                    scope, depth, replacements, true);
        }
        if (whereIdx >= 0) {
            int whereEnd = firstPositive(retIdx, end);
            rewriteExpressions(sql, tokens, whereIdx + 1, whereEnd, resolver, scope, depth, replacements);
        }
        if (retIdx >= 0) {
            rewriteExpressions(sql, tokens, retIdx + 1, end, resolver, scope, depth, replacements);
        }
    }

    private static void rewriteQueryBranch(String sql, List<Token> tokens, int start, int end,
                                           SuperColumnResolver resolver,
                                           Map<String, Set<String>> cteMap,
                                           Scope parentScope, int depth,
                                           List<Replacement> replacements) {
        int i = start;
        while (i < end && isSymbol(tokens.get(i), "(")) {
            int close = closingParen(tokens, i, end);
            if (close < 0) {
                return;
            }
            if (close == end - 1) {
                rewriteStatement(sql, tokens, i + 1, close, resolver, cteMap, parentScope, depth + 1, replacements);
                return;
            }
            break;
        }
        if (i >= end || !tokens.get(i).keyword("SELECT")) {
            Scope fallback = new Scope(parentScope, cteMap);
            rewriteExpressions(sql, tokens, start, end, resolver, fallback, depth, replacements);
            return;
        }

        Scope scope = new Scope(parentScope, cteMap);
        int fromIdx = findSelectFromKeyword(tokens, i + 1, end);
        int fromEnd = end;
        if (fromIdx >= 0) {
            fromEnd = populateScopeFromClause(sql, tokens, fromIdx + 1, end, resolver, cteMap,
                    scope, depth, replacements, true);
        }

        // Rewrite SELECT list (preserve column labels for unaliased rewritten expressions)
        int selectListStart = skipSelectQuantifier(tokens, i + 1, end);
        int selectListEnd = fromIdx >= 0 ? fromIdx : findFirstClauseAfterSelect(tokens, i + 1, end);
        rewriteSelectList(sql, tokens, selectListStart, selectListEnd, resolver, scope, depth, replacements);

        // Rewrite remaining clauses after FROM (WHERE, GROUP BY, HAVING, ORDER BY, LIMIT, ...)
        if (fromIdx >= 0 && fromEnd < end) {
            rewriteExpressions(sql, tokens, fromEnd, end, resolver, scope, depth, replacements);
        } else if (fromIdx < 0 && selectListEnd < end) {
            rewriteExpressions(sql, tokens, selectListEnd, end, resolver, scope, depth, replacements);
        }
    }

    private static int populateScopeFromClause(String sql, List<Token> tokens, int start, int end,
                                               SuperColumnResolver resolver,
                                               Map<String, Set<String>> cteMap,
                                               Scope scope, int depth,
                                               List<Replacement> replacements,
                                               boolean rewriteJoinOns) {
        int i = start;
        while (i < end) {
            Token tok = tokens.get(i);
            if (isSymbol(tok, ")")) {
                return i;
            }
            if (tok.keyword("WHERE") || tok.keyword("GROUP") || tok.keyword("HAVING")
                    || tok.keyword("ORDER") || tok.keyword("LIMIT") || tok.keyword("OFFSET")
                    || tok.keyword("FETCH") || tok.keyword("WINDOW") || tok.keyword("RETURNING")
                    || tok.keyword("FOR") || isSetOperator(tok)) {
                return i;
            }
            if (tok.keyword("LATERAL") || tok.keyword("ONLY") || isJoinKeyword(tok) || isSymbol(tok, ",")) {
                i++;
                continue;
            }
            if (tok.keyword("ON")) {
                i++;
                int onEnd = findOnClauseEnd(tokens, i, end);
                if (rewriteJoinOns) {
                    rewriteExpressions(sql, tokens, i, onEnd, resolver, scope, depth, replacements);
                }
                i = onEnd;
                continue;
            }
            if (tok.keyword("USING")) {
                i++;
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    i = close + 1;
                }
                continue;
            }

            UnnestItem unnest = parseUnnestItem(tokens, i, end, resolver, cteMap, scope);
            if (unnest != null) {
                if (rewriteJoinOns) {
                    replacements.add(rewriteUnnestItem(sql, tokens, start, i, end, unnest, resolver, scope, depth));
                }
                scope.registerElement(unnest.alias.identifier(),
                        unnest.indexAlias == null ? null : unnest.indexAlias.identifier());
                i = unnest.nextIndex;
                continue;
            }

            Set<String> itemSupers;
            List<String> itemAllCols = List.of();
            String defaultAlias = null;
            int derivedStart = -1;
            int derivedEnd = -1;
            if (isSymbol(tok, "(")) {
                int close = closingParen(tokens, i, end);
                if (close < 0) {
                    return end;
                }
                if (containsSelectOrWith(tokens, i + 1, close)) {
                    derivedStart = i + 1;
                    derivedEnd = close;
                    itemSupers = Set.of();
                    if (rewriteJoinOns) {
                        rewriteStatement(sql, tokens, i + 1, close, resolver, cteMap,
                                scope, depth + 1, replacements);
                    }
                } else {
                    // Parenthesized join group
                    itemSupers = Set.of();
                    populateScopeFromClause(sql, tokens, i + 1, close, resolver, cteMap,
                            scope, depth, replacements, rewriteJoinOns);
                }
                i = close + 1;
            } else if (isIdent(tok)) {
                TableParsed parsed = parseTableName(tokens, i, end);
                if (parsed == null) {
                    return i;
                }
                i = parsed.nextIndex;
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    // Table-valued function call
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    if (rewriteJoinOns) {
                        rewriteExpressions(sql, tokens, i + 1, close, resolver, scope, depth, replacements);
                    }
                    itemSupers = Set.of();
                    i = close + 1;
                } else {
                    itemSupers = resolveTableSuperColumns(parsed, cteMap, resolver);
                    itemAllCols = parsed.schema == null && cteMap.containsKey(parsed.table)
                            ? List.of() : resolver.allColumns(parsed.schema, parsed.table);
                    if (parsed.schema != null) {
                        scope.registerQualified(parsed.schema, parsed.table, itemSupers);
                    }
                    defaultAlias = parsed.table;
                }
            } else {
                return i;
            }

            String alias = defaultAlias;
            List<String> explicitAliasCols = null;
            if (i < end && tokens.get(i).keyword("AS")) {
                i++;
                if (i < end && isIdent(tokens.get(i))) {
                    alias = tokens.get(i).identifier();
                    i++;
                }
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    explicitAliasCols = parseColumnNameList(tokens, i + 1, close);
                    i = close + 1;
                }
            } else if (i < end && isIdent(tokens.get(i)) && !isStopWord(tokens.get(i))) {
                alias = tokens.get(i).identifier();
                i++;
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return end;
                    }
                    explicitAliasCols = parseColumnNameList(tokens, i + 1, close);
                    i = close + 1;
                }
            }

            if (derivedStart >= 0) {
                itemSupers = inferQuerySuperColumns(tokens, derivedStart, derivedEnd, resolver,
                        cteMap, scope, explicitAliasCols, depth + 1);
                if (explicitAliasCols != null && !explicitAliasCols.isEmpty()) {
                    itemAllCols = explicitAliasCols;
                }
            } else if (explicitAliasCols != null && !explicitAliasCols.isEmpty()) {
                itemSupers = remapSuperColumns(itemSupers, itemAllCols, explicitAliasCols);
                itemAllCols = explicitAliasCols;
            }

            if (alias != null) {
                scope.registerAlias(alias, itemSupers, itemAllCols);
            }
        }
        return i;
    }

    /**
     * Parses {@code path [AS] alias [AT index]} in a {@code FROM} list when {@code path} starts at a {@code SUPER}
     * column of a table already in scope or at the element of an earlier unnest. Returns null for anything else.
     */
    private static UnnestItem parseUnnestItem(List<Token> tokens, int start, int end, SuperColumnResolver resolver,
                                              Map<String, Set<String>> cteMap, Scope scope) {
        int baseLen = matchUnnestBase(tokens, start, end, resolver, cteMap, scope);
        if (baseLen == 0) {
            return null;
        }
        int pathEnd = skipNavigationPath(tokens, start + baseLen, end);
        int i = pathEnd;
        if (i < end && tokens.get(i).keyword("AS")) {
            i++;
        }
        if (i >= end || !isIdent(tokens.get(i)) || isStopWord(tokens.get(i)) || tokens.get(i).keyword("AT")) {
            return null;
        }
        Token alias = tokens.get(i);
        i++;
        Token indexAlias = null;
        if (i + 1 < end && tokens.get(i).keyword("AT") && isIdent(tokens.get(i + 1))) {
            indexAlias = tokens.get(i + 1);
            i += 2;
        }
        return new UnnestItem(start + baseLen, pathEnd, alias, indexAlias, i);
    }

    private static int matchUnnestBase(List<Token> tokens, int i, int end, SuperColumnResolver resolver,
                                       Map<String, Set<String>> cteMap, Scope scope) {
        if (!isIdent(tokens.get(i))) {
            return 0;
        }
        String name = tokens.get(i).identifier();
        if (scope.isElementAlias(name)) {
            boolean bareOuterName = !scope.elementAliases.contains(name)
                    && skipNavigationPath(tokens, i + 1, end) == i + 1;
            boolean isTable = bareOuterName
                    && (cteMap.containsKey(name) || !resolver.allColumns(null, name).isEmpty());
            return isTable ? 0 : 1;
        }
        int baseLen = matchSuperBase(tokens, i, end, scope);
        return baseLen > 1 ? baseLen : 0;
    }

    private static Replacement rewriteUnnestItem(String sql, List<Token> tokens, int fromStart, int start, int end,
                                                 UnnestItem item, SuperColumnResolver resolver, Scope scope,
                                                 int depth) {
        String baseSql = item.baseEnd == start + 1
                ? elementBaseSql(tokens.get(start))
                : sql.substring(tokens.get(start).start(), tokens.get(item.baseEnd - 1).end());
        ChainResult path = consumeNavigationChain(sql, tokens, item.baseEnd, item.pathEnd,
                baseSql, resolver, scope, depth + 1);
        String alias = nameSql(item.alias);
        String columns = item.indexAlias == null ? alias : alias + ", " + nameSql(item.indexAlias);
        String text = "floci_internal." + (item.indexAlias == null ? "super_unnest(" : "super_unnest_at(")
                + path.rewrittenSql + ") AS " + alias + "(" + columns + ")";
        if (isJoinWithoutCondition(tokens, fromStart, start, end, item.nextIndex)) {
            text += " ON TRUE";
        }
        return new Replacement(tokens.get(start).start(), tokens.get(item.nextIndex - 1).end(), text);
    }

    /** Redshift lets a join on a {@code SUPER} path leave out {@code ON}, which PostgreSQL requires. */
    private static boolean isJoinWithoutCondition(List<Token> tokens, int fromStart, int start, int end, int next) {
        int join = start - 1;
        if (join >= fromStart && tokens.get(join).keyword("LATERAL")) {
            join--;
        }
        if (join < fromStart || !tokens.get(join).keyword("JOIN")) {
            return false;
        }
        for (int i = join - 1; i >= fromStart && (isJoinKeyword(tokens.get(i)) || tokens.get(i).keyword("OUTER")); i--) {
            if (tokens.get(i).keyword("CROSS") || tokens.get(i).keyword("NATURAL")) {
                return false;
            }
        }
        return next >= end || !(tokens.get(next).keyword("ON") || tokens.get(next).keyword("USING"));
    }

    private static String elementBaseSql(Token name) {
        return nameSql(name) + "." + nameSql(name);
    }

    private static String superBaseSql(String sql, List<Token> tokens, int start, int afterBase, int end, Scope scope) {
        Token first = tokens.get(start);
        boolean followedByDot = afterBase < end && isSymbol(tokens.get(afterBase), ".");
        if (afterBase == start + 1 && scope.isElementAliasForExpr(first.identifier(), followedByDot)) {
            return elementBaseSql(first);
        }
        return sql.substring(first.start(), tokens.get(afterBase - 1).end());
    }

    /** {@code ARRAY} is a usable alias in Redshift and a reserved word in PostgreSQL. */
    private static String nameSql(Token name) {
        return name.keyword("ARRAY") ? "\"array\"" : name.text();
    }

    private static Set<String> remapSuperColumns(Set<String> superCols, List<String> allCols,
                                                 List<String> renamedCols) {
        if (superCols == null || superCols.isEmpty()) {
            return Set.of();
        }
        if (allCols != null && !allCols.isEmpty()) {
            Set<String> remapped = new HashSet<>();
            int limit = Math.min(allCols.size(), renamedCols.size());
            for (int idx = 0; idx < limit; idx++) {
                if (superCols.contains(allCols.get(idx))) {
                    remapped.add(renamedCols.get(idx));
                }
            }
            return Collections.unmodifiableSet(remapped);
        }
        if (superCols.size() == 1 && renamedCols.size() == 1) {
            return Set.of(renamedCols.getFirst());
        }
        return superCols;
    }

    private static Set<String> resolveTableSuperColumns(TableParsed parsed,
                                                        Map<String, Set<String>> cteMap,
                                                        SuperColumnResolver resolver) {
        if (parsed.schema == null) {
            Set<String> cteCols = cteMap.get(parsed.table);
            if (cteCols != null) {
                return cteCols;
            }
        }
        Set<String> resolved = resolver.superColumns(parsed.schema, parsed.table);
        if (resolved == null || resolved.isEmpty()) {
            return Set.of();
        }
        return Collections.unmodifiableSet(new HashSet<>(resolved));
    }

    private static Set<String> inferQuerySuperColumns(List<Token> tokens, int start, int end,
                                                      SuperColumnResolver resolver,
                                                      Map<String, Set<String>> outerCtes,
                                                      Scope parentScope,
                                                      List<String> explicitCols,
                                                      int depth) {
        if (depth >= MAX_DEPTH || start >= end) {
            return Set.of();
        }
        Map<String, Set<String>> cteMap = new HashMap<>(outerCtes);
        int i = parseWithClause("", tokens, start, end, resolver, cteMap, parentScope, depth, null);
        if (i < 0) {
            return Set.of();
        }

        List<Range> branches = splitSetOperations(tokens, i, end);
        if (branches.isEmpty()) {
            return Set.of();
        }
        Range first = branches.getFirst();
        int bStart = first.start;
        while (bStart < first.end && isSymbol(tokens.get(bStart), "(")) {
            int close = closingParen(tokens, bStart, first.end);
            if (close == first.end - 1) {
                return inferQuerySuperColumns(tokens, bStart + 1, close, resolver,
                        cteMap, parentScope, explicitCols, depth + 1);
            }
            break;
        }
        if (bStart >= first.end || !tokens.get(bStart).keyword("SELECT")) {
            return Set.of();
        }
        Scope scope = new Scope(parentScope, cteMap);
        int fromIdx = findSelectFromKeyword(tokens, bStart + 1, first.end);
        if (fromIdx >= 0) {
            populateScopeFromClause("", tokens, fromIdx + 1, first.end, resolver, cteMap,
                    scope, depth + 1, new ArrayList<>(), false);
        }
        int selectEnd = fromIdx >= 0 ? fromIdx : findFirstClauseAfterSelect(tokens, bStart + 1, first.end);
        int listStart = skipSelectQuantifier(tokens, bStart + 1, selectEnd);

        List<Range> items = splitTopLevelComma(tokens, listStart, selectEnd);
        Set<String> result = new HashSet<>();
        for (int idx = 0; idx < items.size(); idx++) {
            Range item = items.get(idx);
            if (item.start >= item.end) {
                continue;
            }
            // SELECT *
            if (item.end - item.start == 1 && isSymbol(tokens.get(item.start), "*")) {
                Set<String> allSupers = scope.allSuperColumns();
                if (explicitCols != null && items.size() == 1) {
                    result.addAll(remapSuperColumns(allSupers, scope.allOrderedColumns(), explicitCols));
                } else {
                    result.addAll(allSupers);
                }
                continue;
            }
            // SELECT alias.*
            if (item.end - item.start == 3 && isIdent(tokens.get(item.start))
                    && isSymbol(tokens.get(item.start + 1), ".")
                    && isSymbol(tokens.get(item.start + 2), "*")) {
                String aliasName = tokens.get(item.start).identifier();
                Set<String> aliasSupers = scope.allSuperColumnsForAlias(aliasName);
                if (explicitCols != null && items.size() == 1) {
                    result.addAll(remapSuperColumns(aliasSupers, scope.orderedColumnsForAlias(aliasName),
                            explicitCols));
                } else {
                    result.addAll(aliasSupers);
                }
                continue;
            }

            // Detect explicit AS alias or trailing implicit alias
            List<Token> itemTokens = tokens.subList(item.start, item.end);
            int aliasIdx = aliasStart(itemTokens);
            String outputName = aliasIdx < itemTokens.size() ? itemTokens.getLast().identifier() : null;
            int exprEnd = item.start + aliasIdx;

            if (explicitCols != null && idx < explicitCols.size()) {
                outputName = explicitCols.get(idx);
            }

            if (isSuperSelectExpr(tokens, item.start, exprEnd, scope)) {
                if (outputName == null && exprEnd > item.start && isIdent(tokens.get(exprEnd - 1))) {
                    outputName = tokens.get(exprEnd - 1).identifier();
                }
                if (outputName != null) {
                    result.add(outputName);
                }
            }
        }
        return result.isEmpty() ? Set.of() : Collections.unmodifiableSet(result);
    }

    private static boolean isSuperSelectExpr(List<Token> tokens, int start, int end, Scope scope) {
        if (start >= end) {
            return false;
        }
        // Ends with ::super or ::pg_catalog.super
        if (end >= start + 3 && isDoubleColonAt(tokens, end - 3)
                && tokens.get(end - 1).identifier().equals("super")) {
            return true;
        }
        if (end >= start + 5 && isDoubleColonAt(tokens, end - 5)
                && tokens.get(end - 3).identifier().equals("pg_catalog")
                && isSymbol(tokens.get(end - 2), ".")
                && tokens.get(end - 1).identifier().equals("super")) {
            return true;
        }
        // JSON_PARSE(...) optionally followed by navigation steps
        if (tokens.get(start).keyword("JSON_PARSE") && start + 1 < end && isSymbol(tokens.get(start + 1), "(")) {
            int close = closingParen(tokens, start + 1, end);
            if (close == end - 1) {
                return true;
            }
            if (close > 0 && close + 1 < end && (isSymbol(tokens.get(close + 1), ".")
                    || isSymbol(tokens.get(close + 1), "["))) {
                return endsWithoutNonSuperCast(tokens, close + 1, end);
            }
        }
        // CAST(... AS super)
        if (tokens.get(start).keyword("CAST") && start + 1 < end && isSymbol(tokens.get(start + 1), "(")) {
            int close = closingParen(tokens, start + 1, end);
            if (close == end - 1 && tokens.get(close - 1).identifier().equals("super")) {
                return true;
            }
        }
        // Bare or qualified column, optionally followed by navigation steps
        if (isIdent(tokens.get(start))) {
            int baseLen = matchSuperBase(tokens, start, end, scope);
            if (baseLen > 0) {
                int after = start + baseLen;
                if (after == end) {
                    return true;
                }
                if (isSymbol(tokens.get(after), ".") || isSymbol(tokens.get(after), "[")) {
                    return endsWithoutNonSuperCast(tokens, after, end);
                }
            }
        }
        return false;
    }

    private static boolean endsWithoutNonSuperCast(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                depth--;
            } else if (depth == 0 && isDoubleColonAt(tokens, i)) {
                return false;
            }
        }
        return depth == 0;
    }

    private static void rewriteExpressions(String sql, List<Token> tokens, int start, int end,
                                           SuperColumnResolver resolver, Scope scope, int depth,
                                           List<Replacement> replacements) {
        if (depth >= MAX_DEPTH || start >= end) {
            return;
        }
        int i = start;
        while (i < end) {
            Token tok = tokens.get(i);
            if (tok.kind() == Kind.INVALID) {
                i++;
                continue;
            }

            // Skip AS <alias> identifier in SELECT list
            if (tok.keyword("AS") && i + 1 < end && isIdent(tokens.get(i + 1))) {
                i += 2;
                continue;
            }

            // CAST(expr AS type)
            if (tok.keyword("CAST") && i + 1 < end && isSymbol(tokens.get(i + 1), "(")) {
                int close = closingParen(tokens, i + 1, end);
                if (close > i + 2) {
                    int asIdx = findTopLevelKeyword(tokens, i + 2, close, "as");
                    if (asIdx > i + 2) {
                        LaxCast cast = parseLaxCastType(sql, tokens, asIdx + 1, close);
                        if (cast != null && cast.endIndex == close) {
                            String inner = tryRewriteSingleSuperExpr(sql, tokens, i + 2, asIdx,
                                    resolver, scope, depth + 1);
                            if (inner != null) {
                                String replacement = wrapLaxCast(inner, cast);
                                int nextAfter = close + 1;
                                // If cast type is super, we don't reach here (parseLaxCastType returns null).
                                replacements.add(new Replacement(tok.start(), tokens.get(close).end(), replacement));
                                i = nextAfter;
                                continue;
                            }
                        }
                        // Otherwise rewrite inside the CAST expression normally
                        rewriteExpressions(sql, tokens, i + 2, asIdx, resolver, scope, depth + 1, replacements);
                        i = close + 1;
                        continue;
                    }
                }
            }

            // Inline base: (expr::super) or (CAST(expr AS super)) followed by . or [
            if (isSymbol(tok, "(")) {
                int close = closingParen(tokens, i, end);
                if (close < 0) {
                    return;
                }
                if (containsSelectOrWith(tokens, i + 1, close)) {
                    rewriteStatement(sql, tokens, i + 1, close, resolver, scope.cteSuperColumns,
                            scope, depth + 1, replacements);
                    i = close + 1;
                    continue;
                }
                if (close + 1 < end
                        && (isSymbol(tokens.get(close + 1), ".")
                        || isSymbol(tokens.get(close + 1), "[")
                        || isDoubleColonAt(tokens, close + 1))
                        && isParenthesizedSuperExpr(tokens, i + 1, close, scope)) {
                    String innerSql = rewriteSubrange(sql, tokens, i + 1, close, resolver, scope, depth + 1);
                    int nextIdx = tryRewriteChainAndCast(sql, tokens, close + 1, end, tok.start(),
                            "(" + innerSql + ")", resolver, scope, depth, replacements);
                    if (nextIdx >= 0) {
                        i = nextIdx;
                        continue;
                    }
                }
                rewriteExpressions(sql, tokens, i + 1, close, resolver, scope, depth + 1, replacements);
                i = close + 1;
                continue;
            }

            // Inline base: JSON_PARSE(...) or pg_catalog.JSON_PARSE(...) followed by . or [ or ::type
            if (tok.keyword("JSON_PARSE") && i + 1 < end && isSymbol(tokens.get(i + 1), "(")) {
                int replaceStart = tok.start();
                boolean qualifiedOk = true;
                if (isPrecededByDot(tokens, i)) {
                    if (i >= 2 && tokens.get(i - 2).keyword("PG_CATALOG")) {
                        replaceStart = tokens.get(i - 2).start();
                    } else {
                        qualifiedOk = false;
                    }
                }
                if (qualifiedOk) {
                    int close = closingParen(tokens, i + 1, end);
                    if (close > 0) {
                        String innerSql = rewriteSubrange(sql, tokens, i + 2, close, resolver, scope, depth + 1);
                        String baseSql = sql.substring(replaceStart, tokens.get(i + 1).end()) + innerSql + ")";
                        int nextIdx = tryRewriteChainAndCast(sql, tokens, close + 1, end, replaceStart,
                                baseSql, resolver, scope, depth, replacements);
                        if (nextIdx >= 0) {
                            i = nextIdx;
                            continue;
                        }
                    }
                }
            }

            // Column base: schema.table.col, alias.col, or unqualified col
            if (isIdent(tok) && !isPrecededByDot(tokens, i)) {
                int baseLen = matchSuperBase(tokens, i, end, scope);
                if (baseLen > 0) {
                    int afterBase = i + baseLen;
                    String baseSql = superBaseSql(sql, tokens, i, afterBase, end, scope);
                    int nextIdx = tryRewriteChainAndCast(sql, tokens, afterBase, end, tok.start(),
                            baseSql, resolver, scope, depth, replacements);
                    if (nextIdx < 0 && baseLen == 1 && tok.keyword("ARRAY")) {
                        replacements.add(new Replacement(tok.start(), tok.end(), nameSql(tok)));
                    }
                    i = nextIdx >= 0 ? nextIdx : afterBase;
                    continue;
                }
            }

            i++;
        }
    }

    /**
     * Parses a leading {@code WITH [RECURSIVE]} clause into {@code cteMap}. When {@code replacements}
     * is non-null, each CTE body is also rewritten before its name enters {@code cteMap}.
     * Returns the index after the clause, or {@code -1} on an unclosed parenthesis.
     */
    private static int parseWithClause(String sql, List<Token> tokens, int start, int end,
                                       SuperColumnResolver resolver, Map<String, Set<String>> cteMap,
                                       Scope parentScope, int depth, List<Replacement> replacements) {
        if (start >= end || !tokens.get(start).keyword("WITH")) {
            return start;
        }
        int i = start + 1;
        if (i < end && tokens.get(i).keyword("RECURSIVE")) {
            i++;
        }
        while (i < end && isIdent(tokens.get(i))) {
            String cteName = tokens.get(i).identifier();
            i++;
            List<String> explicitCols = null;
            if (i < end && isSymbol(tokens.get(i), "(")) {
                int close = closingParen(tokens, i, end);
                if (close < 0) {
                    return -1;
                }
                explicitCols = parseColumnNameList(tokens, i + 1, close);
                i = close + 1;
            }
            while (i < end && !tokens.get(i).keyword("AS") && !isSymbol(tokens.get(i), "(")) {
                i++;
            }
            if (i < end && tokens.get(i).keyword("AS")) {
                i++;
            }
            while (i < end && (tokens.get(i).keyword("NOT") || tokens.get(i).keyword("MATERIALIZED"))) {
                i++;
            }
            if (i >= end || !isSymbol(tokens.get(i), "(")) {
                break;
            }
            int close = closingParen(tokens, i, end);
            if (close < 0) {
                return -1;
            }
            Set<String> cteSupers = inferQuerySuperColumns(tokens, i + 1, close, resolver,
                    cteMap, parentScope, explicitCols, depth + 1);
            if (replacements != null) {
                rewriteStatement(sql, tokens, i + 1, close, resolver, cteMap, parentScope, depth + 1, replacements);
            }
            cteMap.put(cteName, cteSupers);
            i = close + 1;
            if (i < end && isSymbol(tokens.get(i), ",")) {
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    private static int skipSelectQuantifier(List<Token> tokens, int start, int end) {
        int i = start;
        if (i < end && tokens.get(i).keyword("DISTINCT")) {
            i++;
            if (i + 1 < end && tokens.get(i).keyword("ON") && isSymbol(tokens.get(i + 1), "(")) {
                int close = closingParen(tokens, i + 1, end);
                if (close >= 0) {
                    i = close + 1;
                }
            }
        } else if (i < end && tokens.get(i).keyword("ALL")) {
            i++;
        }
        return i;
    }

    private static int tryRewriteChainAndCast(String sql, List<Token> tokens, int chainStart, int end,
                                              int replaceStart, String baseSql,
                                              SuperColumnResolver resolver, Scope scope, int depth,
                                              List<Replacement> replacements) {
        ChainResult chain = consumeNavigationChain(sql, tokens, chainStart, end, baseSql,
                resolver, scope, depth + 1);
        LaxCast lax = parsePostfixLaxCast(sql, tokens, chain.endIndex, end);
        if (!chain.navigated && lax == null) {
            return -1;
        }
        String result = chain.rewrittenSql;
        int nextIdx = chain.endIndex;
        if (lax != null) {
            result = wrapLaxCast(result, lax);
            nextIdx = lax.endIndex;
        }
        replacements.add(new Replacement(replaceStart, tokens.get(nextIdx - 1).end(), result));
        return nextIdx;
    }

    private static void rewriteSelectList(String sql, List<Token> tokens, int start, int end,
                                          SuperColumnResolver resolver, Scope scope, int depth,
                                          List<Replacement> replacements) {
        List<Range> items = splitTopLevelComma(tokens, start, end);
        for (Range item : items) {
            if (item.start >= item.end) {
                continue;
            }
            List<Token> itemTokens = tokens.subList(item.start, item.end);
            int aliasIdx = aliasStart(itemTokens);
            boolean hasAlias = aliasIdx < itemTokens.size();
            int exprEnd = item.start + aliasIdx;
            int beforeCount = replacements.size();
            rewriteExpressions(sql, tokens, item.start, item.end, resolver, scope, depth, replacements);
            if (!hasAlias && replacements.size() == beforeCount + 1) {
                Replacement only = replacements.get(beforeCount);
                int fullStart = tokens.get(item.start).start();
                int fullEnd = tokens.get(exprEnd - 1).end();
                if (only.start() == fullStart && only.end() == fullEnd) {
                    String label = PostgresColumnNames.of(tokens.subList(item.start, exprEnd));
                    if (!PostgresColumnNames.UNNAMED.equals(label)) {
                        replacements.set(beforeCount, new Replacement(
                                only.start(), only.end(), only.text() + " AS " + label));
                    }
                } else if (only.start() == fullStart && only.end() < fullEnd
                        && sql.startsWith("::", only.end())) {
                    String label = PostgresColumnNames.of(tokens.subList(item.start, exprEnd));
                    if (!PostgresColumnNames.UNNAMED.equals(label)) {
                        replacements.add(new Replacement(fullEnd, fullEnd, " AS " + label));
                    }
                }
            }
        }
    }

    private static String tryRewriteSingleSuperExpr(String sql, List<Token> tokens, int start, int end,
                                                    SuperColumnResolver resolver, Scope scope, int depth) {
        if (start >= end) {
            return null;
        }
        Token first = tokens.get(start);
        if (first.keyword("JSON_PARSE") && start + 1 < end && isSymbol(tokens.get(start + 1), "(")) {
            int close = closingParen(tokens, start + 1, end);
            if (close > 0) {
                String innerSql = rewriteSubrange(sql, tokens, start + 2, close, resolver, scope, depth + 1);
                String baseSql = sql.substring(first.start(), tokens.get(start + 1).end()) + innerSql + ")";
                ChainResult chain = consumeNavigationChain(sql, tokens, close + 1, end, baseSql,
                        resolver, scope, depth + 1);
                if (chain.endIndex == end) {
                    return chain.rewrittenSql;
                }
            }
            return null;
        }
        if (isSymbol(first, "(")) {
            int close = closingParen(tokens, start, end);
            if (close > 0 && isParenthesizedSuperExpr(tokens, start + 1, close, scope)) {
                String innerSql = rewriteSubrange(sql, tokens, start + 1, close, resolver, scope, depth + 1);
                String baseSql = "(" + innerSql + ")";
                ChainResult chain = consumeNavigationChain(sql, tokens, close + 1, end, baseSql,
                        resolver, scope, depth + 1);
                if (chain.endIndex == end) {
                    return chain.rewrittenSql;
                }
            }
            return null;
        }
        if (isIdent(first)) {
            int baseLen = matchSuperBase(tokens, start, end, scope);
            if (baseLen > 0) {
                int afterBase = start + baseLen;
                String baseSql = superBaseSql(sql, tokens, start, afterBase, end, scope);
                ChainResult chain = consumeNavigationChain(sql, tokens, afterBase, end, baseSql,
                        resolver, scope, depth + 1);
                if (chain.endIndex == end) {
                    return chain.rewrittenSql;
                }
            }
        }
        return null;
    }

    private static int matchSuperBase(List<Token> tokens, int i, int end, Scope scope) {
        // 0. element of an unnested array, which is a value and not a table
        if (isIdent(tokens.get(i))) {
            boolean followedByDot = i + 1 < end && isSymbol(tokens.get(i + 1), ".");
            if (scope.isElementAliasForExpr(tokens.get(i).identifier(), followedByDot)) {
                return i + 1 < end && isSymbol(tokens.get(i + 1), "(") ? 0 : 1;
            }
        }
        // 1. schema.table.col
        if (i + 4 < end && isIdent(tokens.get(i)) && isSymbol(tokens.get(i + 1), ".")
                && isIdent(tokens.get(i + 2)) && isSymbol(tokens.get(i + 3), ".")
                && isIdent(tokens.get(i + 4))) {
            String schema = tokens.get(i).identifier();
            String table = tokens.get(i + 2).identifier();
            String col = tokens.get(i + 4).identifier();
            if (scope.isSuperColumnOfQualified(schema, table, col)) {
                return 5;
            }
        }
        // 2. alias.col
        if (i + 2 < end && isIdent(tokens.get(i)) && isSymbol(tokens.get(i + 1), ".")
                && isIdent(tokens.get(i + 2))) {
            String alias = tokens.get(i).identifier();
            String col = tokens.get(i + 2).identifier();
            if (scope.isSuperColumnOfAlias(alias, col)) {
                return 3;
            }
        }
        // 3. unqualified col (only when not a table/alias name in scope)
        if (isIdent(tokens.get(i))) {
            String col = tokens.get(i).identifier();
            if (scope.isUnqualifiedSuperColumn(col)) {
                // Only treat unqualified col as SUPER base if followed by navigation (. or [),
                // postfix ::cast, or as the sole expression in CAST(... AS ...)
                if (i + 1 == end || isSymbol(tokens.get(i + 1), ".")
                        || isSymbol(tokens.get(i + 1), "[")
                        || isDoubleColonAt(tokens, i + 1)) {
                    return 1;
                }
            }
        }
        return 0;
    }

    private static ChainResult consumeNavigationChain(String sql, List<Token> tokens, int start, int end,
                                                      String accSql,
                                                      SuperColumnResolver resolver, Scope scope, int depth) {
        int i = start;
        String acc = accSql;
        boolean navigated = false;
        while (i < end) {
            int next = nextNavigationStep(tokens, i, end);
            if (next < 0) {
                break;
            }
            if (isSymbol(tokens.get(i), ".")) {
                Token field = tokens.get(i + 1);
                String key = field.kind() == Kind.IDENTIFIER
                        ? field.text().substring(1, field.text().length() - 1).replace("\"\"", "\"")
                        : field.identifier();
                acc = "floci_internal.super_field(" + acc + ", " + PostgresWire.quoteLiteral(key) + ")";
            } else {
                String subSql = rewriteSubrange(sql, tokens, i + 1, next - 1, resolver, scope, depth + 1);
                acc = "floci_internal.super_subscript(" + acc + ", " + subSql + ")";
            }
            navigated = true;
            i = next;
        }
        return new ChainResult(i, acc, navigated);
    }

    private static String rewriteSubrange(String sql, List<Token> tokens, int start, int end,
                                          SuperColumnResolver resolver, Scope scope, int depth) {
        if (start >= end) {
            return "";
        }
        int rangeStart = tokens.get(start).start();
        int rangeEnd = tokens.get(end - 1).end();
        List<Replacement> inner = new ArrayList<>();
        rewriteExpressions(sql, tokens, start, end, resolver, scope, depth, inner);
        if (inner.isEmpty()) {
            return sql.substring(rangeStart, rangeEnd);
        }
        List<Replacement> shifted = new ArrayList<>(inner.size());
        for (Replacement r : inner) {
            shifted.add(new Replacement(r.start() - rangeStart, r.end() - rangeStart, r.text()));
        }
        return applyReplacements(sql.substring(rangeStart, rangeEnd), shifted);
    }

    private static boolean isParenthesizedSuperExpr(List<Token> tokens, int start, int end, Scope scope) {
        return isSuperSelectExpr(tokens, start, end, scope);
    }

    private static LaxCast parsePostfixLaxCast(String sql, List<Token> tokens, int index, int end) {
        if (!isDoubleColonAt(tokens, index)) {
            return null;
        }
        return parseLaxCastType(sql, tokens, index + 2, end);
    }

    private static LaxCast parseLaxCastType(String sql, List<Token> tokens, int start, int end) {
        if (start >= end || tokens.get(start).kind() != Kind.WORD) {
            return null;
        }
        String first = tokens.get(start).identifier();
        int i = start + 1;
        String helperFn;
        boolean hasModifier = false;

        switch (first) {
            case "varchar", "nvarchar", "char", "nchar", "bpchar", "text" -> helperFn = "super_to_text";
            case "character" -> {
                if (i < end && tokens.get(i).keyword("VARYING")) {
                    i++;
                }
                helperFn = "super_to_text";
            }
            case "int2", "smallint" -> helperFn = "super_to_int2";
            case "int", "int4", "integer" -> helperFn = "super_to_int4";
            case "int8", "bigint" -> helperFn = "super_to_int8";
            case "numeric", "decimal" -> helperFn = "super_to_numeric";
            case "float4", "real" -> helperFn = "super_to_float4";
            case "float8", "float" -> helperFn = "super_to_float8";
            case "double" -> {
                if (i < end && tokens.get(i).keyword("PRECISION")) {
                    i++;
                }
                helperFn = "super_to_float8";
            }
            case "bool", "boolean" -> helperFn = "super_to_bool";
            case "date" -> helperFn = "super_to_date";
            case "timestamptz" -> helperFn = "super_to_timestamptz";
            case "timestamp" -> {
                if (i < end && isSymbol(tokens.get(i), "(")) {
                    int close = closingParen(tokens, i, end);
                    if (close < 0) {
                        return null;
                    }
                    hasModifier = true;
                    i = close + 1;
                }
                if (i + 2 < end && tokens.get(i).keyword("WITH")
                        && tokens.get(i + 1).keyword("TIME")
                        && tokens.get(i + 2).keyword("ZONE")) {
                    i += 3;
                    helperFn = "super_to_timestamptz";
                } else if (i + 2 < end && tokens.get(i).keyword("WITHOUT")
                        && tokens.get(i + 1).keyword("TIME")
                        && tokens.get(i + 2).keyword("ZONE")) {
                    i += 3;
                    helperFn = "super_to_timestamp";
                } else {
                    helperFn = "super_to_timestamp";
                }
            }
            default -> {
                return null;
            }
        }

        // Optional type modifier like (20) or (10, 2)
        if (!hasModifier && i < end && isSymbol(tokens.get(i), "(")) {
            int close = closingParen(tokens, i, end);
            if (close < 0) {
                return null;
            }
            hasModifier = true;
            i = close + 1;
        }
        // Leave array casts like ::text[] or ::int[] untouched
        if (i < end && isSymbol(tokens.get(i), "[")) {
            return null;
        }
        String fullTypeSql = sql.substring(tokens.get(start).start(), tokens.get(i - 1).end());
        Integer numericPrecision = null;
        Integer numericScale = null;
        if (hasModifier && "super_to_numeric".equals(helperFn)) {
            int openParen = -1;
            for (int k = start; k < i; k++) {
                if (isSymbol(tokens.get(k), "(")) {
                    openParen = k;
                    break;
                }
            }
            if (openParen >= 0) {
                int closeParen = closingParen(tokens, openParen, i);
                if (closeParen > openParen + 1) {
                    List<Range> args = splitTopLevelComma(tokens, openParen + 1, closeParen);
                    if (!args.isEmpty() && args.getFirst().end - args.getFirst().start == 1) {
                        try {
                            numericPrecision = Integer.parseInt(tokens.get(args.getFirst().start).text());
                            numericScale = args.size() >= 2 && args.get(1).end - args.get(1).start == 1
                                    ? Integer.parseInt(tokens.get(args.get(1).start).text())
                                    : 0;
                        } catch (NumberFormatException ignored) {
                            numericPrecision = null;
                            numericScale = null;
                        }
                    }
                }
            }
        }
        return new LaxCast(helperFn, fullTypeSql, hasModifier, numericPrecision, numericScale, i);
    }

    private static String wrapLaxCast(String exprSql, LaxCast cast) {
        if (cast.numericPrecision != null) {
            String call = "floci_internal." + cast.helperFn
                    + "(" + exprSql + ", " + cast.numericPrecision + ", " + cast.numericScale + ")";
            return "(" + call + ")::" + cast.fullTypeSql;
        }
        String call = "floci_internal." + cast.helperFn + "(" + exprSql + ")";
        if (cast.hasModifier) {
            return "(" + call + ")::" + cast.fullTypeSql;
        }
        return call;
    }

    private static String applyReplacements(String sql, List<Replacement> replacements) {
        if (replacements.isEmpty()) {
            return sql;
        }
        replacements.sort((a, b) -> {
            int cmp = Integer.compare(a.start(), b.start());
            return cmp != 0 ? cmp : Integer.compare(b.end(), a.end());
        });
        List<Replacement> filtered = new ArrayList<>(replacements.size());
        int cursor = 0;
        for (Replacement r : replacements) {
            if (r.start() < cursor) {
                continue;
            }
            filtered.add(r);
            cursor = r.end();
        }
        return RedshiftDateSqlRewriter.applyReplacements(sql, filtered);
    }

    private static List<Range> splitSetOperations(List<Token> tokens, int start, int end) {
        List<Range> branches = new ArrayList<>();
        int branchStart = start;
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(")) {
                depth++;
            } else if (isSymbol(t, ")")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && !isPrecededByDot(tokens, i) && isSetOperator(t)) {
                branches.add(new Range(branchStart, i));
                i++;
                if (i < end && (tokens.get(i).keyword("ALL") || tokens.get(i).keyword("DISTINCT"))) {
                    i++;
                }
                branchStart = i;
                i--;
            }
        }
        branches.add(new Range(branchStart, end));
        return branches;
    }

    private static List<Range> splitTopLevelComma(List<Token> tokens, int start, int end) {
        List<Range> items = new ArrayList<>();
        int itemStart = start;
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && isSymbol(t, ",")) {
                items.add(new Range(itemStart, i));
                itemStart = i + 1;
            }
        }
        items.add(new Range(itemStart, end));
        return items;
    }

    private static List<String> parseColumnNameList(List<Token> tokens, int start, int end) {
        List<String> cols = new ArrayList<>();
        for (int i = start; i < end; i++) {
            if (isIdent(tokens.get(i))) {
                cols.add(tokens.get(i).identifier());
            }
        }
        return cols;
    }

    private static int findSelectFromKeyword(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && !isPrecededByDot(tokens, i)) {
                if (t.keyword("FROM")) {
                    return i;
                }
                if (CLAUSE_TERMINATORS.contains(t.identifier()) && t.kind() == Kind.WORD
                        && !t.keyword("SET")) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static int findFirstClauseAfterSelect(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && !isPrecededByDot(tokens, i)
                    && t.kind() == Kind.WORD && CLAUSE_TERMINATORS.contains(t.identifier())) {
                return i;
            }
        }
        return end;
    }

    private static int findOnClauseEnd(List<Token> tokens, int start, int end) {
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                if (depth == 0) {
                    return i;
                }
                depth--;
            } else if (depth == 0 && !isPrecededByDot(tokens, i)) {
                if (isSymbol(t, ",") || isJoinKeyword(t) || isSetOperator(t)
                        || t.keyword("WHERE") || t.keyword("GROUP") || t.keyword("HAVING")
                        || t.keyword("ORDER") || t.keyword("LIMIT") || t.keyword("OFFSET")
                        || t.keyword("FETCH") || t.keyword("WINDOW") || t.keyword("RETURNING")
                        || t.keyword("FOR")) {
                    return i;
                }
            }
        }
        return end;
    }

    private static int findTopLevelKeyword(List<Token> tokens, int start, int end, String keyword) {
        int depth = 0;
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (isSymbol(t, "(") || isSymbol(t, "[")) {
                depth++;
            } else if (isSymbol(t, ")") || isSymbol(t, "]")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && !isPrecededByDot(tokens, i) && t.keyword(keyword)) {
                return i;
            }
        }
        return -1;
    }

    private static int findMatchingBracket(List<Token> tokens, int openIndex, int end) {
        int depth = 0;
        for (int i = openIndex; i < end; i++) {
            if (isSymbol(tokens.get(i), "[")) {
                depth++;
            } else if (isSymbol(tokens.get(i), "]")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static boolean containsSelectOrWith(List<Token> tokens, int start, int end) {
        for (int i = start; i < end; i++) {
            Token t = tokens.get(i);
            if (t.keyword("SELECT") || t.keyword("WITH")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIdent(Token tok) {
        return tok.kind() == Kind.WORD || tok.kind() == Kind.IDENTIFIER;
    }

    private static boolean isDoubleColonAt(List<Token> tokens, int i) {
        return i + 1 < tokens.size()
                && isSymbol(tokens.get(i), ":")
                && isSymbol(tokens.get(i + 1), ":")
                && tokens.get(i).end() == tokens.get(i + 1).start();
    }

    private static boolean isPrecededByDot(List<Token> tokens, int i) {
        return i > 0 && isSymbol(tokens.get(i - 1), ".");
    }

    private static boolean isStopWord(Token tok) {
        return tok.kind() == Kind.WORD && TableAliasKeywords.isKeyword(tok.text());
    }

    private static boolean isJoinKeyword(Token tok) {
        return tok.kind() == Kind.WORD && JOIN_KEYWORDS.contains(tok.identifier());
    }

    private static boolean isSetOperator(Token tok) {
        return tok.kind() == Kind.WORD && SET_OPERATORS.contains(tok.identifier());
    }
}
