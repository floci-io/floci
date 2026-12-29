package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.floci.duck.FlociDuckClient;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * An S3 Select expression, read to the grammar of the S3 Select SQL reference and written back out as the DuckDB
 * statement floci-duck runs for it. The statement is built from the parsed expression, never from its text: every
 * identifier is quoted, every string literal escaped again, every function the reference defines mapped to DuckDB's
 * own, and the rows always come from the object's reader. So no DuckDB function, table, file or statement outside
 * the reference can be reached through an expression. An expression outside the grammar is refused with the error
 * code S3 documents for it, and one that uses a part of the reference Floci does not implement with
 * {@code NotImplemented}. The parsed expression is what {@link S3SelectEvaluator} runs, too, for an object floci-duck
 * does not read.
 */
final class S3SelectSql {

    /** The name the object's rows go by in the DuckDB statement. */
    private static final String RELATION = "s3object";
    /** How deep expressions may nest, far past any written by hand; it keeps the parser off the end of its stack. */
    static final int MAX_DEPTH = 100;

    // The reference's reserved keywords: one of them names a column or an alias only in double quotes.
    private static final Set<String> RESERVED = Set.of(
            "absolute", "action", "add", "all", "allocate", "alter", "and", "any", "are", "as", "asc", "assertion",
            "at", "authorization", "avg", "bag", "begin", "between", "bit", "bit_length", "blob", "bool", "boolean",
            "both", "by", "cascade", "cascaded", "case", "cast", "catalog", "char", "char_length", "character",
            "character_length", "check", "clob", "close", "coalesce", "collate", "collation", "column", "commit",
            "connect", "connection", "constraint", "constraints", "continue", "convert", "corresponding", "count",
            "create", "cross", "current", "current_date", "current_time", "current_timestamp", "current_user",
            "cursor", "date", "day", "deallocate", "dec", "decimal", "declare", "default", "deferrable", "deferred",
            "delete", "desc", "describe", "descriptor", "diagnostics", "disconnect", "distinct", "domain", "double",
            "drop", "else", "end", "escape", "except", "exception", "exec", "execute", "exists", "external",
            "extract", "false", "fetch", "first", "float", "for", "foreign", "found", "from", "full", "get",
            "global", "go", "goto", "grant", "group", "having", "hour", "identity", "immediate", "in", "indicator",
            "initially", "inner", "input", "insensitive", "insert", "int", "integer", "intersect", "interval",
            "into", "is", "isolation", "join", "key", "language", "last", "leading", "left", "level", "like",
            "limit", "list", "local", "lower", "match", "max", "min", "minute", "missing", "module", "month",
            "names", "national", "natural", "nchar", "next", "no", "not", "null", "nullif", "numeric",
            "octet_length", "of", "on", "only", "open", "option", "or", "order", "outer", "output", "overlaps",
            "pad", "partial", "pivot", "position", "precision", "prepare", "preserve", "primary", "prior",
            "privileges", "procedure", "public", "read", "real", "references", "relative", "restrict", "revoke",
            "right", "rollback", "rows", "schema", "scroll", "second", "section", "select", "session",
            "session_user", "set", "sexp", "size", "smallint", "some", "space", "sql", "sqlcode", "sqlerror",
            "sqlstate", "string", "struct", "substring", "sum", "symbol", "system_user", "table", "temporary",
            "then", "time", "timestamp", "timezone_hour", "timezone_minute", "to", "trailing", "transaction",
            "translate", "translation", "trim", "true", "tuple", "union", "unique", "unknown", "unpivot", "update",
            "upper", "usage", "user", "using", "value", "values", "varchar", "varying", "view", "when", "whenever",
            "where", "with", "work", "write", "year", "zone");

    private static final Set<String> JOINS = Set.of("join", "inner", "left", "right", "full", "outer", "cross",
            "natural");
    private static final Set<String> COMPARISONS = Set.of("=", "<>", "!=", "<", ">", "<=", ">=");
    private static final Set<String> DATE_PARTS = Set.of("year", "month", "day", "hour", "minute", "second");
    private static final Set<String> EXTRACT_PARTS = Set.of("year", "month", "day", "hour", "minute", "second",
            "timezone_hour", "timezone_minute");
    // S3 Select's decimal holds up to 38 digits.
    private static final BigInteger MAX_PRECISION = BigInteger.valueOf(38);
    // S3 Select's int and float are eight bytes and its timestamps carry an offset.
    private static final Map<String, String> TYPES = Map.of(
            "bool", "BOOLEAN", "boolean", "BOOLEAN", "int", "BIGINT", "integer", "BIGINT", "string", "VARCHAR",
            "float", "DOUBLE", "decimal", "DECIMAL", "numeric", "DECIMAL", "timestamp", "TIMESTAMPTZ");

    // S3 Select's limit on the length of an expression, in bytes.
    static final int MAX_EXPRESSION_BYTES = 256 * 1024;

    // The messages S3 answers each code with, from its list of SELECT Object Content error codes.
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("AmbiguousFieldName", "The field name matches to multiple fields in the file. "
                    + "Check the SQL expression and the file, and try again."),
            Map.entry("CastFailed",
                    "An attempt to convert from one data type to another using CAST failed in the SQL expression."),
            Map.entry("ExpressionTooLong",
                    "The SQL expression is too long. The maximum byte-length for an SQL expression is 256 KB."),
            Map.entry("EvaluatorInvalidArguments",
                    "There is an incorrect number of arguments in the function call in the SQL expression."),
            Map.entry("EvaluatorNegativeLimit", "LIMIT must not be negative."),
            Map.entry("IncorrectSqlFunctionArgumentType",
                    "An incorrect argument type was specified in a function call in the SQL expression."),
            Map.entry("IntegerOverflow", "An integer overflow or underflow occurred in the SQL expression."),
            Map.entry("InvalidCompressionFormat",
                    "The file is not in a supported compression format. Only GZIP and BZIP2 are supported."),
            Map.entry("InvalidTextEncoding", "The encoding type is not valid. Only UTF-8 encoding is supported."),
            Map.entry("JSONParsingError",
                    "An error occurred while parsing the JSON file. Check the file and try again."),
            Map.entry("LexerInvalidChar", "The SQL expression contains a character that is not valid."),
            // As the list gives it, though the text reads as LexerInvalidOperator's, whose own is about a literal.
            Map.entry("LexerInvalidLiteral", "The SQL expression contains an operator that is not valid."),
            Map.entry("LikeInvalidInputs", "The argument given to the LIKE clause in the SQL expression is not valid."),
            Map.entry("MultipleDataSourcesUnsupported", "Multiple data sources are not supported."),
            Map.entry("ParseAsteriskIsNotAloneInSelectList", "Other expressions are not allowed in the SELECT list "
                    + "when * is used without dot notation in the SQL expression."),
            Map.entry("ParseEmptySelect", "The SQL expression contains an empty SELECT clause."),
            Map.entry("ParseExpectedArgumentDelimiter",
                    "The expected argument delimiter in the SQL expression was not found."),
            Map.entry("ParseExpectedDatePart", "The expected date part in the SQL expression was not found."),
            Map.entry("ParseExpectedExpression", "The expected SQL expression was not found."),
            Map.entry("ParseExpectedKeyword", "The expected keyword in the SQL expression was not found."),
            Map.entry("ParseExpectedLeftParenAfterCast",
                    "The expected left parenthesis after CAST in the SQL expression was not found."),
            Map.entry("ParseExpectedLeftParenValueConstructor",
                    "The expected left parenthesis in the SQL expression was not found."),
            Map.entry("ParseExpectedNumber", "The expected number in the SQL expression was not found."),
            Map.entry("ParseExpectedRightParenBuiltinFunctionCall",
                    "The expected right parenthesis character in the SQL expression was not found."),
            Map.entry("ParseExpectedTokenType", "The expected token in the SQL expression was not found."),
            Map.entry("ParseExpectedTypeName", "The expected type name in the SQL expression was not found."),
            Map.entry("ParseExpectedWhenClause",
                    "The expected WHEN clause in the SQL expression was not found. CASE is not supported."),
            Map.entry("ParseInvalidContextForWildcardInSelectList",
                    "The use of * in the SELECT list in the SQL expression is not valid."),
            Map.entry("ParseInvalidPathComponent", "The SQL expression contains a path component that is not valid."),
            Map.entry("ParseInvalidTypeParam", "The SQL expression contains a parameter value that is not valid."),
            Map.entry("ParseMalformedJoin", "JOIN is not supported in the SQL expression."),
            Map.entry("ParseNonUnaryAgregateFunctionCall",
                    "Only one argument is supported for aggregate functions in the SQL expression."),
            Map.entry("ParseSelectMissingFrom", "The SQL expression contains a missing FROM after the SELECT list."),
            Map.entry("ParseUnExpectedKeyword", "The SQL expression contains an unexpected keyword."),
            Map.entry("ParseUnexpectedOperator", "The SQL expression contains an unexpected operator."),
            Map.entry("ParseUnexpectedToken", "The SQL expression contains an unexpected token."),
            Map.entry("ParseUnsupportedCallWithStar",
                    "Only COUNT with (*) as a parameter is supported in the SQL expression."),
            Map.entry("ParseUnsupportedSelect", "The SQL expression contains an unsupported use of SELECT."),
            Map.entry("ParseUnsupportedSyntax", "The SQL expression contains unsupported syntax."),
            Map.entry("TruncatedInput", "Object decompression failed. Check that the object is properly compressed using "
                    + "the format specified in the request."),
            Map.entry("UnsupportedFunction", "We encountered an unsupported SQL function."),
            Map.entry("UnsupportedScanRangeInput", "Scan range queries are not supported on this type of object."),
            Map.entry("UnsupportedSqlOperation", "We encountered an unsupported SQL operation."));

    private S3SelectSql() {
    }

    /** A DuckDB statement written from an S3 Select expression, and whether it works with timestamps. */
    record Statement(String sql, boolean timestamps) {}

    /**
     * The DuckDB statement for {@code expression}, reading the object's rows from {@code reader}, a DuckDB table
     * function call Floci built over the object.
     */
    static Statement toDuckDb(String expression, String reader) {
        Query query = parse(expression);
        return new Statement(new Emitter(query.alias()).statement(query, reader), query.timestamps());
    }

    /** {@code expression} read to the grammar of the SQL reference. */
    static Query parse(String expression) {
        return new Parser(tokenize(expression)).query();
    }

    /** Refuses an expression longer than S3 Select reads, as S3 does, whichever engine would run it. */
    static void checkLength(String expression) {
        if (expression.getBytes(StandardCharsets.UTF_8).length > MAX_EXPRESSION_BYTES) {
            throw error("ExpressionTooLong");
        }
    }

    static AwsException error(String code) {
        return new AwsException(code, MESSAGES.get(code), 400);
    }

    static AwsException notImplemented(String what) {
        return new AwsException("NotImplemented", "Floci's S3 Select does not implement " + what + ".", 501);
    }

    // ── Tokens ─────────────────────────────────────────────────────────────

    private enum Kind { WORD, QUOTED, STRING, NUMBER, SYMBOL, END }

    private record Token(Kind kind, String text) {

        boolean is(String symbol) {
            return kind == Kind.SYMBOL && text.equals(symbol);
        }

        boolean isWord(String word) {
            return kind == Kind.WORD && text.equalsIgnoreCase(word);
        }

        String lower() {
            return text.toLowerCase(Locale.ROOT);
        }

        boolean isName() {
            return kind == Kind.QUOTED || (kind == Kind.WORD && !RESERVED.contains(lower()));
        }
    }

    private static List<Token> tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_')) {
                    i++;
                }
                tokens.add(new Token(Kind.WORD, text.substring(start, i)));
            } else if (isDigit(text, i) || (c == '.' && isDigit(text, i + 1))) {
                i = number(text, i, tokens);
            } else if (c == '\'' || c == '"') {
                i = quoted(text, i, tokens);
            } else if (c == '`') {
                throw notImplemented("Ion literals in backticks: write the value as a string and CAST it");
            } else {
                i = symbol(text, i, tokens);
            }
        }
        tokens.add(new Token(Kind.END, ""));
        return tokens;
    }

    private static boolean isDigit(String text, int i) {
        return i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9';
    }

    private static int number(String text, int start, List<Token> tokens) {
        int i = start;
        while (isDigit(text, i)) {
            i++;
        }
        if (i < text.length() && text.charAt(i) == '.') {
            i++;
            while (isDigit(text, i)) {
                i++;
            }
        }
        if (i < text.length() && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            int exponent = i + 1;
            if (exponent < text.length() && (text.charAt(exponent) == '+' || text.charAt(exponent) == '-')) {
                exponent++;
            }
            if (isDigit(text, exponent)) {
                i = exponent;
                while (isDigit(text, i)) {
                    i++;
                }
            }
        }
        tokens.add(new Token(Kind.NUMBER, text.substring(start, i)));
        return i;
    }

    private static int quoted(String text, int start, List<Token> tokens) {
        char quote = text.charAt(start);
        StringBuilder value = new StringBuilder();
        int i = start + 1;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c != quote) {
                value.append(c);
                i++;
            } else if (i + 1 < text.length() && text.charAt(i + 1) == quote) {
                value.append(quote);
                i += 2;
            } else {
                tokens.add(new Token(quote == '\'' ? Kind.STRING : Kind.QUOTED, value.toString()));
                return i + 1;
            }
        }
        throw error("LexerInvalidLiteral");
    }

    private static int symbol(String text, int i, List<Token> tokens) {
        if (i + 1 < text.length()) {
            String two = text.substring(i, i + 2);
            if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=")) {
                tokens.add(new Token(Kind.SYMBOL, two));
                return i + 2;
            }
        }
        char c = text.charAt(i);
        if ("(),.[]*/%+-=<>;".indexOf(c) < 0) {
            throw error("LexerInvalidChar");
        }
        tokens.add(new Token(Kind.SYMBOL, String.valueOf(c)));
        return i + 1;
    }

    // ── Parsed expression ──────────────────────────────────────────────────

    /** {@code items} is null for {@code SELECT *}; {@code timestamps} says whether the statement works with them. */
    record Query(List<Item> items, Name alias, Expr where, Long limit, boolean timestamps) {}

    record Item(Expr expr, String alias) {}

    sealed interface Expr permits NumberLiteral, StringLiteral, Constant, Path, AllOf, Prefix, Chain,
            Compare, Between, In, Like, IsNull, Case, Cast, Call, CountAll, Extract {}

    record NumberLiteral(String text) implements Expr {}
    record StringLiteral(String value) implements Expr {}
    record Constant(String keyword) implements Expr {}
    record Path(List<Step> steps) implements Expr {}
    /** {@code alias.*} in the SELECT list. */
    record AllOf(Name owner) implements Expr {}
    /** An operator written {@code times} times before its operand: unary minus, or NOT. */
    record Prefix(String operator, int times, Expr operand) implements Expr {}
    /** Operators of one precedence, applied left to right. */
    record Chain(Expr first, List<String> operators, List<Expr> operands) implements Expr {}
    record Compare(Expr left, String operator, Expr right) implements Expr {}
    record Between(Expr value, Expr low, Expr high, boolean negated) implements Expr {}
    record In(Expr value, List<Expr> items, boolean negated) implements Expr {}
    record Like(Expr value, Expr pattern, Expr escape, boolean negated) implements Expr {}
    record IsNull(Expr value, boolean negated) implements Expr {}
    record Case(Expr operand, List<Expr> conditions, List<Expr> results, Expr otherwise) implements Expr {}
    record Cast(Expr value, String type) implements Expr {}
    /** A call of the DuckDB function {@code function}. */
    record Call(String function, List<Expr> arguments) implements Expr {}
    record CountAll() implements Expr {}
    record Extract(String part, Expr value) implements Expr {}

    sealed interface Step permits Name, Index {}

    record Name(String text, boolean quoted) implements Step {}
    /** A zero-based list index, as S3 Select counts. */
    record Index(long index) implements Step {}

    // ── Parser ─────────────────────────────────────────────────────────────

    private static final class Parser {

        private final List<Token> tokens;
        private int position;
        private int depth;
        // Whether the statement works with timestamps, which DuckDB needs ICU for.
        private boolean timestamps;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        Query query() {
            if (!acceptWord("select")) {
                throw error("UnsupportedSqlOperation");
            }
            List<Item> items = selectList();
            if (!acceptWord("from")) {
                throw error(peek().kind() == Kind.END ? "ParseSelectMissingFrom" : "ParseUnexpectedToken");
            }
            Name alias = source();
            if (items != null) {
                for (Item item : items) {
                    if (item.expr() instanceof AllOf(Name owner) && !isAlias(alias, owner)) {
                        throw error("ParseInvalidContextForWildcardInSelectList");
                    }
                }
            }
            Expr where = acceptWord("where") ? expression() : null;
            Long limit = acceptWord("limit") ? limit() : null;
            accept(";");
            if (peek().kind() != Kind.END) {
                throw error(peek().kind() == Kind.WORD && JOINS.contains(peek().lower())
                        ? "ParseMalformedJoin" : "ParseUnexpectedToken");
            }
            return new Query(items, alias, where, limit, timestamps);
        }

        private List<Item> selectList() {
            if (accept("*")) {
                if (peek().is(",")) {
                    throw error("ParseAsteriskIsNotAloneInSelectList");
                }
                return null;
            }
            if (peek().isWord("from") || peek().kind() == Kind.END) {
                throw error("ParseEmptySelect");
            }
            List<Item> items = new ArrayList<>();
            do {
                if (peek().is("*")) {
                    throw error("ParseAsteriskIsNotAloneInSelectList");
                }
                items.add(item());
            } while (accept(","));
            return items;
        }

        private Item item() {
            if (peek().isName() && peek(1).is(".") && peek(2).is("*")) {
                Name owner = name();
                position += 2;
                return new Item(new AllOf(owner), null);
            }
            Expr expr = expression();
            if (acceptWord("as") || peek().isName()) {
                return new Item(expr, name().text());
            }
            return new Item(expr, null);
        }

        private Name source() {
            Token source = next();
            if (source.is("(")) {
                throw error(peek().isWord("select") ? "ParseUnsupportedSelect" : "ParseUnsupportedSyntax");
            }
            if (!source.isWord("s3object")) {
                throw error("ParseUnsupportedSyntax");
            }
            if (accept("[")) {
                if (!accept("*") || !accept("]")) {
                    throw error("ParseInvalidPathComponent");
                }
                if (peek().is(".") || peek().is("[")) {
                    throw notImplemented("a path in the FROM clause");
                }
            }
            Name alias = new Name("S3Object", false);
            if (acceptWord("as") || peek().isName()) {
                alias = name();
            }
            if (peek().is(",")) {
                throw error("MultipleDataSourcesUnsupported");
            }
            return alias;
        }

        private Long limit() {
            if (peek().is("-") && peek(1).kind() == Kind.NUMBER) {
                throw error("EvaluatorNegativeLimit");
            }
            Token count = next();
            if (count.kind() != Kind.NUMBER || !digits(count.text())) {
                throw error("ParseExpectedNumber");
            }
            return new BigInteger(count.text()).min(BigInteger.valueOf(Long.MAX_VALUE)).longValue();
        }

        // Every nesting passes through here: parentheses, arguments, CASE and IN parts.
        private Expr expression() {
            if (++depth > MAX_DEPTH) {
                throw notImplemented("expressions nested more than " + MAX_DEPTH + " levels deep");
            }
            try {
                return chain(this::and, "or");
            } finally {
                depth--;
            }
        }

        private Expr and() {
            return chain(this::not, "and");
        }

        private Expr chain(Supplier<Expr> operand, String keyword) {
            Expr first = operand.get();
            if (!peek().isWord(keyword)) {
                return first;
            }
            List<String> operators = new ArrayList<>();
            List<Expr> operands = new ArrayList<>();
            while (acceptWord(keyword)) {
                operators.add(keyword.toUpperCase(Locale.ROOT));
                operands.add(operand.get());
            }
            return new Chain(first, operators, operands);
        }

        private Expr not() {
            int times = 0;
            while (acceptWord("not")) {
                times++;
            }
            Expr predicate = predicate();
            return times == 0 ? predicate : new Prefix("NOT", times, predicate);
        }

        private Expr predicate() {
            Expr left = additive();
            if (peek().kind() == Kind.SYMBOL && COMPARISONS.contains(peek().text())) {
                String operator = next().text();
                Expr right = additive();
                if (peek().kind() == Kind.SYMBOL && COMPARISONS.contains(peek().text())) {
                    throw error("ParseUnexpectedOperator");
                }
                return new Compare(left, operator.equals("!=") ? "<>" : operator, right);
            }
            boolean negated = peek().isWord("not")
                    && (peek(1).isWord("between") || peek(1).isWord("in") || peek(1).isWord("like"));
            if (negated) {
                next();
            }
            if (acceptWord("between")) {
                Expr low = additive();
                expectWord("and", "ParseExpectedKeyword");
                return new Between(left, low, additive(), negated);
            }
            if (acceptWord("in")) {
                expect("(", "ParseExpectedLeftParenValueConstructor");
                if (peek().isWord("select")) {
                    throw error("ParseUnsupportedSelect");
                }
                List<Expr> items = arguments();
                if (items.isEmpty()) {
                    throw error("ParseExpectedExpression");
                }
                return new In(left, items, negated);
            }
            if (acceptWord("like")) {
                Expr pattern = additive();
                return new Like(left, pattern, acceptWord("escape") ? additive() : null, negated);
            }
            if (acceptWord("is")) {
                boolean not = acceptWord("not");
                if (acceptWord("null")) {
                    return new IsNull(left, not);
                }
                if (acceptWord("missing")) {
                    throw notImplemented("IS MISSING: DuckDB reads a missing field as null");
                }
                throw error("ParseExpectedKeyword");
            }
            return left;
        }

        private Expr additive() {
            return arithmetic(this::multiplicative, "+", "-");
        }

        private Expr multiplicative() {
            return arithmetic(this::unary, "*", "/", "%");
        }

        private Expr arithmetic(Supplier<Expr> operand, String... symbols) {
            Expr first = operand.get();
            List<String> operators = new ArrayList<>();
            List<Expr> operands = new ArrayList<>();
            while (isOneOf(peek(), symbols)) {
                operators.add(next().text());
                operands.add(operand.get());
            }
            return operators.isEmpty() ? first : new Chain(first, operators, operands);
        }

        private static boolean isOneOf(Token token, String... symbols) {
            for (String symbol : symbols) {
                if (token.is(symbol)) {
                    return true;
                }
            }
            return false;
        }

        private Expr unary() {
            int times = 0;
            while (accept("-")) {
                times++;
            }
            Expr operand = primary();
            return times == 0 ? operand : new Prefix("-", times, operand);
        }

        private Expr primary() {
            Token token = peek();
            switch (token.kind()) {
                case NUMBER -> {
                    next();
                    return new NumberLiteral(token.text());
                }
                case STRING -> {
                    next();
                    return new StringLiteral(token.text());
                }
                case QUOTED -> {
                    return path();
                }
                case WORD -> {
                    return word(token);
                }
                default -> {
                    if (!accept("(")) {
                        throw error("ParseExpectedExpression");
                    }
                    if (peek().isWord("select")) {
                        throw error("ParseUnsupportedSelect");
                    }
                    Expr inner = expression();
                    expect(")", "ParseExpectedTokenType");
                    return inner;
                }
            }
        }

        private Expr word(Token token) {
            String word = token.lower();
            if (word.equals("case")) {
                next();
                return caseExpression();
            }
            if (peek(1).is("(")) {
                position += 2;
                return call(word);
            }
            switch (word) {
                case "true", "false", "null" -> {
                    next();
                    return new Constant(word.toUpperCase(Locale.ROOT));
                }
                case "missing" -> {
                    next();
                    return new Constant("NULL");
                }
                case "cast" -> throw error("ParseExpectedLeftParenAfterCast");
                case "select" -> throw error("ParseUnsupportedSelect");
                default -> {
                    if (RESERVED.contains(word)) {
                        throw error("ParseUnExpectedKeyword");
                    }
                    return path();
                }
            }
        }

        private Expr caseExpression() {
            boolean searched = peek().isWord("when") || peek().isWord("else") || peek().isWord("end");
            Expr operand = searched ? null : expression();
            if (!peek().isWord("when")) {
                throw error("ParseExpectedWhenClause");
            }
            List<Expr> conditions = new ArrayList<>();
            List<Expr> results = new ArrayList<>();
            while (acceptWord("when")) {
                conditions.add(expression());
                expectWord("then", "ParseExpectedKeyword");
                results.add(expression());
            }
            Expr otherwise = acceptWord("else") ? expression() : null;
            expectWord("end", "ParseExpectedKeyword");
            return new Case(operand, conditions, results, otherwise);
        }

        // The opening parenthesis has been read.
        private Expr call(String function) {
            return switch (function) {
                case "avg", "count", "max", "min", "sum" -> aggregate(function);
                case "coalesce" -> new Call(function, arguments(1, Integer.MAX_VALUE));
                case "nullif" -> new Call(function, arguments(2, 2));
                case "char_length", "character_length", "lower", "upper" -> new Call(function, arguments(1, 1));
                case "cast" -> cast();
                case "extract" -> extract();
                case "substring" -> substring();
                case "trim" -> trim();
                case "date_add" -> dateAdd();
                case "date_diff" -> dateDiff();
                case "to_timestamp" -> {
                    timestamps = true;
                    yield new Cast(arguments(1, 1).get(0), "TIMESTAMPTZ");
                }
                case "utcnow" -> {
                    arguments(0, 0);
                    timestamps = true;
                    yield new Call("get_current_timestamp", List.of());
                }
                case "to_string" -> throw notImplemented("TO_STRING");
                default -> throw error("UnsupportedFunction");
            };
        }

        private Expr aggregate(String function) {
            if (accept("*")) {
                if (!function.equals("count")) {
                    throw error("ParseUnsupportedCallWithStar");
                }
                expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
                return new CountAll();
            }
            List<Expr> arguments = arguments();
            if (arguments.size() > 1) {
                throw error("ParseNonUnaryAgregateFunctionCall");
            }
            if (arguments.isEmpty()) {
                throw error("EvaluatorInvalidArguments");
            }
            return new Call(function, arguments);
        }

        private Expr cast() {
            Expr value = expression();
            expectWord("as", "ParseExpectedKeyword");
            Token type = next();
            String duckType = type.kind() == Kind.WORD ? TYPES.get(type.lower()) : null;
            if (duckType == null) {
                throw error("ParseExpectedTypeName");
            }
            if (duckType.equals("DECIMAL") && accept("(")) {
                BigInteger precision = typeParameter();
                BigInteger scale = accept(",") ? typeParameter() : null;
                if (precision.signum() == 0 || precision.compareTo(MAX_PRECISION) > 0
                        || scale != null && scale.compareTo(precision) > 0) {
                    throw error("ParseInvalidTypeParam");
                }
                expect(")", "ParseExpectedTokenType");
                duckType += "(" + precision + (scale != null ? ", " + scale : "") + ")";
            }
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            timestamps |= duckType.equals("TIMESTAMPTZ");
            return new Cast(value, duckType);
        }

        private BigInteger typeParameter() {
            Token parameter = next();
            if (parameter.kind() != Kind.NUMBER || !digits(parameter.text())) {
                throw error("ParseInvalidTypeParam");
            }
            return new BigInteger(parameter.text());
        }

        private Expr extract() {
            String part = datePart(EXTRACT_PARTS);
            if (part.startsWith("timezone_")) {
                throw notImplemented(part.toUpperCase(Locale.ROOT)
                        + ": DuckDB holds a timestamp in UTC, not with the offset it was written with");
            }
            timestamps = true;
            expectWord("from", "ParseExpectedKeyword");
            Expr value = expression();
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            return new Extract(part, value);
        }

        private Expr dateAdd() {
            String part = datePart(DATE_PARTS);
            timestamps = true;
            expect(",", "ParseExpectedArgumentDelimiter");
            Expr quantity = expression();
            expect(",", "ParseExpectedArgumentDelimiter");
            Expr timestamp = expression();
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            Expr interval = new Call("to_" + part + "s", List.of(new Cast(quantity, "INTEGER")));
            return new Chain(timestamp, List.of("+"), List.of(interval));
        }

        // S3 Select counts whole periods between the two, as DuckDB's date_sub does; date_diff counts boundaries.
        private Expr dateDiff() {
            String part = datePart(DATE_PARTS);
            timestamps = true;
            expect(",", "ParseExpectedArgumentDelimiter");
            Expr from = expression();
            expect(",", "ParseExpectedArgumentDelimiter");
            Expr to = expression();
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            return new Call("date_sub", List.of(new StringLiteral(part), from, to));
        }

        private String datePart(Set<String> parts) {
            Token part = next();
            if (part.kind() != Kind.WORD || !parts.contains(part.lower())) {
                throw error("ParseExpectedDatePart");
            }
            return part.lower();
        }

        private Expr substring() {
            Expr value = expression();
            List<Expr> arguments = new ArrayList<>(List.of(value));
            if (acceptWord("from")) {
                arguments.add(expression());
                if (acceptWord("for")) {
                    arguments.add(expression());
                }
            } else {
                expect(",", "ParseExpectedArgumentDelimiter");
                arguments.add(expression());
                if (accept(",")) {
                    arguments.add(expression());
                }
            }
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            return new Call("substring", arguments);
        }

        private Expr trim() {
            String function = "trim";
            Expr characters = null;
            Expr value;
            Token side = peek();
            if (side.isWord("leading") || side.isWord("trailing") || side.isWord("both")) {
                next();
                function = switch (side.lower()) {
                    case "leading" -> "ltrim";
                    case "trailing" -> "rtrim";
                    default -> "trim";
                };
                if (!peek().isWord("from")) {
                    characters = expression();
                }
                expectWord("from", "ParseExpectedKeyword");
                value = expression();
            } else {
                value = expression();
                if (acceptWord("from")) {
                    characters = value;
                    value = expression();
                }
            }
            expect(")", "ParseExpectedRightParenBuiltinFunctionCall");
            return new Call(function, List.of(value, characters != null ? characters : new StringLiteral(" ")));
        }

        private List<Expr> arguments(int fewest, int most) {
            List<Expr> arguments = arguments();
            if (arguments.size() < fewest || arguments.size() > most) {
                throw error("EvaluatorInvalidArguments");
            }
            return arguments;
        }

        // The opening parenthesis has been read; reads through the closing one.
        private List<Expr> arguments() {
            List<Expr> arguments = new ArrayList<>();
            if (accept(")")) {
                return arguments;
            }
            do {
                arguments.add(expression());
            } while (accept(","));
            if (!accept(")")) {
                throw error(peek().kind() == Kind.END
                        ? "ParseExpectedRightParenBuiltinFunctionCall" : "ParseExpectedArgumentDelimiter");
            }
            return arguments;
        }

        private Path path() {
            List<Step> steps = new ArrayList<>();
            steps.add(name());
            while (true) {
                if (accept(".")) {
                    if (peek().is("*")) {
                        throw error("ParseInvalidContextForWildcardInSelectList");
                    }
                    steps.add(name());
                } else if (accept("[")) {
                    steps.add(pathIndex());
                } else {
                    return new Path(steps);
                }
            }
        }

        private Step pathIndex() {
            Token index = next();
            if (index.is("*")) {
                throw notImplemented("wildcard paths");
            }
            Step step;
            if (index.kind() == Kind.STRING && !index.text().isEmpty()) {
                step = new Name(index.text(), true);
            } else if (index.kind() == Kind.NUMBER && digits(index.text())
                    && new BigInteger(index.text()).compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) < 0) {
                step = new Index(Long.parseLong(index.text()));
            } else {
                throw error("ParseInvalidPathComponent");
            }
            expect("]", "ParseInvalidPathComponent");
            return step;
        }

        private Name name() {
            Token token = next();
            if (token.kind() == Kind.QUOTED) {
                if (token.text().isEmpty()) {
                    throw error("ParseInvalidPathComponent");
                }
                return new Name(token.text(), true);
            }
            if (token.kind() == Kind.WORD) {
                if (RESERVED.contains(token.lower())) {
                    throw error("ParseUnExpectedKeyword");
                }
                return new Name(token.text(), false);
            }
            throw error(token.kind() == Kind.END ? "ParseExpectedExpression" : "ParseUnexpectedToken");
        }

        private static boolean digits(String text) {
            return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
        }

        private Token peek() {
            return peek(0);
        }

        private Token peek(int ahead) {
            return tokens.get(Math.min(position + ahead, tokens.size() - 1));
        }

        private Token next() {
            Token token = peek();
            if (token.kind() != Kind.END) {
                position++;
            }
            return token;
        }

        private boolean accept(String symbol) {
            if (peek().is(symbol)) {
                position++;
                return true;
            }
            return false;
        }

        private boolean acceptWord(String word) {
            if (peek().isWord(word)) {
                position++;
                return true;
            }
            return false;
        }

        private void expect(String symbol, String code) {
            if (!accept(symbol)) {
                throw error(code);
            }
        }

        private void expectWord(String word, String code) {
            if (!acceptWord(word)) {
                throw error(code);
            }
        }
    }

    /** Whether {@code step}, the first of a path, names the FROM clause's {@code alias}: the path starts at the row. */
    static boolean isAlias(Name alias, Step step) {
        return step instanceof Name(String text, boolean quoted) && names(text, quoted || alias.quoted(), alias.text());
    }

    /** Whether a name a statement writes names {@code candidate}: exactly when quoted, otherwise in any case. */
    static boolean names(String name, boolean quoted, String candidate) {
        return quoted ? name.equals(candidate) : name.equalsIgnoreCase(candidate);
    }

    /**
     * The name S3 Select gives the column {@code item} makes, the {@code position}th of the SELECT list counted from 1:
     * its alias, the name a path ends with, or else its position.
     */
    static String columnName(Name alias, Item item, int position) {
        if (item.alias() != null) {
            return item.alias();
        }
        if (namesAColumn(alias, item.expr()) && item.expr() instanceof Path(List<Step> steps)
                && steps.getLast() instanceof Name name) {
            return name.text();
        }
        return "_" + position;
    }

    private static boolean namesAColumn(Name alias, Expr expr) {
        return expr instanceof Path(List<Step> steps)
                && steps.get(steps.size() - 1) instanceof Name
                && !(steps.size() == 1 && isAlias(alias, steps.get(0)));
    }

    // ── DuckDB statement ───────────────────────────────────────────────────

    private static final class Emitter {

        private final Name alias;
        private final StringBuilder sql = new StringBuilder();

        Emitter(Name alias) {
            this.alias = alias;
        }

        String statement(Query query, String reader) {
            sql.append("SELECT ");
            if (query.items() == null) {
                sql.append('*');
            } else {
                for (int i = 0; i < query.items().size(); i++) {
                    if (i > 0) {
                        sql.append(", ");
                    }
                    item(query.items().get(i), i + 1);
                }
            }
            sql.append(" FROM ").append(reader).append(" AS ").append(RELATION);
            if (query.where() != null) {
                sql.append(" WHERE ");
                emit(query.where());
            }
            if (query.limit() != null) {
                sql.append(" LIMIT ").append(query.limit());
            }
            return sql.toString();
        }

        // An item with no alias of its own is named as S3 Select names it: a column by its name, anything
        // else by its position.
        private void item(Item item, int position) {
            emit(item.expr());
            if (item.alias() != null) {
                sql.append(" AS ").append(identifier(item.alias()));
            } else if (!(item.expr() instanceof AllOf) && !namesAColumn(alias, item.expr())) {
                sql.append(" AS ").append(identifier("_" + position));
            }
        }

        private void emit(Expr expr) {
            switch (expr) {
                case NumberLiteral(var text) -> sql.append(text);
                case StringLiteral(var value) -> sql.append(FlociDuckClient.literal(value));
                case Constant(var keyword) -> sql.append(keyword);
                case Path(var steps) -> path(steps);
                case AllOf(var owner) -> sql.append(RELATION).append(".*");
                case Prefix(var operator, var times, var operand) -> {
                    String open = operator.equals("NOT") ? "(NOT " : "(-";
                    sql.append(open.repeat(times));
                    emit(operand);
                    sql.append(")".repeat(times));
                }
                case Chain(var first, var operators, var operands) -> {
                    sql.append('(');
                    emit(first);
                    for (int i = 0; i < operators.size(); i++) {
                        sql.append(' ').append(operators.get(i)).append(' ');
                        emit(operands.get(i));
                    }
                    sql.append(')');
                }
                case Compare(var left, var operator, var right) -> {
                    sql.append('(');
                    emit(left);
                    sql.append(' ').append(operator).append(' ');
                    emit(right);
                    sql.append(')');
                }
                case Between(var value, var low, var high, var negated) -> {
                    sql.append('(');
                    emit(value);
                    sql.append(negated ? " NOT BETWEEN " : " BETWEEN ");
                    emit(low);
                    sql.append(" AND ");
                    emit(high);
                    sql.append(')');
                }
                case In(var value, var items, var negated) -> {
                    sql.append('(');
                    emit(value);
                    sql.append(negated ? " NOT IN " : " IN ");
                    list(items);
                    sql.append(')');
                }
                case Like(var value, var pattern, var escape, var negated) -> {
                    sql.append('(');
                    emit(value);
                    sql.append(negated ? " NOT LIKE " : " LIKE ");
                    emit(pattern);
                    if (escape != null) {
                        sql.append(" ESCAPE ");
                        emit(escape);
                    }
                    sql.append(')');
                }
                case IsNull(var value, var negated) -> {
                    sql.append('(');
                    emit(value);
                    sql.append(negated ? " IS NOT NULL)" : " IS NULL)");
                }
                case Case(var operand, var conditions, var results, var otherwise) -> {
                    sql.append("(CASE");
                    if (operand != null) {
                        sql.append(' ');
                        emit(operand);
                    }
                    for (int i = 0; i < conditions.size(); i++) {
                        sql.append(" WHEN ");
                        emit(conditions.get(i));
                        sql.append(" THEN ");
                        emit(results.get(i));
                    }
                    if (otherwise != null) {
                        sql.append(" ELSE ");
                        emit(otherwise);
                    }
                    sql.append(" END)");
                }
                case Cast(var value, var type) -> {
                    sql.append("CAST(");
                    emit(value);
                    sql.append(" AS ").append(type).append(')');
                }
                case Call(var function, var arguments) -> {
                    sql.append(function);
                    list(arguments);
                }
                case CountAll() -> sql.append("count(*)");
                case Extract(var part, var value) -> {
                    sql.append("extract(").append(part).append(" FROM ");
                    emit(value);
                    sql.append(')');
                }
            }
        }

        private void list(List<Expr> items) {
            sql.append('(');
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                emit(items.get(i));
            }
            sql.append(')');
        }

        // A path that starts with the FROM clause's alias starts at the row itself.
        private void path(List<Step> steps) {
            sql.append(RELATION);
            for (int i = isAlias(alias, steps.get(0)) ? 1 : 0; i < steps.size(); i++) {
                switch (steps.get(i)) {
                    case Name(var text, var quoted) -> sql.append('.').append(identifier(text));
                    case Index(var index) -> sql.append('[').append(index + 1).append(']');
                }
            }
        }

        private static String identifier(String name) {
            return '"' + name.replace("\"", "\"\"") + '"';
        }
    }
}
