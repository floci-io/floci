package io.floci.aws.core.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Translates SQL statements containing named placeholders ({@code :name}) into
 * JDBC-compatible positional placeholders ({@code ?}), recording placeholder order.
 *
 * <p>Handles comments (line {@code --} and block {@code /* ... *\/}), single- and
 * double-quoted string literals, MySQL backtick identifiers, PostgreSQL dollar-quoted
 * strings ({@code $tag$...$tag$}), PostgreSQL cast operators ({@code ::}), and
 * PostgreSQL escape strings ({@code E'...'}).
 *
 * <p>Shared across RDS Data API and Redshift Data API implementations.
 */
public final class SqlParameterParser {

    private SqlParameterParser() {
    }

    /**
     * Dialect-specific quoting and escape rules for SQL parameter parsing.
     *
     * @param allowBackticks whether backticks ({@code `}) delimit identifiers (e.g. MySQL / RDS Data)
     * @param backslashEscapes whether backslash escapes characters in string literals (e.g. MySQL)
     * @param escapeStrings whether PostgreSQL escape strings ({@code E'...'}/{@code e'...'})
     *                      honor backslash escapes (e.g. Redshift Data API)
     * @param numericNames whether a parameter name may start with a digit, as in
     *                     {@code :1} (RDS Data API)
     * @param mysqlComments whether comments follow MySQL's hash, double-dash, and non-nesting rules
     * @param escapeQuestionMarks whether literal {@code ?} operators need pgjdbc's {@code ??} escape
     *                            (the PostgreSQL-backed RDS Data API and Redshift Data API)
     * @param nonConformingStrings whether backslash also escapes characters in an ordinary single-quoted
     *                             string, as in a PostgreSQL session that turned
     *                             {@code standard_conforming_strings} off; a quoted identifier is unaffected
     */
    public record Options(boolean allowBackticks, boolean backslashEscapes, boolean escapeStrings,
                          boolean numericNames, boolean mysqlComments, boolean escapeQuestionMarks,
                          boolean nonConformingStrings) {
        public static final Options REDSHIFT = new Options(false, false, true, true, false, true, false);
        public static final Options REDSHIFT_NON_CONFORMING_STRINGS =
                new Options(false, false, true, true, false, true, true);
        public static final Options RDS_MYSQL = new Options(true, true, false, true, true, false, false);
        public static final Options RDS_POSTGRESQL = new Options(true, false, true, true, false, true, false);
    }

    /**
     * SQL rewritten with positional {@code ?} placeholders, plus the ordered
     * list of parameter names each placeholder was derived from.
     * A name repeats once per occurrence in the original SQL.
     */
    public record ParsedSql(String sql, List<String> parameterOrder) {
    }

    /**
     * Rewrites {@code :name} placeholders to positional {@code ?}, skipping over
     * string literals, quoted/backtick identifiers, line and block comments,
     * PostgreSQL {@code ::} casts, PostgreSQL dollar-quoted strings, and the fields
     * of a {@code struct<name:type>} column type according to {@code options}.
     */
    public static ParsedSql parse(String sql, Options options) {
        StringBuilder out = new StringBuilder(sql.length());
        List<String> order = new ArrayList<>();
        int len = sql.length();
        int i = 0;
        // One entry per open bracket or parenthesis; true marks an array subscript.
        Deque<Boolean> nesting = new ArrayDeque<>();
        // Whether the last significant token (comments and whitespace excluded) ends an
        // operand: a name, number, literal, quoted identifier, ']' or ')'.
        boolean afterOperand = false;
        // Whether the last significant token is the '[' of an array subscript.
        boolean subscriptStart = false;
        while (i < len) {
            char c = sql.charAt(i);
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                out.append(sql, i, next);
                if (!isCommentStart(c)) {
                    afterOperand = true;
                    subscriptStart = false;
                }
                i = next;
                continue;
            }

            if (isNamePart(c)) {
                int j = i + 1;
                while (j < len && (isNamePart(sql.charAt(j)) || sql.charAt(j) == '$')) {
                    j++;
                }
                String word = sql.substring(i, j);
                if (word.equalsIgnoreCase("struct")) {
                    j = skipStructFields(sql, j, options);
                }
                afterOperand = !isNonOperandWord(word);
                subscriptStart = false;
                out.append(sql, i, j);
                i = j;
                continue;
            }

            if (c == '[') {
                nesting.push(afterOperand);
                subscriptStart = afterOperand;
                afterOperand = false;
                out.append(c);
                i++;
                continue;
            }
            if (c == '(') {
                nesting.push(Boolean.FALSE);
                afterOperand = false;
                subscriptStart = false;
                out.append(c);
                i++;
                continue;
            }
            if (c == ']' || c == ')') {
                if (!nesting.isEmpty()) {
                    nesting.pop();
                }
                afterOperand = true;
                subscriptStart = false;
                out.append(c);
                i++;
                continue;
            }

            if (c == ':') {
                if (i + 1 < len && sql.charAt(i + 1) == ':') {
                    out.append("::");
                    i += 2;
                    afterOperand = false;
                    subscriptStart = false;
                    continue;
                }
                if (i + 1 < len && isNameStart(sql.charAt(i + 1), options)) {
                    boolean sliceBound = Character.isDigit(sql.charAt(i + 1))
                            && Boolean.TRUE.equals(nesting.peek())
                            && (afterOperand || subscriptStart);
                    if (!sliceBound) {
                        int j = i + 1;
                        while (j < len && isNamePart(sql.charAt(j))) {
                            j++;
                        }
                        order.add(sql.substring(i + 1, j));
                        out.append('?');
                        if (options.escapeQuestionMarks() && j < len && sql.charAt(j) == '?') {
                            out.append(' ');
                        }
                        i = j;
                        afterOperand = true;
                        subscriptStart = false;
                        continue;
                    }
                }
            }

            if (!Character.isWhitespace(c)) {
                afterOperand = false;
                subscriptStart = false;
            }
            if (c == '?' && options.escapeQuestionMarks()) {
                out.append("??");
                i++;
                continue;
            }
            out.append(c);
            i++;
        }
        return new ParsedSql(out.toString(), order);
    }

    /**
     * Whether {@code sql} holds more than one statement, applying the same
     * literal, identifier, comment, and dollar-quote skipping as {@link #parse}
     * so a {@code ;} inside any of those is not counted. Trailing {@code ;}
     * characters (with only whitespace after) are permitted.
     */
    public static boolean isMultiStatement(String sql, Options options) {
        int len = sql.length();
        int i = 0;
        boolean sawSemicolon = false;
        while (i < len) {
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                i = next;
                continue;
            }

            char c = sql.charAt(i);
            if (c == ';') {
                sawSemicolon = true;
            } else if (sawSemicolon && !Character.isWhitespace(c)) {
                return true;
            }

            i++;
        }
        return false;
    }

    /**
     * Splits {@code sql} on top-level semicolons, applying the same literal,
     * identifier, comment, and dollar-quote skipping as {@link #parse} so a
     * {@code ;} inside any of those does not split a statement. Empty segments
     * (including a trailing one after a final {@code ;}) are preserved, matching
     * {@code String.split(";", -1)}.
     */
    public static List<String> splitStatements(String sql, Options options) {
        List<String> statements = new ArrayList<>();
        int len = sql.length();
        int start = 0;
        int i = 0;
        while (i < len) {
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                i = next;
                continue;
            }

            if (sql.charAt(i) == ';') {
                statements.add(sql.substring(start, i));
                start = i + 1;
            }

            i++;
        }
        statements.add(sql.substring(start));
        return statements;
    }

    private static int skipNonCode(String sql, int i, Options options) {
        char c = sql.charAt(i);
        if (startsLineComment(sql, i, options)) {
            return lineCommentEnd(sql, i, options);
        }
        if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
            return skipBlockComment(sql, i, !options.mysqlComments());
        }
        if (c == '\'' || c == '"' || (options.allowBackticks() && c == '`')) {
            return skipQuoted(sql, i, c, options);
        }
        if (c == '$') {
            int consumed = skipDollarQuoted(sql, i);
            if (consumed > i) {
                return consumed;
            }
        }
        return -1;
    }

    /**
     * The end of the {@code <name:type, ...>} field list that follows the word {@code struct} ending at
     * {@code start}, or {@code start} when none does, as in a comparison with a column named {@code struct}.
     */
    private static int skipStructFields(String sql, int start, Options options) {
        int open = skipWhitespace(sql, start);
        if (open >= sql.length() || sql.charAt(open) != '<') {
            return start;
        }
        int name = skipWhitespace(sql, open + 1);
        int nameEnd = name;
        if (name < sql.length() && sql.charAt(name) == '"') {
            nameEnd = skipQuoted(sql, name, '"', options);
        } else {
            while (nameEnd < sql.length() && isNamePart(sql.charAt(nameEnd))) {
                nameEnd++;
            }
        }
        int colon = skipWhitespace(sql, nameEnd);
        if (nameEnd == name || colon >= sql.length() || sql.charAt(colon) != ':') {
            return start;
        }
        int depth = 1;
        int i = colon;
        while (i < sql.length() && depth > 0) {
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                i = next;
                continue;
            }
            if (sql.charAt(i) == '<') {
                depth++;
            } else if (sql.charAt(i) == '>') {
                depth--;
            }
            i++;
        }
        return depth == 0 ? i : start;
    }

    private static int skipWhitespace(String sql, int start) {
        int i = start;
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isCommentStart(char c) {
        return c == '-' || c == '#' || c == '/';
    }

    /**
     * {@code sql} with each comment replaced by a single space, applying the same literal,
     * identifier, comment, and dollar-quote skipping as {@link #parse}, so a comment marker
     * inside any of those is kept. A line comment's terminating line break is kept.
     */
    public static String stripComments(String sql, Options options) {
        return rewrite(sql, options, false);
    }

    /**
     * {@code sql} with each comment replaced by a single space and each quoted string, quoted
     * identifier, or dollar-quoted body replaced by an empty {@code ''}, tokenized as {@link #parse}
     * does, so a keyword inside any of them is not seen by a caller that scans the rest.
     */
    public static String blankQuoted(String sql, Options options) {
        return rewrite(sql, options, true);
    }

    /**
     * The {@code [start, end)} span of each string literal and dollar-quoted body in {@code sql}, in
     * order, tokenized as {@link #parse} does. Quoted identifiers and comments are skipped, not returned.
     */
    public static List<int[]> literalSpans(String sql, Options options) {
        List<int[]> spans = new ArrayList<>();
        int len = sql.length();
        int i = 0;
        while (i < len) {
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                char c = sql.charAt(i);
                if (c == '\'' || c == '$') {
                    spans.add(new int[] {i, next});
                }
                i = next;
                continue;
            }
            i++;
        }
        return spans;
    }

    private static String rewrite(String sql, Options options, boolean blankQuoted) {
        StringBuilder out = new StringBuilder(sql.length());
        int len = sql.length();
        int i = 0;
        while (i < len) {
            int next = skipNonCode(sql, i, options);
            if (next >= 0) {
                if (isCommentStart(sql.charAt(i))) {
                    out.append(' ');
                } else if (blankQuoted) {
                    out.append("''");
                } else {
                    out.append(sql, i, next);
                }
                i = next;
                continue;
            }

            out.append(sql.charAt(i));
            i++;
        }
        return out.toString();
    }

    private static boolean startsLineComment(String sql, int start, Options options) {
        boolean mysql = options.mysqlComments();
        if (mysql && sql.charAt(start) == '#') {
            return true;
        }
        if (sql.charAt(start) != '-' || start + 1 >= sql.length() || sql.charAt(start + 1) != '-') {
            return false;
        }
        return !mysql || (start + 2 < sql.length()
                && (Character.isWhitespace(sql.charAt(start + 2)) || Character.isISOControl(sql.charAt(start + 2))));
    }

    /**
     * The index of the character that ends the line comment starting at {@code start}: a line feed, or a
     * carriage return too outside MySQL, as PostgreSQL and pgjdbc end one at either.
     */
    private static int lineCommentEnd(String sql, int start, Options options) {
        for (int i = start; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\n' || (c == '\r' && !options.mysqlComments())) {
                return i;
            }
        }
        return sql.length();
    }

    private static int skipBlockComment(String sql, int start, boolean nested) {
        int depth = 1;
        int i = start + 2;
        while (i + 1 < sql.length()) {
            if (nested && sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                depth++;
                i += 2;
            } else if (sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return sql.length();
    }

    private static int skipQuoted(String sql, int start, char quote, Options options) {
        int len = sql.length();
        boolean escapable = (options.backslashEscapes() && quote != '`')
                || (options.nonConformingStrings() && quote == '\'')
                || (options.escapeStrings() && isEscapeStringStart(sql, start, quote));
        int i = start + 1;
        while (i < len) {
            char c = sql.charAt(i);
            if (escapable && c == '\\' && i + 1 < len) {
                i += 2;
                continue;
            }
            if (c == quote) {
                if (i + 1 < len && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return i;
    }

    private static int skipDollarQuoted(String sql, int start) {
        if (start > 0 && (isNamePart(sql.charAt(start - 1)) || sql.charAt(start - 1) == '$')) {
            return start;
        }
        int len = sql.length();
        int tagEnd = start + 1;
        if (tagEnd < len && Character.isDigit(sql.charAt(tagEnd))) {
            return start;
        }
        while (tagEnd < len && isNamePart(sql.charAt(tagEnd))) {
            tagEnd++;
        }
        if (tagEnd >= len || sql.charAt(tagEnd) != '$') {
            return start;
        }
        String tag = sql.substring(start, tagEnd + 1);
        int close = sql.indexOf(tag, tagEnd + 1);
        return close < 0 ? len : close + tag.length();
    }

    private static boolean isEscapeStringStart(String sql, int quotePos, char quote) {
        if (quote != '\'' || quotePos == 0) {
            return false;
        }
        char prefix = sql.charAt(quotePos - 1);
        if (prefix != 'e' && prefix != 'E') {
            return false;
        }
        return quotePos - 1 == 0 || !isNamePart(sql.charAt(quotePos - 2));
    }

    /**
     * Whether {@code word} is a keyword that cannot end an operand and can sit right before a
     * {@code [} or a {@code :digit}, so what follows is not a subscript or slice bound.
     * Clause words such as {@code SET}, {@code BY}, {@code VALUES} or {@code FROM} are
     * left out: they never precede those, and a column may carry such a name. {@code ARRAY}
     * is here because {@code ARRAY[...]} is a constructor, not a subscript.
     */
    private static boolean isNonOperandWord(String word) {
        return switch (word.toUpperCase(Locale.ROOT)) {
            case "ARRAY", "AND", "OR", "NOT", "IN", "IS", "LIKE", "ILIKE", "BETWEEN",
                 "WHEN", "THEN", "ELSE", "CASE", "ANY", "ALL", "SOME", "DISTINCT" -> true;
            default -> false;
        };
    }

    private static boolean isNameStart(char c, Options options) {
        return Character.isLetter(c) || c == '_' || (options.numericNames() && c >= '0' && c <= '9');
    }

    private static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
