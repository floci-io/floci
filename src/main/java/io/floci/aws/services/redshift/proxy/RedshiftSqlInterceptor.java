package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.SqlParameterParser;
import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites Redshift-specific table DDL so a plain PostgreSQL backend accepts it, reads of
 * {@code pg_attrdef.adsrc} (which Redshift keeps and PostgreSQL 12 removed), {@code SELECT TOP n} via
 * {@link RedshiftTopSqlRewriter}, Redshift {@code QUALIFY} clauses via {@link RedshiftQualifySqlRewriter},
 * Redshift date
 * syntax ({@code DATEADD}, {@code DATEDIFF}, {@code DATE_PART} bare datepart keywords and bare {@code SYSDATE}) via
 * {@link RedshiftDateSqlRewriter}, Redshift conditional expressions ({@code NVL}, {@code NVL2},
 * {@code DECODE}) via {@link RedshiftConditionalSqlRewriter}, and the aggregate syntax PostgreSQL lacks
 * ({@code LISTAGG}, {@code RATIO_TO_REPORT}, {@code APPROXIMATE COUNT}) via {@link RedshiftAggregateSqlRewriter}.
 *
 * <p>The rewrite is deliberately narrow so the "fail-open" contract stays honest:
 * we must never silently drop a column or clause from a statement we do not
 * fully understand:
 * <ul>
 *   <li>It only runs when the statement's first keyword is {@code CREATE TABLE}
 *       or {@code ALTER TABLE}. A {@code SELECT}, an {@code INSERT}, a function
 *       body or a string literal that merely contains {@code DISTKEY} is
 *       returned untouched.</li>
 *   <li>Single-quoted string literals are masked out before any pattern runs, so
 *       a {@code DEFAULT 'a,)'} or {@code CHECK (x <> 'SORTKEY')} is never
 *       mangled, including the second statement of a multi-statement {@code 'Q'}
 *       whose batch begins with a {@code CREATE TABLE}.</li>
 *   <li>Table-level {@code DISTKEY}/{@code SORTKEY} without parentheses is only
 *       stripped after the column-list's closing {@code )}, not when it looks
 *       like a column definition.</li>
 *   <li>{@code ENCODE} is only stripped when followed by a real Redshift column
 *       encoding (or {@code AUTO}), so a column literally named {@code encode} of
 *       an ordinary type survives.</li>
 * </ul>
 * Statement splitting, comment stripping for statement probes, and string-literal
 * masking delegate to {@link SqlParameterParser} with {@link SqlParameterParser.Options#REDSHIFT},
 * so comments (including nested block comments), double-quoted identifiers,
 * escape strings ({@code E'...'}), and dollar-quoted literals
 * ({@code $$ ... $$}, {@code $tag$ ... $tag$}) are handled consistently.
 * Comments and double-quoted identifiers are kept in place so table DDL and
 * {@code pg_attrdef} rewrites continue to see them, while semicolons inside
 * comments, literals, or quoted identifiers never split a statement.
 * Any unrecognized clause fails safe: the unrewritten statement reaches
 * PostgreSQL, which returns its own syntax error. The residual ambiguity
 * (a column named {@code distkey}/{@code sortkey}/{@code encode} whose declared
 * type is itself the bare keyword that would follow such a constraint)
 * describes no valid PostgreSQL type, so in practice nothing legitimate is
 * dropped.
 */
public final class RedshiftSqlInterceptor {

    /** Leading whitespace / SQL comments, then CREATE|ALTER ... TABLE. */
    private static final Pattern TABLE_DDL_PROBE = Pattern.compile(
            "(?is)^\\s*(?:(?:--[^\\n]*\\n)|(?:/\\*.*?\\*/)|\\s)*(?:CREATE|ALTER)\\s+(?:(?:GLOBAL|LOCAL)\\s+)?"
                    + "(?:(?:TEMP|TEMPORARY|UNLOGGED)\\s+)?TABLE\\b");

    private static final Pattern DISTSTYLE_PATTERN = Pattern.compile("(?i)\\bDISTSTYLE\\s+(ALL|EVEN|KEY|AUTO)\\b");
    private static final Pattern DISTKEY_PAREN_PATTERN = Pattern.compile("(?i)\\bDISTKEY\\s*\\([^)]*\\)");
    private static final Pattern SORTKEY_PAREN_PATTERN = Pattern.compile("(?i)\\b(?:COMPOUND|INTERLEAVED)?\\s*SORTKEY\\s*\\([^)]*\\)");
    /** Table-level {@code DISTKEY col} / {@code SORTKEY col}: only after the column list closes. */
    private static final Pattern TABLE_LEVEL_KEY_IDENT_PATTERN = Pattern.compile(
            "(?i)(?<=\\))\\s*(?:COMPOUND\\s+|INTERLEAVED\\s+)?(?:DISTKEY|SORTKEY)\\s+\"?[a-zA-Z_]\\w*\"?(?=\\s*(?:[;]|\\b(?:DISTSTYLE|DISTKEY|SORTKEY|ENCODE)\\b|$))");
    /**
     * Bare {@code DISTKEY} / {@code SORTKEY} as a column-level attribute: it sits
     * right after the column type and is followed by a comma, the closing paren of
     * the column list, another column attribute ({@code ENCODE ...}), or a column
     * constraint ({@code NOT NULL}, {@code PRIMARY KEY}, etc.). The trailing
     * lookahead is what stops this from matching a column literally <em>named</em>
     * {@code distkey} (which would be followed by its type).
     */
    private static final Pattern KEY_COLUMN_CONSTRAINT_PATTERN = Pattern.compile(
            "(?i)\\s+(?:COMPOUND\\s+|INTERLEAVED\\s+)?(?:DISTKEY|SORTKEY)\\s*(?=[,)]|\\s+(?:ENCODE|DISTKEY|SORTKEY|NOT\\s+NULL|NULL|UNIQUE|PRIMARY\\s+KEY|REFERENCES|DEFAULT|COLLATE|CHECK|CONSTRAINT|IDENTITY|GENERATED)\\b)");
    /** {@code ENCODE <codec>} where {@code <codec>} is an actual Redshift column encoding or {@code AUTO}. */
    private static final Pattern ENCODE_PATTERN = Pattern.compile(
            "(?i)\\bENCODE\\s+(RAW|AZ64|BYTEDICT|DELTA32K|DELTA|LZO|MOSTLY8|MOSTLY16|MOSTLY32|RUNLENGTH|TEXT255|TEXT32K|ZSTD|AUTO)\\b");
    /** Whitespace and SQL comments, which may sit between the parts of a column definition. */
    private static final String GAP = "(?:\\s|/\\*.*?\\*/|--[^\\n]*(?:\\n|$))";
    /**
     * {@code VARBYTE(n)}, {@code VARBINARY(n)} and {@code BINARY VARYING(n)}, and the two aliases without a length, as
     * the type of a column: the {@code varbyte} domain takes no length, and PostgreSQL has no type of the other names.
     * A type is only the word after a column's name, and a column's definition only starts after the {@code (} or
     * {@code ,} of a column list or after {@code ADD [COLUMN] [IF NOT EXISTS]}. A column called {@code varbinary}, a
     * {@code RENAME COLUMN a TO varbinary} and the like are never in that position. Group 1 is what leads up to the
     * type, kept as it is.
     */
    private static final Pattern VARBYTE_TYPE_PATTERN = Pattern.compile(
            "(?is)((?:[(,]|\\bADD\\s+(?:COLUMN\\s+)?+(?:IF\\s+NOT\\s+EXISTS\\s+)?+)" + GAP + "*(?:\"[^\"]+\"|\\w+)" + GAP + "+)"
                    + "(?:VARBYTE|VARBINARY|BINARY\\s+VARYING)(?:\\s*\\(\\s*\\d+\\s*\\))?(?=[\\s,)]|/\\*|--|$)");
    /** A table made from a query has no column types to rewrite, only select lists whose aliases could look like one. */
    private static final Pattern TABLE_FROM_QUERY_PATTERN = Pattern.compile("(?is)\\bAS\\s*\\(?\\s*(?:SELECT|WITH)\\b");
    private static final Pattern DOUBLE_COMMA_PATTERN = Pattern.compile(",(?:\\s*,)+");
    private static final Pattern COMMA_CLOSE_PAREN_PATTERN = Pattern.compile(",\\s*\\)");
    /** A query of the default-value catalog, which still has {@code adsrc} on Redshift. */
    private static final Pattern PG_ATTRDEF_PROBE = Pattern.compile("(?i)\\bpg_attrdef\\b");
    /** An identifier, quoted (with {@code ""} for a quote inside it) or not. */
    private static final String IDENT = "(?:\"(?:[^\"]|\"\")+\"|[A-Za-z_][\\w$]*)";
    private static final Pattern IDENT_PATTERN = Pattern.compile(IDENT);
    /**
     * {@code pg_attrdef.adsrc}, qualified or bare. PostgreSQL 12 removed the column, and
     * {@code pg_get_expr(adbin, adrelid)} returns the same text.
     */
    private static final Pattern ADSRC_PATTERN = Pattern.compile(
            "(?i)(?<![\\w$.\"])((?:" + IDENT + "\\.){1,2})?adsrc\\b(?![\\w$\"])");
    /** A use of {@code pg_attrdef} as a table, with the alias it is given, if any, in group 1. */
    private static final Pattern ATTRDEF_TABLE_PATTERN = Pattern.compile(
            "(?is)(?<![\\w$.\"])(?:(?:pg_catalog|(?-i:\"pg_catalog\"))\\.)?(?:pg_attrdef|(?-i:\"pg_attrdef\"))"
                    + "(?![\\w$\".])(?:" + GAP + "+(?:AS(?![\\w$])" + GAP + "*)?(" + IDENT + "))?");
    /** What precedes a bare {@code adsrc} that names an output column instead of reading one. */
    private static final Pattern ALIAS_LEAD_PATTERN = Pattern.compile(
            "(?is)(?:(?<![\\w$\"])AS|\\))" + GAP + "*$");
    /** What precedes a whole select-list item: the list's start or the comma before it. */
    private static final Pattern SELECT_ITEM_LEAD_PATTERN = Pattern.compile(
            "(?is)(?:,|(?<![\\w$\"])(?:SELECT|DISTINCT|ALL))" + GAP + "*$");
    /** What follows a whole select-list item: the next item, the list's end, or the statement's end. */
    private static final Pattern SELECT_ITEM_TAIL_PATTERN = Pattern.compile(
            "(?is)^" + GAP + "*(?:[,)]|FROM(?![\\w$])|$)");
    /** Comments, which are skipped, then quoted identifiers, parentheses and words. */
    private static final Pattern CLAUSE_TOKEN_PATTERN = Pattern.compile(
            "(?s)/\\*.*?\\*/|--[^\\n]*|\"[^\"]*\"|[()]|[A-Za-z_][\\w$]*");
    private static final Set<String> CLAUSE_KEYWORDS = Set.of(
            "SELECT", "FROM", "WHERE", "GROUP", "ORDER", "HAVING", "ON", "JOIN", "USING", "VALUES",
            "RETURNING", "WINDOW", "QUALIFY", "PARTITION", "LIMIT", "OFFSET", "SET", "INTO",
            "UNION", "INTERSECT", "EXCEPT");

    /** Non-word, non-whitespace control char that cannot occur in a PostgreSQL statement. */
    private static final String MASK_SENTINEL = String.valueOf((char) 1);
    private static final Pattern MASK_PLACEHOLDER_PATTERN =
            Pattern.compile(Pattern.quote(MASK_SENTINEL) + "(\\d+)" + Pattern.quote(MASK_SENTINEL));

    private RedshiftSqlInterceptor() {
    }

    public static String rewrite(String sql) {
        if (sql == null || sql.isEmpty()) {
            return sql;
        }
        // First, so that the other rewrites see a plain select list.
        return rewriteWithoutTop(RedshiftTopSqlRewriter.rewrite(sql));
    }

    private static String rewriteWithoutTop(String sql) {
        List<String> literals = new ArrayList<>();
        String masked = maskStringLiterals(sql, literals);

        List<String> statements = SqlParameterParser.splitStatements(masked, SqlParameterParser.Options.REDSHIFT);
        boolean anyRewritten = false;
        for (int i = 0; i < statements.size(); i++) {
            String statement = statements.get(i);
            String probe = SqlParameterParser.stripComments(statement, SqlParameterParser.Options.REDSHIFT);
            String rewritten = statement;
            if (TABLE_DDL_PROBE.matcher(probe).find()) {
                rewritten = rewriteTableDdl(statement);
            } else if (PG_ATTRDEF_PROBE.matcher(probe).find()) {
                rewritten = rewriteDefaultSource(statement);
            }
            if (!rewritten.equals(statement)) {
                statements.set(i, rewritten);
                anyRewritten = true;
            }
        }

        String result = anyRewritten
                ? unmaskStringLiterals(String.join(";", statements), literals).trim()
                : sql;
        return RedshiftAggregateSqlRewriter.rewrite(
                RedshiftConditionalSqlRewriter.rewrite(
                        RedshiftDateSqlRewriter.rewrite(RedshiftQualifySqlRewriter.rewrite(result))));
    }

    private static String rewriteTableDdl(String maskedDdl) {
        String s = DISTSTYLE_PATTERN.matcher(maskedDdl).replaceAll("");
        s = DISTKEY_PAREN_PATTERN.matcher(s).replaceAll("");
        s = SORTKEY_PAREN_PATTERN.matcher(s).replaceAll("");
        s = KEY_COLUMN_CONSTRAINT_PATTERN.matcher(s).replaceAll("");
        s = TABLE_LEVEL_KEY_IDENT_PATTERN.matcher(s).replaceAll("");
        s = ENCODE_PATTERN.matcher(s).replaceAll("");
        if (!TABLE_FROM_QUERY_PATTERN.matcher(s).find()) {
            s = VARBYTE_TYPE_PATTERN.matcher(s).replaceAll("$1varbyte");
        }
        s = rewriteIdentityColumns(s);
        s = DOUBLE_COMMA_PATTERN.matcher(s).replaceAll(",");
        s = COMMA_CLOSE_PAREN_PATTERN.matcher(s).replaceAll(")");
        return s;
    }

    /**
     * Rewrites Redshift {@code IDENTITY(seed, step)} and {@code GENERATED BY DEFAULT AS IDENTITY(seed, step)}
     * column attributes inside a {@code CREATE TABLE} column list into PostgreSQL identity clauses.
     */
    private static String rewriteIdentityColumns(String maskedDdl) {
        if (!RedshiftDateSqlRewriter.containsIgnoreCase(maskedDdl, "identity")) {
            return maskedDdl;
        }
        List<Token> tokens = RedshiftAuditSql.tokens(maskedDdl);
        if (tokens.isEmpty() || !tokens.getFirst().keyword("CREATE") || isTableFromQuery(tokens)) {
            return maskedDdl;
        }
        List<RedshiftDateSqlRewriter.Replacement> replacements = new ArrayList<>();
        int depth = 0;
        boolean enteredColumnList = false;
        int columnStart = -1;
        boolean sawDefaultInColumn = false;

        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            if (tok.kind() == Kind.INVALID) {
                break;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, "(")) {
                depth++;
                if (depth == 1 && !enteredColumnList) {
                    enteredColumnList = true;
                    columnStart = i + 1;
                    sawDefaultInColumn = false;
                }
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, ")")) {
                if (depth > 0) {
                    depth--;
                    if (depth == 0 && enteredColumnList) {
                        break;
                    }
                }
                continue;
            }
            if (depth != 1) {
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, ",")) {
                columnStart = i + 1;
                sawDefaultInColumn = false;
                continue;
            }
            if (tok.keyword("DEFAULT") && !isPrecededByKeyword(tokens, i, "BY")) {
                sawDefaultInColumn = true;
                continue;
            }
            if (!tok.keyword("IDENTITY")) {
                continue;
            }
            boolean generatedAsIdentity = isGeneratedAsIdentity(tokens, i);
            if (!generatedAsIdentity) {
                if (sawDefaultInColumn || i - columnStart < 2 || isNonAttributeIdentityLead(tokens, i)) {
                    continue;
                }
            }
            ParsedIdentityArgs args = parseIdentityArgs(tokens, i + 1);
            if (args == null) {
                continue;
            }
            String options = identitySequenceOptions(args.seed(), args.step());
            if (generatedAsIdentity) {
                Token openParen = tokens.get(i + 1);
                String prefix = openParen.start() == tok.end() ? " " : "";
                replacements.add(new RedshiftDateSqlRewriter.Replacement(
                        openParen.start(), tokens.get(args.closeParenIndex()).end(),
                        prefix + "(" + options + ")"));
            } else {
                replacements.add(new RedshiftDateSqlRewriter.Replacement(
                        tok.start(), tokens.get(args.closeParenIndex()).end(),
                        "GENERATED ALWAYS AS IDENTITY (" + options + ")"));
            }
            i = args.closeParenIndex();
        }
        if (replacements.isEmpty()) {
            return maskedDdl;
        }
        return RedshiftDateSqlRewriter.applyReplacements(maskedDdl, replacements);
    }

    private record ParsedIdentityArgs(long seed, long step, int closeParenIndex) {
    }

    private static boolean isTableFromQuery(List<Token> tokens) {
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            if (tok.kind() == Kind.INVALID) {
                return true;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, "(")) {
                depth++;
                continue;
            }
            if (RedshiftDateSqlRewriter.isSymbol(tok, ")")) {
                if (depth > 0) {
                    depth--;
                }
                continue;
            }
            if (depth == 0 && tok.keyword("AS")) {
                int next = i + 1;
                while (next < tokens.size() && RedshiftDateSqlRewriter.isSymbol(tokens.get(next), "(")) {
                    next++;
                }
                if (next < tokens.size()
                        && (tokens.get(next).keyword("SELECT") || tokens.get(next).keyword("WITH"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isPrecededByKeyword(List<Token> tokens, int index, String keyword) {
        return index > 0 && tokens.get(index - 1).keyword(keyword);
    }

    private static boolean isGeneratedAsIdentity(List<Token> tokens, int index) {
        if (index >= 4
                && tokens.get(index - 1).keyword("AS")
                && tokens.get(index - 2).keyword("DEFAULT")
                && tokens.get(index - 3).keyword("BY")
                && tokens.get(index - 4).keyword("GENERATED")) {
            return true;
        }
        return index >= 3
                && tokens.get(index - 1).keyword("AS")
                && tokens.get(index - 2).keyword("ALWAYS")
                && tokens.get(index - 3).keyword("GENERATED");
    }

    private static boolean isNonAttributeIdentityLead(List<Token> tokens, int index) {
        if (index <= 0) {
            return true;
        }
        Token prev = tokens.get(index - 1);
        return RedshiftDateSqlRewriter.isSymbol(prev, ".")
                || prev.keyword("CONSTRAINT")
                || prev.keyword("REFERENCES")
                || prev.keyword("DEFAULT");
    }

    private static ParsedIdentityArgs parseIdentityArgs(List<Token> tokens, int openParenIndex) {
        if (openParenIndex >= tokens.size() || !RedshiftDateSqlRewriter.isSymbol(tokens.get(openParenIndex), "(")) {
            return null;
        }
        int cursor = openParenIndex + 1;
        ParsedSignedLong seed = parseSignedLong(tokens, cursor);
        if (seed == null) {
            return null;
        }
        cursor = seed.nextIndex();
        if (cursor >= tokens.size() || !RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), ",")) {
            return null;
        }
        ParsedSignedLong step = parseSignedLong(tokens, cursor + 1);
        if (step == null) {
            return null;
        }
        cursor = step.nextIndex();
        if (cursor >= tokens.size() || !RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), ")")) {
            return null;
        }
        return new ParsedIdentityArgs(seed.value(), step.value(), cursor);
    }

    private record ParsedSignedLong(long value, int nextIndex) {
    }

    private static ParsedSignedLong parseSignedLong(List<Token> tokens, int index) {
        if (index >= tokens.size()) {
            return null;
        }
        String sign = "";
        int cursor = index;
        if (RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), "-")
                || RedshiftDateSqlRewriter.isSymbol(tokens.get(cursor), "+")) {
            sign = tokens.get(cursor).text();
            cursor++;
        }
        if (cursor >= tokens.size()) {
            return null;
        }
        Token num = tokens.get(cursor);
        if (num.kind() != Kind.WORD || !isAsciiDigits(num.text())) {
            return null;
        }
        try {
            long value = Long.parseLong(sign + num.text());
            return new ParsedSignedLong(value, cursor + 1);
        } catch (NumberFormatException ignored) {
            // Fail open on out-of-range integer literals so PostgreSQL reports the error.
            return null;
        }
    }

    private static boolean isAsciiDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String identitySequenceOptions(long seed, long step) {
        StringBuilder options = new StringBuilder();
        if (step > 0 && seed < 1) {
            options.append("MINVALUE ").append(seed).append(' ');
        } else if (step < 0 && seed > -1) {
            options.append("MAXVALUE ").append(seed).append(' ');
        }
        options.append("START WITH ").append(seed).append(" INCREMENT BY ").append(step);
        return options.toString();
    }

    private static String rewriteDefaultSource(String masked) {
        Set<String> attrdefNames = attrdefQualifiers(masked);
        Matcher m = ADSRC_PATTERN.matcher(masked);
        StringBuilder sb = new StringBuilder(masked.length());
        while (m.find()) {
            String before = masked.substring(0, m.start());
            if (m.group(1) == null && ALIAS_LEAD_PATTERN.matcher(before).find()) {
                continue;
            }
            if (m.group(1) != null && !attrdefNames.contains(normalizeName(m.group(1)))) {
                continue;
            }
            String qualifier = m.group(1) == null ? "" : m.group(1);
            String replacement = "pg_catalog.pg_get_expr(" + qualifier + "adbin, " + qualifier + "adrelid)";
            if (isWholeSelectItem(before, masked.substring(m.end()))) {
                replacement += " AS adsrc";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * The qualifiers, as {@link #normalizeName} gives them, that a column of {@code pg_attrdef} can be read through
     * in this statement: the alias a use of the table gives it, or its own names where a use has none.
     */
    private static Set<String> attrdefQualifiers(String masked) {
        Set<String> names = new HashSet<>();
        Matcher m = ATTRDEF_TABLE_PATTERN.matcher(masked);
        while (m.find()) {
            String alias = m.group(1);
            if (alias != null && (alias.startsWith("\"") || !TableAliasKeywords.isKeyword(alias))) {
                names.add(normalizeName(alias));
            } else {
                names.add("pg_attrdef");
                names.add("pg_catalog.pg_attrdef");
            }
        }
        return names;
    }

    /**
     * A dotted name as PostgreSQL resolves it: a quoted part keeps its case without the quotes, an unquoted part
     * folds to lower case.
     */
    private static String normalizeName(String name) {
        Matcher part = IDENT_PATTERN.matcher(name);
        StringJoiner joined = new StringJoiner(".");
        while (part.find()) {
            String text = part.group();
            joined.add(text.startsWith("\"")
                    ? text.substring(1, text.length() - 1).replace("\"\"", "\"")
                    : text.toLowerCase(Locale.ROOT));
        }
        return joined.toString();
    }

    /**
     * Whether the text between {@code before} and {@code after} is a select-list item on its own, so
     * replacing it would otherwise rename the output column a client reads by name.
     */
    private static boolean isWholeSelectItem(String before, String after) {
        if (!SELECT_ITEM_LEAD_PATTERN.matcher(before).find() || !SELECT_ITEM_TAIL_PATTERN.matcher(after).find()) {
            return false;
        }
        Matcher tokens = CLAUSE_TOKEN_PATTERN.matcher(before);
        List<String> found = new ArrayList<>();
        while (tokens.find()) {
            if (!tokens.group().startsWith("/*") && !tokens.group().startsWith("--")) {
                found.add(tokens.group());
            }
        }
        int depth = 0;
        for (int i = found.size() - 1; i >= 0; i--) {
            String token = found.get(i);
            if (token.equals(")")) {
                depth++;
            } else if (token.equals("(")) {
                if (depth == 0) {
                    return false;
                }
                depth--;
            } else if (depth == 0 && CLAUSE_KEYWORDS.contains(token.toUpperCase(Locale.ROOT))) {
                return token.equalsIgnoreCase("SELECT");
            }
        }
        return false;
    }

    private static String maskStringLiterals(String sql, List<String> out) {
        StringBuilder sb = new StringBuilder(sql.length());
        int copied = 0;
        for (int[] span : SqlParameterParser.literalSpans(sql, SqlParameterParser.Options.REDSHIFT)) {
            sb.append(sql, copied, span[0]);
            out.add(sql.substring(span[0], span[1]));
            sb.append(MASK_SENTINEL).append(out.size() - 1).append(MASK_SENTINEL);
            copied = span[1];
        }
        sb.append(sql, copied, sql.length());
        return sb.toString();
    }

    /** Single pass so already-restored text is never re-scanned. */
    private static String unmaskStringLiterals(String masked, List<String> literals) {
        if (literals.isEmpty()) {
            return masked;
        }
        Matcher m = MASK_PLACEHOLDER_PATTERN.matcher(masked);
        StringBuilder sb = new StringBuilder(masked.length());
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            String literal = (idx >= 0 && idx < literals.size()) ? literals.get(idx) : m.group();
            m.appendReplacement(sb, Matcher.quoteReplacement(literal));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
