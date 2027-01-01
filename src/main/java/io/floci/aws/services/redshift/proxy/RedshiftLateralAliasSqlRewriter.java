package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;
import io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.BlockClauses;
import io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.FromClause;
import io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.FromRelation;
import io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.ParsedItem;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;
import io.floci.aws.services.redshift.spectrum.BackendSql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static io.floci.aws.services.redshift.proxy.RedshiftAggregateSqlRewriter.closingParen;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.applyReplacements;
import static io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.isSymbol;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.aliasStart;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.columnReferences;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.computeDepths;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.extractFromRelations;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.hasInvalidOrUnclosedToken;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.isIdentifierLike;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.normalizeOutputName;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.parseIdentifierList;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.parseSelectBlock;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.parseSelectItem;
import static io.floci.aws.services.redshift.proxy.RedshiftQualifySqlRewriter.splitTopLevelCommas;

/**
 * Inlines Redshift's lateral column alias references, as in {@code SELECT amt * 2 AS d, d + 1 AS e FROM ev}, where
 * PostgreSQL only knows an alias outside the select list.
 *
 * <p>A {@code FROM} column of the same name takes priority over the alias, so an alias is inlined only when every
 * column of {@code FROM} is known and none has its name. When the columns of a relation cannot be determined, the
 * statement is left as it is: it may be one that PostgreSQL already runs, with the column. A column that a correlated
 * subquery can read from the query around it is kept for the same reason.
 */
public final class RedshiftLateralAliasSqlRewriter {

    private static final Pattern PROBE = Pattern.compile("(?is)\\bselect\\b.*,");

    /** Each reference can double the text, so a chain of aliases could otherwise exhaust memory. */
    private static final int MAX_EXPANDED_LENGTH = 1 << 20;

    private final String sql;
    private final List<Token> tokens;
    private final int[] depths;
    private final SuperColumnResolver catalog;
    private final Map<Integer, Columns> fromColumns = new HashMap<>();
    private final Map<Integer, Columns> selectColumns = new HashMap<>();

    /** The column names of a relation in order, which are all of them only when {@code complete}. */
    private record Columns(List<String> names, boolean complete) {
        static final Columns UNKNOWN = new Columns(List.of(), false);
        static final Columns NONE = new Columns(List.of(), true);
    }

    private RedshiftLateralAliasSqlRewriter(String sql, SuperColumnResolver catalog) {
        this.sql = sql;
        this.tokens = RedshiftAuditSql.tokens(sql);
        this.depths = computeDepths(tokens);
        this.catalog = catalog;
    }

    /** Whether a select list reads a name that is also an earlier alias of the same list. */
    static boolean hasLateralReference(String sql) {
        if (sql == null || !PROBE.matcher(sql).find()) {
            return false;
        }
        String plain = RedshiftTopSqlRewriter.rewrite(sql);
        RedshiftLateralAliasSqlRewriter query = new RedshiftLateralAliasSqlRewriter(plain, null);
        if (hasInvalidOrUnclosedToken(plain, query.tokens)) {
            return false;
        }
        for (int i = 0; i < query.tokens.size(); i++) {
            if (query.tokens.get(i).keyword("SELECT") && query.blockHasLateralReference(i)) {
                return true;
            }
        }
        return false;
    }

    /** Inlines the lateral references in {@code sql}, asking {@code backend} for the columns of its tables. */
    public static String rewrite(String sql, BackendSql backend) {
        if (!hasLateralReference(sql)) {
            return sql;
        }
        return rewrite(sql, SuperCatalogLookup.resolve(RedshiftSuperSqlRewriter.extractTableReferences(sql), backend));
    }

    static String rewrite(String sql, SuperColumnResolver catalog) {
        if (!hasLateralReference(sql)) {
            return sql;
        }
        // A plain select list, and the same order as in RedshiftSqlInterceptor.
        String current = RedshiftTopSqlRewriter.rewrite(sql);
        boolean changed = false;
        RedshiftLateralAliasSqlRewriter query = new RedshiftLateralAliasSqlRewriter(current, catalog);
        // Backwards, so that a subquery is rewritten before an alias copies it, and the tokens before it stay in place.
        for (int i = query.tokens.size() - 1; i >= 0; i--) {
            if (!query.tokens.get(i).keyword("SELECT")) {
                continue;
            }
            List<Replacement> replacements = query.inlineAliases(i);
            if (replacements.isEmpty()) {
                continue;
            }
            long length = current.length();
            for (Replacement replacement : replacements) {
                length += replacement.text().length();
            }
            if (length > MAX_EXPANDED_LENGTH) {
                return sql;
            }
            current = applyReplacements(current, replacements);
            query = new RedshiftLateralAliasSqlRewriter(current, catalog);
            changed = true;
        }
        return changed ? current : sql;
    }

    private boolean blockHasLateralReference(int selectIdx) {
        Set<String> aliases = new HashSet<>();
        for (List<Token> item : selectList(selectIdx)) {
            int aliasStart = aliasStart(item);
            List<Token> expression = item.subList(0, aliasStart);
            for (Token reference : unqualifiedReferences(expression)) {
                if (aliases.contains(reference.identifier())) {
                    return true;
                }
            }
            if (aliasStart < item.size()) {
                aliases.add(item.getLast().identifier());
            }
        }
        return false;
    }

    /** One replacement for each item of the select list that refers to an earlier alias. */
    private List<Replacement> inlineAliases(int selectIdx) {
        List<Replacement> replacements = new ArrayList<>();
        Map<String, String> aliases = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (List<Token> item : selectList(selectIdx)) {
            if (item.isEmpty()) {
                return List.of();
            }
            int aliasStart = aliasStart(item);
            List<Token> expression = item.subList(0, aliasStart);
            int start = expression.getFirst().start();
            int end = expression.getLast().end();
            List<Replacement> references = new ArrayList<>();
            long length = end - start;
            for (Token reference : unqualifiedReferences(expression)) {
                String name = reference.identifier();
                String inlined = aliases.get(name);
                if (inlined != null && !mayNameColumn(selectIdx, name)) {
                    references.add(new Replacement(reference.start() - start, reference.end() - start,
                            "(" + inlined + ")"));
                    length += inlined.length() + 2L;
                }
            }
            if (length > MAX_EXPANDED_LENGTH) {
                return List.of();
            }
            String text = sql.substring(start, end);
            boolean hasAlias = aliasStart < item.size();
            if (!references.isEmpty()) {
                text = applyReplacements(text, references);
                replacements.add(new Replacement(start, end,
                        hasAlias ? text : text + " AS " + PostgresColumnNames.of(expression)));
            }
            if (hasAlias) {
                String alias = item.getLast().identifier();
                if (seen.add(alias)) {
                    aliases.put(alias, text);
                } else {
                    aliases.remove(alias);
                }
            }
        }
        return replacements;
    }

    private static List<Token> unqualifiedReferences(List<Token> expression) {
        List<Token> references = new ArrayList<>();
        for (int i : columnReferences(expression)) {
            if (i == 0 || !isSymbol(expression.get(i - 1), ".")) {
                references.add(expression.get(i));
            }
        }
        return references;
    }

    private BlockClauses block(int selectIdx) {
        return parseSelectBlock(sql, tokens, depths, selectIdx, false);
    }

    private List<List<Token>> selectList(int selectIdx) {
        BlockClauses block = block(selectIdx);
        if (block == null) {
            return List.of();
        }
        int from = selectIdx + 1;
        while (from < tokens.size() && tokens.get(from).start() < block.selectListStart()) {
            from++;
        }
        int to = from;
        while (to < tokens.size() && tokens.get(to).end() <= block.selectListEnd()) {
            to++;
        }
        return splitTopLevelCommas(tokens.subList(from, to));
    }

    /** Whether the name is, or could be, a column of {@code FROM} here or in a query around this subquery. */
    private boolean mayNameColumn(int selectIdx, String name) {
        for (int i = selectIdx; i >= 0; i = enclosingSelect(i)) {
            Columns columns = fromColumns(i);
            if (!columns.complete() || columns.names().contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** The {@code SELECT} whose columns a subquery in an expression can read, or -1. One in {@code FROM} reads none. */
    private int enclosingSelect(int selectIdx) {
        int position = tokens.get(selectIdx).start();
        int depth = depths[selectIdx];
        for (int i = selectIdx - 1; i >= 0 && !isSymbol(tokens.get(i), ";"); i--) {
            if (depths[i] < depth) {
                depth = depths[i];
                // the parenthesis itself, whose own level is the one around the subquery
                continue;
            }
            if (depths[i] != depth || depth == depths[selectIdx] || !tokens.get(i).keyword("SELECT")) {
                continue;
            }
            BlockClauses block = block(i);
            if (block == null || position >= block.blockEnd()) {
                return -1;
            }
            boolean inFrom = block.fromSpan() != null
                    && position >= block.fromSpan().start() && position < block.fromSpan().end();
            return inFrom ? -1 : i;
        }
        return -1;
    }

    private Columns fromColumns(int selectIdx) {
        Columns known = fromColumns.get(selectIdx);
        if (known == null) {
            known = readFromColumns(selectIdx);
            fromColumns.put(selectIdx, known);
        }
        return known;
    }

    private Columns readFromColumns(int selectIdx) {
        BlockClauses block = block(selectIdx);
        if (block == null) {
            return Columns.UNKNOWN;
        }
        if (block.fromTokenStart() < 0) {
            return Columns.NONE;
        }
        FromClause from = extractFromRelations(sql, tokens, depths, block, Map.of());
        if (from == null) {
            return Columns.UNKNOWN;
        }
        List<Columns> relations = new ArrayList<>();
        for (FromRelation relation : from.relations()) {
            relations.add(relationColumns(relation, selectIdx));
        }
        return concat(relations);
    }

    private static Columns concat(List<Columns> parts) {
        List<String> names = new ArrayList<>();
        boolean complete = true;
        for (Columns part : parts) {
            names.addAll(part.names());
            complete &= part.complete();
        }
        return new Columns(names, complete);
    }

    private Columns relationColumns(FromRelation relation, int selectIdx) {
        Columns columns;
        if (relation.bodyStart() >= 0) {
            columns = queryColumns(relation.bodyStart());
        } else if (relation.table() != null) {
            columns = tableColumns(relation.table(), selectIdx);
        } else {
            return relation.columnAliases() == null ? Columns.UNKNOWN : renamed(Columns.NONE, relation.columnAliases());
        }
        return renamed(columns, relation.columnAliases());
    }

    private static Columns renamed(Columns columns, List<String> aliases) {
        if (aliases == null) {
            return columns;
        }
        List<String> names = new ArrayList<>();
        for (String alias : aliases) {
            names.add(normalizeOutputName(alias));
        }
        if (columns.names().size() > names.size()) {
            names.addAll(columns.names().subList(names.size(), columns.names().size()));
        }
        return new Columns(names, columns.complete());
    }

    private Columns tableColumns(TableRef table, int selectIdx) {
        if (table.schema() == null) {
            Columns cte = cteColumns(table.table(), selectIdx);
            if (cte != null) {
                return cte;
            }
        }
        List<String> names = catalog.allColumns(table.schema(), table.table());
        return names.isEmpty() ? Columns.UNKNOWN : new Columns(names, true);
    }

    /** The columns of the nearest common table expression of that name visible at the token, or {@code null}. */
    private Columns cteColumns(String name, int position) {
        int depth = depths[position];
        for (int i = position - 1; i >= 0 && !isSymbol(tokens.get(i), ";"); i--) {
            depth = Math.min(depth, depths[i]);
            if (depths[i] == depth && tokens.get(i).keyword("WITH")) {
                Columns columns = cteColumns(name, i, position);
                if (columns != null) {
                    return columns;
                }
            }
        }
        return null;
    }

    private Columns cteColumns(String name, int withIdx, int position) {
        int i = withIdx + 1;
        boolean recursive = tokens.get(i).keyword("RECURSIVE");
        if (recursive) {
            i++;
        }
        while (i < position && isIdentifierLike(tokens.get(i))) {
            boolean named = tokens.get(i).identifier().equals(name);
            i++;
            List<String> aliases = null;
            if (isSymbol(tokens.get(i), "(")) {
                int close = closingParen(tokens, i, tokens.size());
                if (close < 0) {
                    return null;
                }
                aliases = parseIdentifierList(tokens.subList(i + 1, close));
                i = close + 1;
            }
            if (i >= position || !tokens.get(i).keyword("AS")) {
                return null;
            }
            i++;
            while (i < position && (tokens.get(i).keyword("NOT") || tokens.get(i).keyword("MATERIALIZED"))) {
                i++;
            }
            if (i >= position || !isSymbol(tokens.get(i), "(")) {
                return null;
            }
            int close = closingParen(tokens, i, tokens.size());
            boolean visible = close >= 0 && close < position;
            if (named && (visible || recursive)) {
                return renamed(queryColumns(i + 1), aliases);
            }
            if (!visible || !isSymbol(tokens.get(close + 1), ",")) {
                return null;
            }
            i = close + 2;
        }
        return null;
    }

    /** The output columns of the query that starts at the token, which are unknown for a parenthesized join. */
    private Columns queryColumns(int start) {
        int i = start;
        while (i < tokens.size() && isSymbol(tokens.get(i), "(")) {
            i++;
        }
        if (i >= tokens.size()) {
            return Columns.UNKNOWN;
        }
        if (tokens.get(i).keyword("WITH")) {
            int depth = depths[i];
            while (i < tokens.size() && depths[i] >= depth
                    && !(depths[i] == depth && tokens.get(i).keyword("SELECT"))) {
                i++;
            }
        }
        if (i < tokens.size() && tokens.get(i).keyword("VALUES")) {
            return valuesColumns(i);
        }
        if (i >= tokens.size() || !tokens.get(i).keyword("SELECT")) {
            return Columns.UNKNOWN;
        }
        Columns known = selectColumns.get(i);
        if (known == null) {
            // ends a recursive common table expression that reads itself
            selectColumns.put(i, Columns.UNKNOWN);
            known = readSelectColumns(i);
            selectColumns.put(i, known);
        }
        return known;
    }

    private Columns valuesColumns(int valuesIdx) {
        int open = valuesIdx + 1;
        int close = open < tokens.size() && isSymbol(tokens.get(open), "(")
                ? closingParen(tokens, open, tokens.size()) : -1;
        if (close < 0) {
            return Columns.UNKNOWN;
        }
        List<String> names = new ArrayList<>();
        int count = splitTopLevelCommas(tokens.subList(open + 1, close)).size();
        for (int i = 1; i <= count; i++) {
            names.add("column" + i);
        }
        return new Columns(names, true);
    }

    private Columns readSelectColumns(int selectIdx) {
        List<List<Token>> items = selectList(selectIdx);
        if (items.isEmpty()) {
            return Columns.UNKNOWN;
        }
        List<Columns> parts = new ArrayList<>();
        for (List<Token> item : items) {
            ParsedItem parsed = item.isEmpty() ? null : parseSelectItem(sql, item);
            if (parsed == null) {
                return Columns.UNKNOWN;
            }
            if (parsed.isStar()) {
                parts.add(fromColumns(selectIdx));
            } else if (parsed.isQualifiedStar()) {
                parts.add(qualifiedStarColumns(parsed.starQualifier(), selectIdx));
            } else {
                parts.add(new Columns(List.of(parsed.normalizedOutputName()), true));
            }
        }
        return concat(parts);
    }

    private Columns qualifiedStarColumns(String qualifier, int selectIdx) {
        BlockClauses block = block(selectIdx);
        FromClause from = block == null ? null : extractFromRelations(sql, tokens, depths, block, Map.of());
        if (from != null) {
            for (FromRelation relation : from.relations()) {
                if (normalizeOutputName(relation.alias()).equals(normalizeOutputName(qualifier))) {
                    return relationColumns(relation, selectIdx);
                }
            }
        }
        return Columns.UNKNOWN;
    }
}
