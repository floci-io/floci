package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public class DynamoDbPartiQLParser {

    enum TType {
        SELECT, FROM, WHERE, INSERT, INTO, VALUE,
        UPDATE, SET, REMOVE, DELETE, AND, BETWEEN,
        IDENT, STRING, NUMBER, BOOL, NULL, QUESTION,
        EQ, NE, LT, LE, GT, GE,
        LPAREN, RPAREN, LBRACE, RBRACE, COMMA, COLON, DOT,
        OR, NOT, IN, IS, MISSING, RETURNING, ALL, MODIFIED, OLD, NEW,
        PLUS, MINUS, LBRACKET, RBRACKET,
        LBAG, RBAG, SEMICOLON,
        ORDER, BY, ASC, DESC,
        EOF
    }

    record Token(TType type, String value, int start) {
        Token(TType type, String value) {
            this(type, value, -1);
        }
    }

    // --- AST node types ---

    public sealed interface Seg permits Seg.Name, Seg.Index {
        record Name(String value)  implements Seg {}
        record Index(long value)   implements Seg {}
    }

    public record Path(List<Seg> segments) {

        public String root() {
            return ((Seg.Name) segments.getFirst()).value();
        }

        public boolean isRootOnly() {
            return segments.size() == 1;
        }

        String leafName() {
            int last = segments.size() - 1;
            while (segments.get(last) instanceof Seg.Index) {
                last--;
            }
            StringBuilder name = new StringBuilder(((Seg.Name) segments.get(last)).value());
            for (Seg trailing : segments.subList(last + 1, segments.size())) {
                name.append('[').append(((Seg.Index) trailing).value()).append(']');
            }
            return name.toString();
        }

        String display() {
            return segments.stream()
                    .map(segment -> switch (segment) {
                        case Seg.Name name -> name.value();
                        case Seg.Index index -> "[" + index.value() + "]";
                    })
                    .collect(Collectors.joining(", ", "[", "]"));
        }
    }

    public enum Returning {
        NONE("NONE"),
        ALL_OLD("ALL_OLD"),
        ALL_NEW("ALL_NEW"),
        MODIFIED_OLD("UPDATED_OLD"),
        MODIFIED_NEW("UPDATED_NEW");

        private final String returnValues;

        Returning(String returnValues) {
            this.returnValues = returnValues;
        }

        String returnValues() {
            return returnValues;
        }

        String clause() {
            return "RETURNING " + name().replace('_', ' ') + " *";
        }
    }

    record OrderTerm(String attribute, boolean descending) {}

    public sealed interface Stmt permits Stmt.Select, Stmt.Insert, Stmt.Update, Stmt.Delete, Stmt.Exists {
        String table();
        List<Cond> where();
        record Select(String table, String index, List<Path> columns, List<Cond> where,
                      List<OrderTerm> orderBy)                              implements Stmt {}
        record Insert(String table, Map<String, PVal> item)                 implements Stmt {
            @Override
            public List<Cond> where() {
                return List.of();
            }
        }
        record Update(String table, String index, List<SetClause> sets, List<Path> removes,
                      List<Cond> where, Returning returning)                implements Stmt {}
        record Delete(String table, String index, List<Cond> where, Returning returning) implements Stmt {}
        record Exists(Select select) implements Stmt {
            @Override
            public String table() {
                return select.table();
            }

            @Override
            public List<Cond> where() {
                return select.where();
            }
        }
    }

    /** A statement's verb and the table and index it acts on. */
    public record StatementTarget(String verb, String table, String index) {
    }

    /**
     * The verb of a single statement and the table and index it names, as execution parses it once its FROM clause
     * checks pass, before it binds the request's parameters or checks the statement's terms: {@code SELECT},
     * {@code INSERT}, {@code UPDATE} or {@code DELETE}, and for an {@code EXISTS} statement those of "the SELECT
     * statement that the function evaluates"
     * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-functions.exists.html). A statement whose
     * FROM clause execution refuses is read from its keyword tokens, with no index (an update may lead with
     * {@code FROM}). Empty for a statement the tokenizer refuses or of any other verb, or one naming no table, which
     * the handler refuses after the credential and policy checks.
     */
    public static Optional<StatementTarget> target(String statement) {
        if (statement == null || statement.isBlank()) {
            return Optional.empty();
        }
        AtomicReference<Stmt> reached = new AtomicReference<>();
        try {
            parse(statement, List.of(), true, reached::set);
        } catch (Exception ignored) {
            // Execution checks the statement's terms against the request's parameters after its target, and reports a
            // malformed statement after the credential and policy checks have run.
        }
        if (reached.get() != null) {
            StatementTarget target = switch (reached.get()) {
                case Stmt.Select select -> new StatementTarget("SELECT", select.table(), select.index());
                case Stmt.Insert insert -> new StatementTarget("INSERT", insert.table(), null);
                case Stmt.Update update -> new StatementTarget("UPDATE", update.table(), update.index());
                case Stmt.Delete delete -> new StatementTarget("DELETE", delete.table(), delete.index());
                case Stmt.Exists exists -> new StatementTarget("SELECT", exists.table(), exists.select().index());
            };
            return target.table() == null || target.table().isEmpty() ? Optional.empty()
                    : Optional.of(new StatementTarget(target.verb(), target.table(),
                            target.index() == null || target.index().isEmpty() ? null : target.index()));
        }
        List<Token> tokens;
        try {
            tokens = tokenize(statement.trim());
        } catch (Exception ignored) {
            return Optional.empty();
        }
        String verb = switch (tokens.getFirst().type()) {
            case SELECT -> "SELECT";
            case INSERT -> "INSERT";
            case UPDATE, FROM -> "UPDATE";
            case DELETE -> "DELETE";
            default -> null;
        };
        String table = extractTable(statement);
        return verb == null || table == null || table.isEmpty() ? Optional.empty()
                : Optional.of(new StatementTarget(verb, table, null));
    }

    /**
     * Extracts the target table name from a PartiQL statement using the parser tokenizer,
     * ensuring quoted attribute names containing SQL keywords are not mistakenly treated as table names.
     */
    public static String extractTable(String statement) {
        if (statement == null || statement.isBlank()) {
            return null;
        }
        try {
            return parse(statement, List.of(), true).table();
        } catch (Exception e) {
            try {
                List<Token> tokens = tokenize(statement.trim());
                for (int i = 0; i < tokens.size(); i++) {
                    Token t = tokens.get(i);
                    if (t.type() == TType.FROM || t.type() == TType.INTO || t.type() == TType.UPDATE) {
                        if (i + 1 < tokens.size()) {
                            Token next = tokens.get(i + 1);
                            if (next.type() == TType.IDENT || next.type() == TType.STRING) {
                                return next.value();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return null;
        }
    }

    sealed interface PVal permits PVal.Str, PVal.Num, PVal.Bool, PVal.Null, PVal.Av,
            PVal.ListOf, PVal.Tuple, PVal.Bag, PVal.Attribute {

        default boolean isLiteral() {
            return true;
        }

        record Str(String v)       implements PVal {}
        record Num(String v)       implements PVal {}
        record Bool(boolean v)     implements PVal {}
        record Null()              implements PVal {}
        // A parameter of a type with no literal syntax, kept as its wire node.
        record Av(String type, JsonNode node) implements PVal {}
        record ListOf(List<PVal> items)          implements PVal {}
        record Tuple(Map<String, PVal> fields)   implements PVal {}
        record Bag(String type, List<PVal> members) implements PVal {}

        // An operand of a condition only, never part of a literal.
        record Attribute(Path path) implements PVal {
            @Override
            public boolean isLiteral() {
                return false;
            }
        }
    }

    sealed interface Cond permits Cond.Leaf, Cond.And, Cond.Or, Cond.Not {

        default Optional<String> bareAttribute() {
            return Optional.empty();
        }

        sealed interface Leaf extends Cond permits Eq, Cmp, Between, BeginsWith, In, Missing,
                Contains, AttributeType, SizeCmp, IsType {
            Path path();

            @Override
            default Optional<String> bareAttribute() {
                return path().isRootOnly() ? Optional.of(path().root()) : Optional.empty();
            }

            default List<PVal> operands() {
                return switch (this) {
                    case Eq eq -> List.of(eq.val());
                    case Cmp cmp -> List.of(cmp.val());
                    case Between between -> List.of(between.lo(), between.hi());
                    case BeginsWith beginsWith -> List.of(beginsWith.prefix());
                    case In in -> in.values();
                    case Contains contains -> List.of(contains.operand());
                    case AttributeType attributeType -> List.of(attributeType.type());
                    case SizeCmp sizeCmp -> List.of(sizeCmp.val());
                    default -> List.of();
                };
            }

            default Stream<String> attributes() {
                return Stream.concat(Stream.of(path().root()), operands().stream()
                        .flatMap(operand -> operand instanceof PVal.Attribute attribute
                                ? Stream.of(attribute.path().root()) : Stream.empty()));
            }
        }

        record Eq(Path path, PVal val)                          implements Leaf {}
        record Cmp(Path path, String op, PVal val)              implements Leaf {}
        record Between(Path path, PVal lo, PVal hi)             implements Leaf {}
        record BeginsWith(Path path, PVal prefix)               implements Leaf {}
        record In(Path path, List<PVal> values)                 implements Leaf {}
        record Missing(Path path, boolean negated)              implements Leaf {}
        record Contains(Path path, PVal operand)                implements Leaf {}
        record AttributeType(Path path, PVal type)              implements Leaf {}
        record SizeCmp(Path path, String op, PVal val)          implements Leaf {}
        record IsType(Path path, PartiQLType type, boolean negated) implements Leaf {}
        record And(List<Cond> operands)                         implements Cond {}
        record Or(List<Cond> operands)                          implements Cond {}
        record Not(Cond operand)                                implements Cond {}
    }

    enum PartiQLType {
        MISSING(0, null), NULL(0, "NULL"), BOOLEAN(0, "BOOL"), SMALLINT(0, null), INTEGER(0, null),
        INTEGER4(0, null), INTEGER8(0, null), FLOAT(1, null), REAL(0, null), DOUBLE_PRECISION(0, null),
        DECIMAL(2, null), NUMERIC(2, "N"), CHARACTER(1, null), CHARACTER_VARYING(1, null), STRING(0, "S"),
        SYMBOL(0, null), CLOB(0, null), BLOB(0, "B"), STRUCT(0, "M"), TUPLE(0, "M"), LIST(0, "L"),
        SEXP(0, null), BAG(0, null), DATE(0, null), TIME(1, null), TIME_WITH_TIME_ZONE(1, null),
        TIMESTAMP(0, null), ANY(0, null);

        private final int maxArity;
        private final String attributeType;

        PartiQLType(int maxArity, String attributeType) {
            this.maxArity = maxArity;
            this.attributeType = attributeType;
        }

        String attributeType() {
            return attributeType;
        }

        boolean supported() {
            return this == MISSING || attributeType != null;
        }

        String className() {
            StringBuilder name = new StringBuilder();
            for (String word : name().split("_")) {
                name.append(word.charAt(0)).append(word.substring(1).toLowerCase(Locale.ROOT));
            }
            return name.append("Type").toString();
        }
    }

    sealed interface Operand permits Operand.Value, Operand.Attribute, Operand.ListAppend,
            Operand.IfNotExists, Operand.Binary {
        record Value(PVal val)      implements Operand {}
        record Attribute(Path path) implements Operand {}
        record ListAppend(Operand first, Operand second) implements Operand {}
        record IfNotExists(Path path, Operand fallback) implements Operand {}
        record Binary(Operand left, String op, Operand right) implements Operand {}
    }

    sealed interface SetClause permits Assign, SetAdd, SetDelete {
        Path path();
    }

    record Assign(Path path, Operand value) implements SetClause {}
    record SetAdd(Path path, PVal bag)      implements SetClause {}
    record SetDelete(Path path, PVal bag)   implements SetClause {}

    // --- Tokenizer ---

    private static final String NOT_WELL_FORMED = "Statement wasn't well formed, can't be processed: ";
    private static final String UNEXPECTED_TOKEN = NOT_WELL_FORMED + "Unexpected token after expression";

    static List<Token> tokenize(String input) {
        List<Token> tokens = new ArrayList<>();
        int i = 0, n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (isSpace(c)) { i++; continue; }
            if (input.startsWith("--", i)) {
                while (i < n && input.charAt(i) != '\n' && input.charAt(i) != '\r') i++;
                continue;
            }
            if (input.startsWith("/*", i)) {
                int end = input.indexOf("*/", i + 2);
                if (end < 0) {
                    throw validationEx(NOT_WELL_FORMED);
                }
                i = end + 2;
                continue;
            }
            if (c == '\'') {
                StringBuilder text = new StringBuilder();
                int quoteStart = i;
                i++;
                while (i < n && (input.charAt(i) != '\'' || (i + 1 < n && input.charAt(i + 1) == '\''))) {
                    text.append(input.charAt(i));
                    i += input.charAt(i) == '\'' ? 2 : 1;
                }
                if (i >= n) {
                    throw validationEx(NOT_WELL_FORMED);
                }
                tokens.add(new Token(TType.STRING, text.toString(), quoteStart));
                i++;
                continue;
            }
            if (c == '"') {
                int start = ++i;
                while (i < n && input.charAt(i) != '"') i++;
                if (i >= n) {
                    throw validationEx(NOT_WELL_FORMED);
                }
                tokens.add(new Token(TType.IDENT, input.substring(start, i), start - 1));
                i++;
                continue;
            }
            if (c == '?') { tokens.add(new Token(TType.QUESTION, "?", i)); i++; continue; }
            if (c == '*') { tokens.add(new Token(TType.IDENT, "*", i)); i++; continue; }
            if (c == '=') { tokens.add(new Token(TType.EQ, "=", i)); i++; continue; }
            if (c == '!' && i + 1 < n && input.charAt(i + 1) == '=') { tokens.add(new Token(TType.NE, "!=")); i += 2; continue; }
            if (c == '<' && i + 1 < n && input.charAt(i + 1) == '<') { tokens.add(new Token(TType.LBAG, "<<", i)); i += 2; continue; }
            if (c == '>' && i + 1 < n && input.charAt(i + 1) == '>') { tokens.add(new Token(TType.RBAG, ">>")); i += 2; continue; }
            if (c == '<') {
                if (i + 1 < n && input.charAt(i + 1) == '>') { tokens.add(new Token(TType.NE, "<>")); i += 2; }
                else if (i + 1 < n && input.charAt(i + 1) == '=') { tokens.add(new Token(TType.LE, "<=")); i += 2; }
                else { tokens.add(new Token(TType.LT, "<")); i++; }
                continue;
            }
            if (c == '>') {
                if (i + 1 < n && input.charAt(i + 1) == '=') { tokens.add(new Token(TType.GE, ">=")); i += 2; }
                else { tokens.add(new Token(TType.GT, ">")); i++; }
                continue;
            }
            if (c == '(') { tokens.add(new Token(TType.LPAREN, "(")); i++; continue; }
            if (c == ')') { tokens.add(new Token(TType.RPAREN, ")")); i++; continue; }
            if (c == '{') { tokens.add(new Token(TType.LBRACE, "{", i)); i++; continue; }
            if (c == '}') { tokens.add(new Token(TType.RBRACE, "}")); i++; continue; }
            if (c == '[') { tokens.add(new Token(TType.LBRACKET, "[", i)); i++; continue; }
            if (c == ']') { tokens.add(new Token(TType.RBRACKET, "]")); i++; continue; }
            if (c == ',') { tokens.add(new Token(TType.COMMA, ",")); i++; continue; }
            if (c == ':') { tokens.add(new Token(TType.COLON, ":")); i++; continue; }
            if (c == ';') { tokens.add(new Token(TType.SEMICOLON, ";")); i++; continue; }
            if (startsNumber(input, i, tokens)) {
                int start = i;
                if (c == '-') i++;
                boolean pointSeen = false;
                while (i < n && (isDigit(input.charAt(i)) || (input.charAt(i) == '.' && !pointSeen))) {
                    pointSeen |= input.charAt(i) == '.';
                    i++;
                }
                i = skipExponent(input, i);
                String number = input.substring(start, i);
                requireRepresentable(number);
                tokens.add(new Token(TType.NUMBER, number, start));
                continue;
            }
            if (c == '.') { tokens.add(new Token(TType.DOT, ".")); i++; continue; }
            if (c == '+') { tokens.add(new Token(TType.PLUS, "+", i)); i++; continue; }
            if (c == '-') { tokens.add(new Token(TType.MINUS, "-", i)); i++; continue; }
            if (startsName(c)) {
                int start = i;
                while (i < n && (startsName(input.charAt(i)) || isDigit(input.charAt(i)))) i++;
                String word = input.substring(start, i);
                TType type = switch (word.toUpperCase(Locale.ROOT)) {
                    case "SELECT"        -> TType.SELECT;
                    case "FROM"          -> TType.FROM;
                    case "WHERE"         -> TType.WHERE;
                    case "INSERT"        -> TType.INSERT;
                    case "INTO"          -> TType.INTO;
                    case "VALUE"         -> TType.VALUE;
                    case "UPDATE"        -> TType.UPDATE;
                    case "SET"           -> TType.SET;
                    case "REMOVE"        -> TType.REMOVE;
                    case "DELETE"        -> TType.DELETE;
                    case "AND"           -> TType.AND;
                    case "OR"            -> TType.OR;
                    case "NOT"           -> TType.NOT;
                    case "IN"            -> TType.IN;
                    case "IS"            -> TType.IS;
                    case "MISSING"       -> TType.MISSING;
                    case "BETWEEN"       -> TType.BETWEEN;
                    case "RETURNING"     -> TType.RETURNING;
                    case "ALL"           -> TType.ALL;
                    case "MODIFIED"      -> TType.MODIFIED;
                    case "OLD"           -> TType.OLD;
                    case "NEW"           -> TType.NEW;
                    case "ORDER"         -> TType.ORDER;
                    case "BY"            -> TType.BY;
                    case "ASC"           -> TType.ASC;
                    case "DESC"          -> TType.DESC;
                    case "TRUE", "FALSE" -> TType.BOOL;
                    case "NULL"          -> TType.NULL;
                    default              -> TType.IDENT;
                };
                tokens.add(new Token(type, word, start));
                continue;
            }
            throw validationEx(NOT_WELL_FORMED);
        }
        tokens.add(new Token(TType.EOF, ""));
        return tokens;
    }

    private static int skipExponent(String input, int i) {
        int n = input.length();
        if (i >= n || (input.charAt(i) != 'e' && input.charAt(i) != 'E')) {
            return i;
        }
        int digits = i + 1;
        if (digits < n && (input.charAt(digits) == '+' || input.charAt(digits) == '-')) {
            digits++;
        }
        if (digits >= n || !isDigit(input.charAt(digits))) {
            return i;
        }
        while (digits < n && isDigit(input.charAt(digits))) {
            digits++;
        }
        return digits;
    }

    // A literal may start with its point (.5) or its sign (-5, -.5). After an operand a
    // point is a path step and a minus is an operator.
    private static boolean startsNumber(String input, int i, List<Token> tokens) {
        char c = input.charAt(i);
        if (isDigit(c)) {
            return true;
        }
        if (endsOperand(tokens)) {
            return false;
        }
        if (c == '-') {
            return i + 1 < input.length() && startsUnsignedNumber(input, i + 1);
        }
        return startsUnsignedNumber(input, i);
    }

    private static boolean startsUnsignedNumber(String input, int i) {
        char c = input.charAt(i);
        return isDigit(c)
                || (c == '.' && i + 1 < input.length() && isDigit(input.charAt(i + 1)));
    }

    // DynamoDB's PartiQL lexer reads only these as spaces, digits and name characters, all ASCII.
    // It refuses any other character outside a string or a quoted name.
    private static boolean isSpace(char c) {
        return c == ' ' || ('\t' <= c && c <= '\r');
    }

    private static boolean isDigit(char c) {
        return '0' <= c && c <= '9';
    }

    private static boolean startsName(char c) {
        return ('a' <= c && c <= 'z') || ('A' <= c && c <= 'Z') || c == '_' || c == '$';
    }

    // DynamoDB reads the exponent as a 32-bit integer and refuses a literal whose exponent,
    // or whose scale once the exponent is applied, does not fit one.
    private static void requireRepresentable(String number) {
        int exponentAt = Math.max(number.indexOf('e'), number.indexOf('E'));
        try {
            if (exponentAt >= 0) {
                Integer.parseInt(number.substring(exponentAt + 1));
            }
            new BigDecimal(number);
        } catch (NumberFormatException expected) {
            throw validationEx(NOT_WELL_FORMED);
        }
    }

    // --- Recursive-descent parser ---

    private final String statement;
    private final List<Token> tokens;
    private final List<JsonNode> parameters;
    private int pos = 0;
    private int paramIdx = 0;
    // DynamoDB checks the FROM clause once the whole statement parses, before any literal in it.
    private String fromClauseError;
    // DynamoDB reports these only once the whole statement parses, and the first one in the statement wins.
    private String deferredError;
    // DynamoDB checks operands once it has read every term, and the first one in the statement wins.
    private String expressionError;
    // How many calls, collections and nested statements enclose the term being read.
    private int termDepth;
    private final List<NestedStatement> nestedStatements = new ArrayList<>();
    private int setOperators;
    // Built when the first error names a position.
    private LineIndex lineIndex;

    // shallow: inside one call or collection only.
    private record NestedStatement(Token keyword, boolean shallow) {}

    private DynamoDbPartiQLParser(String statement, List<JsonNode> parameters) {
        this.statement = statement;
        this.tokens = tokenize(statement);
        this.parameters = parameters;
    }

    static Stmt parse(String statement, List<JsonNode> parameters) {
        return parse(statement, parameters, false);
    }

    static Stmt parse(String statement, List<JsonNode> parameters, boolean transaction) {
        return parse(statement, parameters, transaction, stmt -> { });
    }

    // targetCheck runs once the FROM clause checks pass, before any term check.
    static Stmt parse(String statement, List<JsonNode> parameters, boolean transaction, Consumer<Stmt> targetCheck) {
        try {
            return parseStatement(statement, parameters, transaction, targetCheck);
        } catch (StackOverflowError expected) {
            // DynamoDB answers a statement nested too deep for its parser the same way, with no message.
            throw new AwsException("InternalFailure", null, 500);
        }
    }

    private static Stmt parseStatement(String statement, List<JsonNode> parameters, boolean transaction,
                                       Consumer<Stmt> targetCheck) {
        parameters.forEach(DynamoDbAttributeValueValidator::validate);
        DynamoDbPartiQLParser parser = new DynamoDbPartiQLParser(statement, parameters);
        Stmt stmt = parser.parseStmt(transaction);
        if (parser.peek().type() == TType.SEMICOLON) {
            parser.advance();
        }
        if (parser.peek().type() != TType.EOF) {
            throw validationEx(UNEXPECTED_TOKEN);
        }
        String nestedStatementError = parser.nestedStatementError(false);
        if (nestedStatementError != null) {
            throw validationEx(nestedStatementError);
        }
        // Outside a transaction DynamoDB refuses EXISTS before it checks anything inside it.
        if (stmt instanceof Stmt.Exists && !transaction) {
            throw validationEx(EXISTS_OUTSIDE_TRANSACTION);
        }
        if (parser.fromClauseError != null) {
            throw validationEx(parser.fromClauseError);
        }
        targetCheck.accept(stmt);
        if (parser.deferredError != null) {
            throw validationEx(parser.deferredError);
        }
        if (parser.expressionError != null) {
            throw validationEx(parser.expressionError);
        }
        if (stmt instanceof Stmt.Delete delete
                && delete.returning() != Returning.NONE && delete.returning() != Returning.ALL_OLD) {
            throw validationEx("Invalid returning clause: " + delete.returning().clause()
                    + ". Only RETURNING ALL OLD * is allowed in DELETE statements.");
        }
        return stmt;
    }

    static final int MAX_IN_OPERANDS = 100;

    static Stream<Cond.Leaf> leaves(Cond cond) {
        return switch (cond) {
            case Cond.Leaf leaf -> Stream.of(leaf);
            case Cond.Not not   -> leaves(not.operand());
            case Cond.And and   -> and.operands().stream().flatMap(DynamoDbPartiQLParser::leaves);
            case Cond.Or or     -> or.operands().stream().flatMap(DynamoDbPartiQLParser::leaves);
        };
    }

    private static final Set<TType> OPERAND_ENDS = EnumSet.of(TType.IDENT, TType.NUMBER, TType.STRING,
            TType.BOOL, TType.NULL, TType.QUESTION, TType.RPAREN, TType.RBRACKET, TType.RBRACE, TType.RBAG);

    private static boolean endsOperand(List<Token> tokens) {
        return !tokens.isEmpty() && OPERAND_ENDS.contains(tokens.getLast().type());
    }

    private static final String EXISTS_OUTSIDE_TRANSACTION =
            "EXISTS can only be used in ExecuteTransaction write requests.";

    private static final Set<TType> STATEMENT_ENDS = EnumSet.of(TType.SEMICOLON, TType.EOF);

    private Stmt parseStmt(boolean transaction) {
        if (peekFunction("exists") && tokens.get(pos + 2).type() == TType.SELECT) {
            advance();
            consume(TType.LPAREN);
            Stmt.Select select = parseSelect(true);
            if (peek().type() == TType.RPAREN && STATEMENT_ENDS.contains(tokens.get(pos + 1).type())) {
                advance();
                return new Stmt.Exists(select);
            }
            // DynamoDB reads anything else as a call with the SELECT as an argument. The statement starts over.
            pos = 0;
            paramIdx = 0;
            fromClauseError = null;
            deferredError = null;
            expressionError = null;
            nestedStatements.clear();
        }
        return switch (peek().type()) {
            case SELECT -> parseSelect(false);
            case INSERT -> parseInsert();
            case UPDATE -> parseUpdate();
            case FROM -> parseFromFirstUpdate();
            case DELETE -> parseDelete();
            default -> {
                requireTermStart();
                throw validationEx(expressionStatementRefusal(transaction));
            }
        };
    }

    // DynamoDB reads any other statement as one expression and refuses it by the kind of that expression.
    private String expressionStatementRefusal(boolean transaction) {
        String kind = parseTermKind();
        if (kind == null || continuesExpression(peek())) {
            return NOT_WELL_FORMED + "Expected data manipulation";
        }
        if (peek().type() == TType.SEMICOLON) {
            advance();
        }
        if (peek().type() != TType.EOF) {
            return UNEXPECTED_TOKEN;
        }
        String nestedStatementError = nestedStatementError(SHALLOW_TERM_KINDS.contains(kind));
        if (nestedStatementError != null) {
            return nestedStatementError;
        }
        // Outside a transaction DynamoDB answers any call as it answers EXISTS.
        if (CALL.equals(kind)) {
            return transaction ? "Unsupported operation in transaction." : EXISTS_OUTSIDE_TRANSACTION;
        }
        return OPERATOR.equals(kind) ? NOT_WELL_FORMED + "Expected data manipulation" : "Unsupported operation: " + kind;
    }

    // A sign on anything but a number, or IS NOT. DynamoDB refuses it with a message of its own.
    private static final String OPERATOR = "Operator";

    private static final String CALL = "Call";

    // DynamoDB keeps the arguments of these terms right below the statement.
    private static final Set<String> SHALLOW_TERM_KINDS = Set.of(CALL, "CallAgg", "List", "Bag");

    // DynamoDB refuses a nested INSERT, UPDATE or DELETE once the whole statement parses. An INSERT right below
    // the statement gets past that and fails later with a message of its own.
    private String nestedStatementError(boolean shallowAllowed) {
        for (NestedStatement nested : nestedStatements) {
            if (nested.keyword().type() != TType.INSERT || !shallowAllowed || !nested.shallow()) {
                // DynamoDB names no keyword for UPDATE.
                String keyword = switch (nested.keyword().type()) {
                    case INSERT -> "insert_into";
                    case DELETE -> "delete";
                    default -> "null";
                };
                return NOT_WELL_FORMED + "Keyword " + keyword + " only expected at the top level in the query";
            }
        }
        return nestedStatements.isEmpty() ? null : NOT_WELL_FORMED + "Unable to parse statement";
    }

    // A sign folds into the number it applies to. It binds tighter than IS and looser than a path step.
    private String parseTermKind() {
        Deque<Boolean> signedGroups = new ArrayDeque<>();
        boolean signed = skipSigns();
        while (peek().type() == TType.LPAREN) {
            advance();
            requireTermStart();
            signedGroups.push(signed);
            signed = skipSigns();
        }
        Token primary = peek();
        String kind = parsePrimaryKind();
        if (kind == null) {
            return null;
        }
        boolean number = primary.type() == TType.NUMBER;
        signed |= number && primary.value().startsWith("-");
        while (true) {
            if (addPathSteps(new ArrayList<>())) {
                kind = "Path";
                number = false;
            }
            if (signed) {
                kind = number ? "Lit" : OPERATOR;
            }
            while (peek().type() == TType.IS) {
                advance();
                boolean negated = peek().type() == TType.NOT;
                if (negated) {
                    advance();
                }
                parseTypeName(negated);
                kind = negated ? OPERATOR : "IsType";
                number = false;
            }
            if (signedGroups.isEmpty() || peek().type() != TType.RPAREN) {
                break;
            }
            advance();
            signed = signedGroups.pop();
        }
        if (signedGroups.isEmpty()) {
            return kind;
        }
        if (continuesExpression(peek())) {
            return null;
        }
        throw validationEx(NOT_WELL_FORMED + "Expected RIGHT_PAREN");
    }

    private boolean skipSigns() {
        boolean signed = false;
        while (peek().type() == TType.PLUS || peek().type() == TType.MINUS) {
            advance();
            signed = true;
        }
        return signed;
    }

    private String parsePrimaryKind() {
        Token t = peek();
        return switch (t.type()) {
            case QUESTION -> {
                advance();
                yield "Parameter";
            }
            case MISSING -> {
                advance();
                yield "Missing";
            }
            case STRING, NUMBER, BOOL, NULL -> {
                advance();
                yield "Lit";
            }
            case LBRACKET, LBRACE, LBAG -> {
                parseValue();
                yield switch (t.type()) {
                    case LBRACKET -> "List";
                    case LBRACE -> "Struct";
                    default -> "Bag";
                };
            }
            case IDENT -> {
                if (peekCall()) {
                    advance();
                    parseCallArguments(t, false);
                    yield AGGREGATE_FUNCTIONS.contains(t.value().toLowerCase(Locale.ROOT)) ? "CallAgg" : CALL;
                }
                if (isBareWord(t) && KEYWORDS.contains(t.value().toLowerCase(Locale.ROOT))
                        || tokens.get(pos + 1).type() == TType.LPAREN) {
                    yield null;
                }
                yield parsePath().segments().size() == 1 ? "Id" : "Path";
            }
            default -> null;
        };
    }

    private static final Set<TType> EXPRESSION_CONTINUATIONS = EnumSet.of(TType.EQ, TType.NE, TType.LT, TType.LE,
            TType.GT, TType.GE, TType.AND, TType.OR, TType.NOT, TType.IN, TType.BETWEEN, TType.PLUS, TType.MINUS);

    private boolean continuesExpression(Token t) {
        return EXPRESSION_CONTINUATIONS.contains(t.type()) || isStar(t)
                || Stream.of("LIKE", "UNION", "INTERSECT", "EXCEPT").anyMatch(word -> isWord(t, word));
    }

    // SELECT col [, col …] | * FROM "Table"["." "Index"] [WHERE cond [AND cond …]]
    private Stmt.Select parseSelect(boolean exists) {
        consume(TType.SELECT);
        List<Path> cols = new ArrayList<>();
        if (peek().type() == TType.IDENT && "*".equals(peek().value())) {
            Token star = advance();
            if (isStar(star) && peek().type() == TType.COMMA) {
                throw validationEx(NOT_WELL_FORMED + STAR_WITH_OTHER_ITEMS);
            }
        } else {
            cols.add(parseSelectItem());
            while (peek().type() == TType.COMMA) { advance(); cols.add(parseSelectItem()); }
        }
        if (exists) {
            // DynamoDB does not check the select list of EXISTS.
            takeError();
        } else {
            checkSelectList(cols);
        }
        consume(TType.FROM);
        requireTermStart();
        Target target = parseTarget();
        List<Cond> where = new ArrayList<>();
        if (peek().type() == TType.WHERE) { advance(); where = parseConditions(); }
        return new Stmt.Select(target.table(), target.index(), cols, where, parseOrderBy());
    }

    private void checkSelectList(List<Path> cols) {
        Set<String> names = new HashSet<>();
        for (Path col : cols) {
            if (!names.add(col.leafName())) {
                defer("Duplicate identifiers in select clause: " + col.leafName());
                return;
            }
        }
        for (int i = 1; i < cols.size(); i++) {
            for (int j = 0; j < i; j++) {
                String clash = clash(cols.get(i).segments(), cols.get(j).segments());
                if (clash != null) {
                    defer(ProjectionEvaluator.twoPathsMessage(clash, cols.get(i).display(), cols.get(j).display()));
                    return;
                }
            }
        }
    }

    private static String clash(List<Seg> a, List<Seg> b) {
        if (ProjectionEvaluator.overlap(a, b)) {
            return "overlap";
        }
        int k = 0;
        while (a.get(k).equals(b.get(k))) {
            k++;
        }
        return a.get(k) instanceof Seg.Name != b.get(k) instanceof Seg.Name ? "conflict" : null;
    }

    private static final String STAR_WITH_OTHER_ITEMS =
            "Other expressions may not be present in the select list when '*' is used without dot notation.";

    private Path parseSelectItem() {
        if (peek().type() == TType.FROM) {
            throw validationEx(NOT_WELL_FORMED
                    + "Expected identifier or an expression but found unexpected keyword 'from' in a select list.");
        }
        if (isStar(peek())) {
            throw validationEx(NOT_WELL_FORMED + STAR_WITH_OTHER_ITEMS);
        }
        if (peekCall()) {
            Token name = advance();
            defer("Unexpected path component at " + position(name));
            parseCall(name, false);
            return PATH_STAND_IN;
        }
        // DynamoDB reads a nested statement here only in parentheses.
        if (peek().type() == TType.LPAREN && peekNestedStatement()) {
            Token keyword = parseNestedStatement();
            defer("Unexpected path component at " + position(keyword));
            return PATH_STAND_IN;
        }
        return parsePath();
    }

    private List<OrderTerm> parseOrderBy() {
        if (peek().type() != TType.ORDER) {
            return List.of();
        }
        advance();
        consume(TType.BY);
        List<OrderTerm> terms = new ArrayList<>();
        do {
            if (!terms.isEmpty()) {
                advance();
            }
            requireTermStart();
            String attribute = expectIdent();
            boolean descending = peek().type() == TType.DESC;
            if (descending || peek().type() == TType.ASC) {
                advance();
            }
            terms.add(new OrderTerm(attribute, descending));
        } while (peek().type() == TType.COMMA);
        return List.copyOf(terms);
    }

    // INSERT INTO "Table" VALUE {'key': val, …}
    private Stmt.Insert parseInsert() {
        requireTermStart();
        consume(TType.INSERT);
        consume(TType.INTO);
        requireSimplePathStart();
        String table = expectTableName();
        if (peek().type() == TType.DOT) {
            advance();
            expectDotComponent();
            throw validationEx("FROM clause may only contain a single table name");
        }
        if (peek().type() != TType.VALUE) {
            requireTermStart();
            // DynamoDB reads what follows the table name as the items to insert.
            parseCallArgument(true);
            if (peek().type() == TType.SEMICOLON) {
                advance();
            }
            throw validationEx(peek().type() == TType.EOF ? INSERTING_MULTIPLE_ITEMS : UNEXPECTED_TOKEN);
        }
        consume(TType.VALUE);
        requireTermStart();
        consume(TType.LBRACE);
        return new Stmt.Insert(table, parseTupleFields());
    }

    private static final String INSERTING_MULTIPLE_ITEMS = "Unsupported operation: Inserting multiple items in a "
            + "single statement is not supported, use \"INSERT INTO tableName VALUE item\" instead";

    private Map<String, PVal> parseTupleFields() {
        Map<String, PVal> fields = new LinkedHashMap<>();
        while (peek().type() != TType.RBRACE) {
            Token keyToken = peek();
            String key = parseFieldKey("root");
            PVal value = parseFieldValue();
            checkDuplicateKey(fields, key, "root", keyToken);
            fields.put(key, value);
            if (peek().type() == TType.COMMA) {
                advance();
            }
        }
        consume(TType.RBRACE);
        return fields;
    }

    private PVal parseFieldValue() {
        if (peekNestedStatement()) {
            Token keyword = parseNestedStatement();
            defer(unsupportedType("SELECT", "root") + " at " + position(keyword));
            return new PVal.Null();
        }
        Token start = peek();
        if (start.type() == TType.MISSING || !peekCall() && isAliasName(start)) {
            advance();
            String type = start.type() == TType.MISSING ? "MISSING"
                    : addPathSteps(new ArrayList<>()) ? "PATH" : start.value();
            defer(unsupportedType(type, "root") + " at " + position(start));
            return new PVal.Null();
        }
        if (!peekCall()) {
            return parseValue();
        }
        Token name = advance();
        defer(unsupportedType(name.value().toLowerCase(Locale.ROOT), "root") + " at " + position(name));
        parseCall(name, false);
        return new PVal.Null();
    }

    // UPDATE "Table" SET attr=val [, …] [REMOVE attr [, …]] WHERE …
    private Stmt.Update parseUpdate() {
        consume(TType.UPDATE);
        requireSimplePathStart();
        Target target = parseTarget();
        Edits edits = parseEdits();
        // DynamoDB checks the WHERE clause before the SET values.
        String setError = takeError();
        consume(TType.WHERE);
        List<Cond> where = parseConditions();
        deferExpression(setError);
        return new Stmt.Update(target.table(), target.index(), edits.sets(), edits.removes(), where, parseReturning());
    }

    // FROM "Table" [WHERE …] SET attr=val [, …] [REMOVE attr [, …]], an UPDATE with the clauses in PartiQL's order
    private Stmt.Update parseFromFirstUpdate() {
        consume(TType.FROM);
        requireTermStart();
        Target target = parseTarget();
        List<Cond> where = List.of();
        if (peek().type() == TType.WHERE) { advance(); where = parseConditions(); }
        String whereError = takeError();
        Edits edits = parseEdits();
        String setError = takeError();
        deferExpression(whereError);
        deferExpression(setError);
        return new Stmt.Update(target.table(), target.index(), edits.sets(), edits.removes(), where, parseReturning());
    }

    private record Edits(List<SetClause> sets, List<Path> removes) {}

    private Edits parseEdits() {
        if (peek().type() != TType.SET && peek().type() != TType.REMOVE) {
            throw validationEx(NOT_WELL_FORMED + "Expected data manipulation");
        }
        List<SetClause> sets = new ArrayList<>();
        List<Path> removes = new ArrayList<>();
        while (peek().type() == TType.SET || peek().type() == TType.REMOVE) {
            if (peek().type() == TType.SET) {
                advance();
                sets.add(parseAssign());
                while (peek().type() == TType.COMMA) { advance(); sets.add(parseAssign()); }
            } else {
                advance();
                removes.add(parseSimplePath());
                while (peek().type() == TType.COMMA) { advance(); removes.add(parseSimplePath()); }
            }
        }
        if (setOperators > MAX_SET_OPERATORS) {
            deferExpression("The expression contains too many operators; operator count: " + (MAX_SET_OPERATORS + 1));
        }
        return new Edits(sets, removes);
    }

    private Stmt.Delete parseDelete() {
        requireTermStart();
        consume(TType.DELETE);
        consume(TType.FROM);
        requireSimplePathStart();
        Target target = parseTarget();
        consume(TType.WHERE);
        List<Cond> where = parseConditions();
        Returning returning = parseReturning();
        return new Stmt.Delete(target.table(), target.index(), where, returning);
    }

    private String expectTableName() {
        String table = expectIdent();
        if (table.isEmpty()) {
            fromClauseError = INVALID_TABLE_NAME;
        }
        return table;
    }

    private record Target(String table, String index) {}

    // "Table"["." "Index"] [[AS] alias] [AT alias] [BY alias]
    private Target parseTarget() {
        List<String> components = new ArrayList<>();
        components.add(expectIdent());
        while (peek().type() == TType.DOT) {
            advance();
            components.add(expectDotComponent());
        }
        if (components.contains("")) {
            fromClauseError = EMPTY_PATH_COMPONENT;
        } else if (2 < components.size()) {
            fromClauseError = "A path may contain at most 2 components in the FROM clause";
        }
        if (parseAliases()) {
            fromClauseError = "Aliasing is not supported";
        }
        return new Target(components.getFirst(), 1 < components.size() ? components.get(1) : null);
    }

    private boolean parseAliases() {
        boolean aliased = false;
        if (isAliasName(peek())) {
            advance();
            aliased = true;
        } else if (isWord(peek(), "AS")) {
            expectAlias();
            aliased = true;
        }
        if (isWord(peek(), "AT")) {
            expectAlias();
            aliased = true;
        }
        if (peek().type() == TType.BY) {
            expectAlias();
            aliased = true;
        }
        return aliased;
    }

    private void expectAlias() {
        String keyword = advance().value().toUpperCase(Locale.ROOT);
        if (!isAliasName(peek())) {
            throw validationEx(NOT_WELL_FORMED + "Expected identifier for " + keyword + "-alias");
        }
        advance();
    }

    private boolean isAliasName(Token token) {
        return token.type() == TType.IDENT && !isStar(token) && !isKeyword(token);
    }

    private boolean isKeyword(Token token) {
        return isBareWord(token) && KEYWORDS.contains(token.value().toLowerCase(Locale.ROOT));
    }

    // DynamoDB never reads one of these words as a name.
    private static final Set<String> KEYWORDS = Set.of(
            "absolute", "action", "add", "all", "allocate", "alter", "and", "any", "are", "as", "asc", "assertion",
            "at", "authorization", "avg", "bag", "begin", "between", "bigint", "bit", "bit_length", "blob", "bool",
            "boolean", "by", "can_cast", "can_lossless_cast", "cascade", "cascaded", "case", "cast", "catalog",
            "char", "char_length", "character", "character_length", "check", "clob", "close", "coalesce", "collate",
            "collation", "column", "commit", "conflict", "connect", "connection", "constraint", "constraints",
            "continue", "convert", "corresponding", "count", "create", "cross", "current", "current_date",
            "current_time", "current_timestamp", "current_user", "cursor", "date", "date_add", "date_diff",
            "deallocate", "dec", "decimal", "declare", "default", "deferrable", "deferred", "delete", "desc",
            "describe", "descriptor", "diagnostics", "disconnect", "distinct", "do", "domain", "double", "drop",
            "else", "end", "escape", "except", "exception", "exec", "execute", "exists", "external", "extract",
            "false", "fetch", "first", "float", "for", "foreign", "found", "from", "full", "get", "global", "go",
            "goto", "grant", "group", "having", "identity", "immediate", "in", "index", "indicator", "initially",
            "inner", "input", "insensitive", "insert", "int", "int2", "int4", "int8", "integer", "integer2",
            "integer4", "integer8", "intersect", "interval", "into", "is", "isolation", "join", "key", "language",
            "last", "left", "let", "level", "like", "limit", "list", "local", "lower", "match", "max", "min",
            "missing", "modified", "module", "names", "national", "natural", "nchar", "new", "next", "no", "not",
            "nothing", "null", "nullif", "numeric", "octet_length", "of", "offset", "old", "on", "only", "open",
            "option", "or", "order", "outer", "output", "overlaps", "pad", "partial", "pivot", "position",
            "precision", "prepare", "preserve", "primary", "prior", "privileges", "procedure", "public", "read",
            "real", "references", "relative", "remove", "restrict", "returning", "revoke", "right", "rollback",
            "rows", "schema", "scroll", "section", "select", "session", "session_user", "set", "sexp", "size",
            "smallint", "some", "space", "sql", "sqlcode", "sqlerror", "sqlstate", "string", "struct", "substring",
            "sum", "symbol", "system_user", "table", "temporary", "then", "time", "timestamp", "to", "transaction",
            "translate", "translation", "trim", "true", "tuple", "union", "unique", "unknown", "unpivot", "update",
            "upper", "usage", "user", "using", "value", "values", "varchar", "varying", "view", "when", "whenever",
            "where", "with", "work", "write", "zone"
    );

    static final String INVALID_TABLE_NAME = "Table name should be within the length [3, 255] and only contain "
            + "'a-z', 'A-Z', '0-9', '-', '_', '.'.";

    private static final String EMPTY_PATH_COMPONENT = "Path component cannot be an empty string";

    private Returning parseReturning() {
        if (peek().type() != TType.RETURNING) {
            return Returning.NONE;
        }
        advance();
        TType scope = advance().type();
        TType age = advance().type();
        Returning returning = returningOf(scope, age);
        Token star = advance();
        if (!"*".equals(star.value())) {
            throw validationEx("Expected * in the RETURNING clause, got: '" + star.value() + "'");
        }
        return returning;
    }

    private static Returning returningOf(TType scope, TType age) {
        if (scope == TType.ALL && age == TType.OLD) {
            return Returning.ALL_OLD;
        }
        if (scope == TType.ALL && age == TType.NEW) {
            return Returning.ALL_NEW;
        }
        if (scope == TType.MODIFIED && age == TType.OLD) {
            return Returning.MODIFIED_OLD;
        }
        if (scope == TType.MODIFIED && age == TType.NEW) {
            return Returning.MODIFIED_NEW;
        }
        throw validationEx("Expected ALL or MODIFIED and OLD or NEW in the RETURNING clause");
    }

    private List<Cond> parseConditions() {
        Cond cond = parseOr();
        return cond instanceof Cond.And and ? and.operands() : List.of(cond);
    }

    private Cond parseOr() {
        List<Cond> operands = new ArrayList<>();
        operands.add(parseAnd());
        while (peek().type() == TType.OR) {
            advance();
            requireRightHandSide();
            operands.add(parseAnd());
        }
        return operands.size() == 1 ? operands.getFirst() : new Cond.Or(List.copyOf(operands));
    }

    private Cond parseAnd() {
        List<Cond> operands = new ArrayList<>();
        addAndOperand(operands, parseNot());
        while (peek().type() == TType.AND) {
            advance();
            requireRightHandSide();
            addAndOperand(operands, parseNot());
        }
        return operands.size() == 1 ? operands.getFirst() : new Cond.And(List.copyOf(operands));
    }

    private static void addAndOperand(List<Cond> operands, Cond operand) {
        if (operand instanceof Cond.And and) {
            operands.addAll(and.operands());
        } else {
            operands.add(operand);
        }
    }

    private Cond parseNot() {
        if (peek().type() == TType.NOT) {
            advance();
            return new Cond.Not(parseNot());
        }
        return parseComparison();
    }

    private static final Set<TType> COMPARISONS = EnumSet.of(TType.EQ, TType.NE, TType.LT, TType.LE, TType.GT, TType.GE);

    private Cond parseComparison() {
        if (peek().type() == TType.BOOL
                && (tokens.get(pos + 1).type() == TType.EQ || tokens.get(pos + 1).type() == TType.NE)) {
            boolean flag = Boolean.parseBoolean(advance().value());
            boolean equal = advance().type() == TType.EQ;
            requireRightHandSide();
            Cond predicate = parseCond();
            return flag == equal ? predicate : new Cond.Not(predicate);
        }
        Cond cond = parseCond();
        if (peek().type() == TType.BETWEEN) {
            deferExpression(incorrectOperandType("BETWEEN", "BOOL"));
            return parsePredicate(PATH_STAND_IN, peek());
        }
        if (peek().type() == TType.IN) {
            advance();
            requireRightHandSide();
            requireTermStart();
            consume(TType.LBRACKET);
            List<Cond> matches = new ArrayList<>();
            matches.add(conditionEquals(cond));
            while (peek().type() == TType.COMMA) {
                advance();
                matches.add(conditionEquals(cond));
            }
            consume(TType.RBRACKET);
            return matches.size() == 1 ? matches.getFirst() : new Cond.Or(List.copyOf(matches));
        }
        if (!COMPARISONS.contains(peek().type())) {
            return cond;
        }
        String op = parseOp();
        requireRightHandSide();
        if (!"=".equals(op) && !"<>".equals(op)) {
            deferExpression(incorrectOperandType(op, "BOOL"));
        }
        Cond equal = conditionEquals(cond);
        return "=".equals(op) ? equal : new Cond.Not(equal);
    }

    private Cond conditionEquals(Cond cond) {
        if (peek().type() == TType.LPAREN || peekCall()) {
            Cond other = parseCond();
            return sameTruth(cond, other, new Cond.Not(other));
        }
        if (peek().type() == TType.IDENT) {
            Path path = parseConditionPath();
            return sameTruth(cond, new Cond.Eq(path, new PVal.Bool(true)), new Cond.Eq(path, new PVal.Bool(false)));
        }
        if (parseValue() instanceof PVal.Bool flag) {
            return flag.v() ? cond : new Cond.Not(cond);
        }
        return new Cond.And(List.of(cond, new Cond.Not(cond)));
    }

    private static Cond sameTruth(Cond cond, Cond whenTrue, Cond whenFalse) {
        return new Cond.Or(List.of(new Cond.And(List.of(cond, whenTrue)),
                new Cond.And(List.of(new Cond.Not(cond), whenFalse))));
    }

    // S, N and B are the only types DynamoDB gives an ordering.
    static final Set<String> ORDERED_TYPES = Set.of("S", "N", "B");

    static String typeCode(PVal val) {
        return switch (val) {
            case PVal.Str ignored  -> "S";
            case PVal.Num ignored  -> "N";
            case PVal.Bool ignored -> "BOOL";
            case PVal.Null ignored -> "NULL";
            case PVal.Av av        -> av.type();
            case PVal.ListOf ignored -> "L";
            case PVal.Tuple ignored  -> "M";
            case PVal.Bag bag        -> bag.type();
            case PVal.Attribute ignored -> null;
        };
    }

    private void requireOrdered(String op, PVal val) {
        String type = typeCode(val);
        if (type != null && !ORDERED_TYPES.contains(type)) {
            deferExpression(incorrectOperandType(op, type));
        }
    }

    private void requireDistinct(String operator, Path first, PVal other) {
        if (other instanceof PVal.Attribute attribute) {
            requireDistinct(operator, first, attribute.path());
        }
    }

    private void requireDistinct(String operator, Path first, Path other) {
        if (first != null && first.equals(other)) {
            deferExpression(firstOperandRepeated(operator, first.display()));
        }
    }

    private PVal parseConditionOperand() {
        requireTermStart();
        if (peek().type() == TType.IDENT && !peekCall()) {
            return new PVal.Attribute(parseConditionPath());
        }
        return parseValue();
    }

    private Path parseConditionPath() {
        int first = pos;
        Path path = parsePath();
        for (int i = first; i < pos; i++) {
            Token component = tokens.get(i);
            if (component.type() != TType.IDENT) {
                continue;
            }
            String name = component.value();
            if (name.isEmpty()) {
                defer(EMPTY_PATH_COMPONENT);
            } else if (isStar(component)) {
                defer("Unpivot path component like a.*.b are not supported at " + position(component));
            } else if (name.startsWith("#") || name.startsWith(":")) {
                deferExpression("An expression attribute name used in the document path is not defined; "
                        + "attribute name: " + name);
            }
        }
        return path;
    }

    private void requireBetweenBounds(PVal lo, PVal hi) {
        String loType = typeCode(lo);
        String hiType = typeCode(hi);
        if (loType == null || hiType == null || !ORDERED_TYPES.contains(loType) || !ORDERED_TYPES.contains(hiType)) {
            return;
        }
        String message = ExpressionEvaluator.betweenBoundsError(boundNode(lo), boundNode(hi),
                DynamoDbPartiQLParser::displayBound);
        if (message != null) {
            deferExpression(message);
        }
    }

    private static JsonNode boundNode(PVal val) {
        return switch (val) {
            case PVal.Str s -> JsonNodeFactory.instance.objectNode().put("S", s.v());
            case PVal.Num n -> JsonNodeFactory.instance.objectNode().put("N", n.v());
            default -> ((PVal.Av) val).node();
        };
    }

    private static String displayBound(JsonNode node) {
        String type = node.propertyNames().iterator().next();
        String text = JsonNodes.asText(node.get(type));
        return switch (type) {
            case "N" -> new BigDecimal(text).toString();
            case "B" -> "[" + text + "]";
            default -> text;
        };
    }

    static String betweenTypeMismatch(String lower, String upper) {
        return "The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: "
                + lower + ", upper bound operand: " + upper;
    }

    static String firstOperandRepeated(String operator, String operand) {
        return "The first operand must be distinct from the remaining operands for this operator or function; "
                + "operator: " + operator + ", first operand: " + operand;
    }

    static String betweenReversed(String lower, String upper) {
        return "The BETWEEN operator requires upper bound to be greater than or equal to lower bound; "
                + "lower bound operand: " + lower + ", upper bound operand: " + upper;
    }

    static String incorrectOperandType(String op, String type) {
        return "Incorrect operand type for operator or function; "
                + "operator or function: " + op + ", operand type: " + type;
    }

    static String incorrectOperandCount(String function, int count) {
        return "Incorrect number of operands for operator or function; operator or function: "
                + function + ", number of operands: " + count;
    }

    static String tooManyInOperands(int count) {
        return "The IN operator is provided with too many operands; number of operands: " + count;
    }

    static String invalidAttributeTypeName(String name) {
        return "Invalid attribute type name found; type: " + name
                + ", valid types: {" + String.join(",", ATTRIBUTE_TYPE_NAMES) + "}";
    }

    static String invalidFunctionName(String function) {
        return "Invalid function name; function: " + function;
    }

    static String documentPathRequired(String function) {
        return "Operator or function requires a document path; operator or function: " + function;
    }

    private Cond parseCond() {
        if (STATEMENT_STARTS.contains(peek().type())) {
            Token start = peek();
            parseNestedTerm();
            return peek().type() == TType.IS
                    ? parsePredicate(PATH_STAND_IN, start) : new Cond.Missing(PATH_STAND_IN, false);
        }
        if (peek().type() == TType.LPAREN) {
            advance();
            Cond grouped = parseOr();
            consume(TType.RPAREN);
            return grouped;
        }
        if (peekCall()) {
            return parseCallCondition();
        }
        Token operand = peek();
        return parsePredicate(parseConditionPath(), operand);
    }

    private Cond parsePredicate(Path path, Token operand) {
        if (peek().type() == TType.BETWEEN) {
            advance();
            requireRightHandSide();
            PVal lo = parseConditionOperand();
            consume(TType.AND);
            if (peek().type() == TType.EOF || peek().type() == TType.SEMICOLON) {
                throw validationEx(NOT_WELL_FORMED + "Expected expression after AND");
            }
            PVal hi = parseConditionOperand();
            requireOrdered("BETWEEN", lo);
            requireOrdered("BETWEEN", hi);
            requireBetweenBounds(lo, hi);
            requireDistinct("BETWEEN", path, lo);
            requireDistinct("BETWEEN", path, hi);
            return new Cond.Between(path, lo, hi);
        }
        if (peek().type() == TType.IN) {
            advance();
            requireRightHandSide();
            requireTermStart();
            consume(TType.LBRACKET);
            List<PVal> values = new ArrayList<>();
            values.add(parseConditionOperand());
            while (peek().type() == TType.COMMA) {
                advance();
                values.add(parseConditionOperand());
            }
            consume(TType.RBRACKET);
            values.forEach(value -> requireDistinct("IN", path, value));
            if (MAX_IN_OPERANDS < values.size()) {
                deferExpression(tooManyInOperands(values.size()));
            }
            return new Cond.In(path, List.copyOf(values));
        }
        if (peek().type() == TType.IS) {
            advance();
            boolean negated = peek().type() == TType.NOT;
            if (negated) {
                advance();
            }
            PartiQLType type = parseTypeName(negated);
            if (!type.supported()) {
                defer("Unsupported data type for IS operator: " + type.className()
                        + ". Supported data types are [MISSING, NULL, BOOLEAN, BLOB, STRING, NUMERIC, STRUCT, TUPLE,"
                        + " LIST] at " + position(operand));
            }
            return type == PartiQLType.MISSING ? new Cond.Missing(path, negated) : new Cond.IsType(path, type, negated);
        }
        String op = parseOp();
        requireRightHandSide();
        PVal val = parseConditionOperand();
        if (!"=".equals(op) && !"<>".equals(op)) {
            requireOrdered(op, val);
        }
        requireDistinct(op, path, val);
        return "=".equals(op) ? new Cond.Eq(path, val) : new Cond.Cmp(path, op, val);
    }

    private boolean peekFunction(String name) {
        return peek().type() == TType.IDENT && name.equalsIgnoreCase(peek().value())
                && tokens.get(pos + 1).type() == TType.LPAREN;
    }

    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of("avg", "count", "max", "min", "sum");

    private static final Set<String> KEYWORD_FUNCTIONS = Set.of("avg", "bit_length", "char_length", "character_length",
            "count", "exists", "lower", "max", "min", "octet_length", "size", "sum", "trim", "upper");

    private boolean peekCall() {
        return isCall(pos);
    }

    private boolean isCall(int index) {
        Token name = tokens.get(index);
        return name.type() == TType.IDENT && !isStar(name) && tokens.get(index + 1).type() == TType.LPAREN
                && (!isKeyword(name) || KEYWORD_FUNCTIONS.contains(name.value().toLowerCase(Locale.ROOT)));
    }

    private static final Map<String, Integer> CONDITION_FUNCTION_OPERANDS = Map.of("attribute_exists", 1,
            "attribute_not_exists", 1, "size", 1, "attribute_type", 2, "begins_with", 2, "contains", 2);

    private static final Set<String> UPDATE_FUNCTIONS = Set.of("list_append", "if_not_exists");

    private static final int UPDATE_FUNCTION_OPERANDS = 2;

    static final Set<String> TYPES_WITHOUT_SIZE = Set.of("N", "BOOL", "NULL");

    private static final Set<String> BEGINS_WITH_TYPES = Set.of("S", "B");

    private static final Set<String> LIST_TYPE = Set.of("L");

    // How DynamoDB writes the type of a sum. The order of the names changes from call to call.
    private static final String SUM_TYPE = "{DECIMAL,FLOAT,INT,N,HD,DOUBLE}";

    private static final Set<String> NUMBER_TYPE = Set.of("N", SUM_TYPE);

    private static final int MAX_SET_OPERATORS = 300;

    // Stands in for a term of a statement DynamoDB refuses, so the statement can be read to its end.
    private static final Path PATH_STAND_IN = new Path(List.of(new Seg.Name("call")));

    // A path has no type, nor does if_not_exists until the item is read. Only the update functions have an operand.
    private record Argument(Token start, Operand operand, String type) {
        Path path() {
            return operand instanceof Operand.Attribute attribute ? attribute.path() : null;
        }

        PVal value() {
            return operand instanceof Operand.Value value ? value.val() : null;
        }
    }

    private Cond parseCallCondition() {
        Token name = advance();
        String function = name.value().toLowerCase(Locale.ROOT);
        List<Argument> operands = parseCall(name, false);
        if (peek().type() == TType.IS) {
            return parsePredicate(PATH_STAND_IN, name);
        }
        boolean refused = errorPending();
        if ("size".equals(function)) {
            return parseSizeComparison(refused ? PATH_STAND_IN : conditionPath(operands.getFirst()));
        }
        if (refused) {
            if (COMPARISONS.contains(peek().type())) {
                advance();
                requireRightHandSide();
                parseCallArgument(false);
            }
            return new Cond.Missing(PATH_STAND_IN, false);
        }
        Path path = conditionPath(operands.getFirst());
        return switch (function) {
            case "attribute_exists" -> new Cond.Missing(path, true);
            case "attribute_not_exists" -> new Cond.Missing(path, false);
            case "begins_with" -> new Cond.BeginsWith(path, conditionOperand(operands.getLast()));
            case "contains" -> new Cond.Contains(path, conditionOperand(operands.getLast()));
            default -> new Cond.AttributeType(path, conditionValue(operands.getLast()));
        };
    }

    // DynamoDB also takes a literal here, which Floci cannot evaluate.
    private Path conditionPath(Argument operand) {
        if (operand.path() == null) {
            deferExpression("Expected identifier, got: '" + operand.start().value() + "'");
        }
        return operand.path();
    }

    private PVal conditionOperand(Argument operand) {
        return operand.path() != null ? new PVal.Attribute(operand.path()) : conditionValue(operand);
    }

    // DynamoDB also takes a call here, which Floci cannot evaluate.
    private PVal conditionValue(Argument operand) {
        if (operand.value() == null) {
            deferExpression("Expected value literal or ?, got: " + operand.start().value());
        }
        return operand.value();
    }

    private Cond parseSizeComparison(Path path) {
        if (!COMPARISONS.contains(peek().type())) {
            deferExpression("Expected comparison operator, got: " + peek().value());
            return new Cond.Missing(path, false);
        }
        String op = parseOp();
        requireRightHandSide();
        PVal val = parseConditionOperand();
        if (!"=".equals(op) && !"<>".equals(op)) {
            requireOrdered(op, val);
        }
        return new Cond.SizeCmp(path, op, val);
    }

    private List<Argument> parseCall(Token name, boolean update) {
        String function = name.value().toLowerCase(Locale.ROOT);
        String errorBeforeCall = deferredError;
        List<Argument> arguments = parseCallArguments(name, update);
        String shapeError = callShapeError(name, addPathSteps(new ArrayList<>()));
        if (shapeError != null) {
            deferredError = errorBeforeCall;
            defer(shapeError);
        } else if (isFunctionOf(!update, function)) {
            defer("The function is not allowed in " + (update ? "an update" : "a condition")
                    + " expression; function: " + function);
        } else if (!isFunctionOf(update, function)) {
            defer("Unrecognized function: " + function + " at " + position(name));
        } else {
            checkOperands(function, arguments);
            setOperators += update ? 1 : 0;
        }
        return arguments;
    }

    private void checkOperands(String function, List<Argument> operands) {
        if (operands.size() != CONDITION_FUNCTION_OPERANDS.getOrDefault(function, UPDATE_FUNCTION_OPERANDS)) {
            deferExpression(incorrectOperandCount(function, operands.size()));
            return;
        }
        Argument first = operands.getFirst();
        Argument last = operands.getLast();
        switch (function) {
            case "attribute_exists", "attribute_not_exists" -> {
                if (first.path() == null) {
                    deferExpression(documentPathRequired(function));
                }
            }
            case "size" -> {
                if (first.type() != null && TYPES_WITHOUT_SIZE.contains(first.type())) {
                    deferExpression(incorrectOperandType(function, first.type()));
                }
            }
            case "list_append" -> operands.forEach(operand -> requireOperandType(function, LIST_TYPE, operand));
            case "if_not_exists" -> {
                if (first.path() == null) {
                    deferExpression(documentPathRequired(function));
                }
                requireDistinct(function, first.path(), last.path());
            }
            default -> {
                requireDistinct(function, first.path(), last.path());
                if ("begins_with".equals(function)) {
                    operands.forEach(operand -> requireOperandType(function, BEGINS_WITH_TYPES, operand));
                } else if ("attribute_type".equals(function)) {
                    requireAttributeTypeName(last);
                }
            }
        }
    }

    private void requireOperandType(String function, Set<String> types, Argument operand) {
        if (operand.type() != null && !types.contains(operand.type())) {
            deferExpression(incorrectOperandType(function, operand.type()));
        }
    }

    // DynamoDB reports these before it looks at the arguments.
    private String callShapeError(Token name, boolean pathSteps) {
        String function = name.value().toLowerCase(Locale.ROOT);
        if (pathSteps) {
            return "Unexpected path component at " + position(name);
        }
        if (peek().type() == TType.IS) {
            return "The left hand side argument to IS must be a Variable Reference, Literal, or Path";
        }
        return AGGREGATE_FUNCTIONS.contains(function)
                ? "Unsupported token in expression: " + function + " at " + position(name) : null;
    }

    private static boolean isFunctionOf(boolean update, String function) {
        return update
                ? UPDATE_FUNCTIONS.contains(function)
                : CONDITION_FUNCTION_OPERANDS.containsKey(function);
    }

    private List<Argument> parseCallArguments(Token name, boolean update) {
        String function = name.value().toLowerCase(Locale.ROOT);
        boolean aggregate = AGGREGATE_FUNCTIONS.contains(function);
        List<Argument> arguments = new ArrayList<>();
        consume(TType.LPAREN);
        termDepth++;
        if (isStar(peek())) {
            if (!"count".equals(function)) {
                throw validationEx(NOT_WELL_FORMED + (aggregate ? function : name.value()) + "(*) is not allowed");
            }
            advance();
        } else if (peek().type() != TType.RPAREN) {
            if (aggregate && (isWord(peek(), "DISTINCT") || peek().type() == TType.ALL)) {
                advance();
            }
            arguments.add(parseCallArgument(update));
            while (peek().type() == TType.COMMA) {
                advance();
                arguments.add(parseCallArgument(update));
            }
        } else if (aggregate) {
            throw validationEx(NOT_WELL_FORMED + "Aggregate functions are always unary");
        }
        if (peek().type() != TType.RPAREN) {
            throw validationEx(NOT_WELL_FORMED + "Expected RIGHT_PAREN");
        }
        advance();
        termDepth--;
        return arguments;
    }

    private Argument parseCallArgument(boolean update) {
        return update ? parseSetValue(OR_LEVEL) : parseTerm(false);
    }

    private Argument parseTerm(boolean update) {
        Token start = peek();
        if (peekCall()) {
            List<Argument> arguments = parseCall(advance(), update);
            return switch (start.value().toLowerCase(Locale.ROOT)) {
                case "size" -> new Argument(start, null, "N");
                case "list_append" -> new Argument(start, listAppend(arguments), "L");
                case "if_not_exists" -> new Argument(start, ifNotExists(arguments), null);
                default -> new Argument(start, null, "BOOL");
            };
        }
        if (start.type() == TType.IDENT) {
            Path path = update ? parsePath() : parseConditionPath();
            return new Argument(start, new Operand.Attribute(path), null);
        }
        PVal value = parseValue();
        return new Argument(start, new Operand.Value(value), typeCode(value));
    }

    private static final Map<String, PartiQLType> TYPE_NAMES = Map.ofEntries(
            Map.entry("MISSING", PartiQLType.MISSING), Map.entry("NULL", PartiQLType.NULL),
            Map.entry("BOOL", PartiQLType.BOOLEAN), Map.entry("BOOLEAN", PartiQLType.BOOLEAN),
            Map.entry("SMALLINT", PartiQLType.SMALLINT), Map.entry("INT2", PartiQLType.SMALLINT),
            Map.entry("INTEGER2", PartiQLType.SMALLINT), Map.entry("INT", PartiQLType.INTEGER),
            Map.entry("INTEGER", PartiQLType.INTEGER), Map.entry("INT4", PartiQLType.INTEGER4),
            Map.entry("INTEGER4", PartiQLType.INTEGER4), Map.entry("INT8", PartiQLType.INTEGER8),
            Map.entry("INTEGER8", PartiQLType.INTEGER8), Map.entry("BIGINT", PartiQLType.INTEGER8),
            Map.entry("FLOAT", PartiQLType.FLOAT), Map.entry("REAL", PartiQLType.REAL),
            Map.entry("DECIMAL", PartiQLType.DECIMAL), Map.entry("DEC", PartiQLType.DECIMAL),
            Map.entry("NUMERIC", PartiQLType.NUMERIC), Map.entry("CHAR", PartiQLType.CHARACTER),
            Map.entry("CHARACTER", PartiQLType.CHARACTER), Map.entry("VARCHAR", PartiQLType.CHARACTER_VARYING),
            Map.entry("STRING", PartiQLType.STRING), Map.entry("SYMBOL", PartiQLType.SYMBOL),
            Map.entry("CLOB", PartiQLType.CLOB), Map.entry("BLOB", PartiQLType.BLOB),
            Map.entry("STRUCT", PartiQLType.STRUCT), Map.entry("TUPLE", PartiQLType.TUPLE),
            Map.entry("LIST", PartiQLType.LIST), Map.entry("SEXP", PartiQLType.SEXP),
            Map.entry("BAG", PartiQLType.BAG), Map.entry("DATE", PartiQLType.DATE),
            Map.entry("TIME", PartiQLType.TIME), Map.entry("TIMESTAMP", PartiQLType.TIMESTAMP),
            Map.entry("ANY", PartiQLType.ANY));

    private PartiQLType parseTypeName(boolean negated) {
        Token name = advance();
        PartiQLType type = TYPE_NAMES.get(name.value().toUpperCase(Locale.ROOT));
        if (type == null && isWord(name, "DOUBLE") && isWord(peek(), "PRECISION")) {
            advance();
            type = PartiQLType.DOUBLE_PRECISION;
        } else if (type == null || !isBareWord(name)) {
            throw validationEx(NOT_WELL_FORMED + "Expected type name");
        }
        if (type == PartiQLType.CHARACTER && isWord(peek(), "VARYING")) {
            advance();
            type = PartiQLType.CHARACTER_VARYING;
        }
        List<Token> parameters = parseTypeParameters();
        if (parameters.size() > type.maxArity) {
            throw validationEx(NOT_WELL_FORMED + (negated ? "is_not" : "is") + " type argument "
                    + type.name().toLowerCase(Locale.ROOT) + " must have arity of 0.." + type.maxArity);
        }
        parameters.forEach(DynamoDbPartiQLParser::requireTypeParameter);
        if (type == PartiQLType.TIME && Stream.of("WITH", "TIME", "ZONE").anyMatch(word -> isWord(peek(), word))) {
            expectWord("WITH");
            expectWord("TIME");
            expectWord("ZONE");
            type = PartiQLType.TIME_WITH_TIME_ZONE;
        }
        return type;
    }

    private List<Token> parseTypeParameters() {
        List<Token> parameters = new ArrayList<>();
        if (peek().type() != TType.LPAREN) {
            return parameters;
        }
        advance();
        parameters.add(parseTypeParameter());
        while (peek().type() == TType.COMMA) {
            advance();
            parameters.add(parseTypeParameter());
        }
        if (advance().type() != TType.RPAREN) {
            throw validationEx(NOT_WELL_FORMED + "Expected RIGHT_PAREN");
        }
        return parameters;
    }

    private Token parseTypeParameter() {
        Token sign = peek().type() == TType.PLUS || peek().type() == TType.MINUS ? advance() : null;
        Token term = advance();
        if (term.type() == TType.RPAREN || term.type() == TType.COMMA || term.type() == TType.EOF) {
            throw validationEx(NOT_WELL_FORMED + "Unexpected term");
        }
        return sign == null || sign.type() == TType.PLUS ? term : sign;
    }

    // A literal too large for a long is not read as an integer.
    private static void requireTypeParameter(Token parameter) {
        boolean integer = parameter.type() == TType.NUMBER
                && parameter.value().chars().allMatch(c -> '0' <= c && c <= '9');
        int bits = integer ? new BigInteger(parameter.value()).bitLength() : Long.SIZE;
        if (bits >= Long.SIZE) {
            throw validationEx(NOT_WELL_FORMED + "Type parameter must be an unsigned integer literal");
        }
        if (bits >= Integer.SIZE) {
            throw validationEx(NOT_WELL_FORMED + "Type parameter exceeded maximum value");
        }
    }

    private void expectWord(String word) {
        if (!isWord(advance(), word)) {
            throw validationEx(NOT_WELL_FORMED + "Expected " + word + " keyword");
        }
    }

    private boolean isWord(Token token, String word) {
        return word.equalsIgnoreCase(token.value()) && isBareWord(token);
    }

    private boolean isBareWord(Token token) {
        return switch (token.type()) {
            case NULL, MISSING -> true;
            case IDENT -> statement.charAt(token.start()) != '"';
            default -> false;
        };
    }

    private boolean isStar(Token token) {
        return token.type() == TType.IDENT && "*".equals(token.value()) && statement.charAt(token.start()) == '*';
    }

    private void requireTermStart() {
        String unexpected = unexpectedTermStart();
        if (unexpected != null) {
            throw validationEx(NOT_WELL_FORMED + unexpected);
        }
    }

    private static final Set<TType> UNARY_OPERATORS = EnumSet.of(TType.PLUS, TType.MINUS, TType.NOT);

    private static final Set<String> TERM_WORDS = Set.of("as", "at", "first", "for", "last");

    private static final Set<String> OPERATOR_WORDS = Set.of("like", "union", "intersect", "except");

    private static final Set<String> CAST_WORDS = Set.of("cast", "can_cast", "can_lossless_cast", "coalesce", "nullif");

    private static final Set<String> CALL_WORDS = Set.of("date_add", "date_diff", "extract", "substring", "trim");

    private static final Set<String> CALL_ONLY_WORDS = Set.of("list", "bag", "sexp", "values");

    private static final Set<TType> TIME_KEYWORD_TYPES = EnumSet.of(TType.SELECT, TType.FROM, TType.WHERE,
            TType.INSERT, TType.INTO, TType.VALUE, TType.UPDATE, TType.SET, TType.REMOVE, TType.DELETE,
            TType.RETURNING, TType.ALL, TType.MODIFIED, TType.OLD, TType.NEW, TType.ORDER);

    private String unexpectedTermStart() {
        return unexpectedTermStart(pos);
    }

    // SELECT and UPDATE are left out. DynamoDB reads one as the start of a nested statement.
    private String unexpectedTermStart(int index) {
        int next = index;
        while (UNARY_OPERATORS.contains(tokens.get(next).type())) {
            next++;
        }
        Token t = tokens.get(next);
        return switch (t.type()) {
            case EOF, SEMICOLON, RPAREN, RBRACKET, RBRACE, RBAG, COMMA, COLON, DOT, BY, ASC, DESC -> "Unexpected term";
            case WHERE, ORDER, VALUE, INTO, RETURNING, ALL, MODIFIED, OLD, NEW -> "Unexpected keyword";
            case EQ, NE, LT, LE, GT, GE, AND, OR, IS, IN, BETWEEN -> "Unexpected operator";
            case FROM -> unexpectedTermStart(next + 1);
            case SET, REMOVE -> isAliasName(tokens.get(next + 1)) ? null : "Expected identifier for simple path";
            case INSERT -> tokens.get(next + 1).type() == TType.INTO ? null : "Unexpected keyword";
            case DELETE -> tokens.get(next + 1).type() == TType.FROM ? null : "Expected FROM after DELETE";
            case IDENT -> unexpectedWordStart(next);
            default -> null;
        };
    }

    private String unexpectedWordStart(int index) {
        Token t = tokens.get(index);
        if (isStar(t)) {
            return "Unexpected term";
        }
        if (!isKeyword(t)) {
            return null;
        }
        String word = t.value().toLowerCase(Locale.ROOT);
        boolean call = tokens.get(index + 1).type() == TType.LPAREN;
        if (TERM_WORDS.contains(word)) {
            return "Unexpected term";
        }
        if (OPERATOR_WORDS.contains(word)) {
            return "Unexpected operator";
        }
        return switch (word) {
            case "date" -> missingDateTimeString(index + 1, "date string followed by the keyword DATE");
            case "time" -> unexpectedTime(index + 1);
            case "case" -> unexpectedTermStart(isWord(tokens.get(index + 1), "when") ? index + 2 : index + 1);
            case "pivot" -> unexpectedTermStart(index + 1);
            case "create", "drop" -> unexpectedDefinition(index);
            case "exec" -> null;
            default -> call && isCallable(word) ? null : refusedWord(word);
        };
    }

    private static boolean isCallable(String word) {
        return CAST_WORDS.contains(word) || CALL_WORDS.contains(word) || CALL_ONLY_WORDS.contains(word)
                || KEYWORD_FUNCTIONS.contains(word);
    }

    private static String refusedWord(String word) {
        if (CAST_WORDS.contains(word)) {
            return "Missing left parenthesis after " + word;
        }
        if (CALL_WORDS.contains(word)) {
            return "Expected LEFT_PAREN";
        }
        return "values".equals(word) ? "Expected LEFT_PAREN for row value constructor" : "Unexpected keyword";
    }

    private String unexpectedTime(int index) {
        int next = index;
        if (tokens.get(next).type() == TType.LPAREN) {
            if (tokens.get(next + 1).type() != TType.NUMBER || tokens.get(next + 2).type() != TType.RPAREN) {
                return null;
            }
            next += 3;
        }
        if (readsAsTimeKeyword(tokens.get(next))) {
            if (!isWord(tokens.get(next), "with")) {
                return "Expected WITH keyword";
            }
            if (!isWord(tokens.get(next + 1), "time")) {
                return "Expected TIME keyword";
            }
            if (!isWord(tokens.get(next + 2), "zone")) {
                return "Expected ZONE keyword";
            }
            next += 3;
        }
        return missingDateTimeString(next, "time string followed by the keyword TIME OR TIME WITH TIME ZONE");
    }

    private boolean readsAsTimeKeyword(Token token) {
        if (TIME_KEYWORD_TYPES.contains(token.type())) {
            return true;
        }
        String word = token.value().toLowerCase(Locale.ROOT);
        return token.type() == TType.IDENT && isKeyword(token) && !TERM_WORDS.contains(word)
                && !OPERATOR_WORDS.contains(word);
    }

    private String missingDateTimeString(int index, String expected) {
        Token token = tokens.get(index);
        if (token.type() == TType.STRING) {
            return null;
        }
        String found = switch (token.type()) {
            case NUMBER -> isDecimalLiteral(token.value()) ? "DECIMAL" : "INT";
            case QUESTION -> "INT";
            case BOOL -> "BOOL";
            case NULL, MISSING -> "NULL";
            default -> "SYMBOL";
        };
        return "Expected " + expected + ", found " + found;
    }

    private String unexpectedDefinition(int index) {
        String keyword = tokens.get(index).value().toUpperCase(Locale.ROOT);
        Token kind = tokens.get(index + 1);
        if (isWord(kind, "index") && "CREATE".equals(keyword)) {
            return isWord(tokens.get(index + 2), "on") ? null : "Expected ON";
        }
        if (isWord(kind, "table") || isWord(kind, "index")) {
            if (!isAliasName(tokens.get(index + 2))) {
                return "Expected identifier!";
            }
            boolean dropIndex = "DROP".equals(keyword) && isWord(kind, "index");
            return dropIndex && !isWord(tokens.get(index + 3), "on") ? "Expected ON" : null;
        }
        return "Unexpected token following " + keyword;
    }

    private void requireRightHandSide() {
        if (peek().type() == TType.EOF) {
            throw validationEx(NOT_WELL_FORMED + "Missing right-hand side expression of infix operator");
        }
    }

    private void requireSimplePathStart() {
        if (!isAliasName(peek())) {
            throw validationEx(NOT_WELL_FORMED + "Expected identifier for simple path");
        }
    }

    private static final Set<String> SET_TYPES = Set.of("SS", "NS", "BS");

    static final List<String> ATTRIBUTE_TYPE_NAMES =
            List.of("N", "BS", "L", "B", "NULL", "M", "S", "SS", "NS", "BOOL");

    private void requireAttributeTypeName(Argument operand) {
        if (operand.type() == null) {
            return;
        }
        if (!(operand.value() instanceof PVal.Str name)) {
            deferExpression(incorrectOperandType("attribute_type", operand.type()));
        } else if (!ATTRIBUTE_TYPE_NAMES.contains(name.v())) {
            deferExpression(invalidAttributeTypeName(name.v()));
        }
    }

    private String parseOp() {
        Token t = advance();
        return switch (t.type()) {
            case EQ -> "=";   case NE -> "<>";
            case LT -> "<";   case LE -> "<=";
            case GT -> ">";   case GE -> ">=";
            default -> throw validationEx("Expected comparison operator, got: " + t.value());
        };
    }

    private SetClause parseAssign() {
        Path path = parseSimplePath();
        consume(TType.EQ);
        if (peekSetMutation()) {
            return parseSetMutation(path);
        }
        return new Assign(path, parseSetValue(OR_LEVEL).operand());
    }

    private static final int OR_LEVEL = 1;
    private static final int AND_LEVEL = 2;
    private static final int NOT_LEVEL = 3;
    private static final int COMPARISON_LEVEL = 4;
    private static final int SUM_LEVEL = 5;
    private static final int PRODUCT_LEVEL = 6;
    private static final int IS_LEVEL = 7;

    /** How tightly an infix operator binds, or 0 for any other token. */
    private int operatorLevel(Token token) {
        return switch (token.type()) {
            case OR -> OR_LEVEL;
            case AND -> AND_LEVEL;
            case EQ, NE, LT, LE, GT, GE, IN, BETWEEN, NOT -> COMPARISON_LEVEL;
            case PLUS, MINUS -> SUM_LEVEL;
            case IS -> IS_LEVEL;
            default -> {
                if (isStar(token)) {
                    yield PRODUCT_LEVEL;
                }
                yield isWord(token, "LIKE") ? COMPARISON_LEVEL : 0;
            }
        };
    }

    /** Reads the value of a SET, in which DynamoDB runs only {@code +}, {@code -} and {@code =}. */
    private Argument parseSetValue(int lowestLevel) {
        String errorBefore = deferredError;
        requireTermStart();
        Argument value = switch (peek().type()) {
            case NOT -> {
                Token not = advance();
                parseSetValue(NOT_LEVEL);
                yield refusedOperator(not, errorBefore, unsupportedOperator("not"));
            }
            case PLUS, MINUS -> parseSigned();
            default -> parseSetTerm();
        };
        for (int level = operatorLevel(peek()); lowestLevel <= level && level > 0; level = operatorLevel(peek())) {
            value = parseOperation(value, level, errorBefore);
        }
        return value;
    }

    private Argument parseOperation(Argument left, int level, String errorBefore) {
        Token operator = advance();
        requireRightHandSide();
        return switch (operator.type()) {
            case PLUS, MINUS, EQ -> {
                String symbol = operator.value();
                Argument right = parseSetValue(level + 1);
                boolean equality = operator.type() == TType.EQ;
                if (equality) {
                    requireDistinct(symbol, left.path(), right.path());
                } else {
                    requireOperandType(symbol, NUMBER_TYPE, left);
                    requireOperandType(symbol, NUMBER_TYPE, right);
                }
                setOperators++;
                yield new Argument(operator, new Operand.Binary(left.operand(), symbol, right.operand()),
                        equality ? "BOOL" : SUM_TYPE);
            }
            case IS -> {
                boolean negated = peek().type() == TType.NOT;
                if (negated) {
                    advance();
                }
                parseTypeName(negated);
                yield refusedOperator(operator, errorBefore, negated ? unsupportedOperator("not")
                        : "IS operator is not supported in update expressions");
            }
            default -> {
                String name = operator.type() == TType.NE ? "<>" : operator.value().toLowerCase(Locale.ROOT);
                readRightHandSide(operator.type() == TType.NOT ? advance() : operator, level);
                yield refusedOperator(operator, errorBefore, unsupportedOperator(name));
            }
        };
    }

    private void readRightHandSide(Token operator, int level) {
        if (operator.type() == TType.IN && peek().type() == TType.LPAREN) {
            parseCallArguments(operator, true);
            return;
        }
        parseSetValue(level + 1);
        if (operator.type() == TType.BETWEEN) {
            consume(TType.AND);
            parseSetValue(level + 1);
        }
    }

    private static String unsupportedOperator(String operator) {
        return "Unsupported operator in Update Expression. Operator: " + operator;
    }

    // DynamoDB names the outermost operator it refuses, ahead of any fault in its operands.
    private Argument refusedOperator(Token operator, String errorBefore, String message) {
        deferredError = errorBefore;
        defer(message);
        return new Argument(operator, null, null);
    }

    private Argument parseSigned() {
        int next = pos;
        while (tokens.get(next).type() == TType.PLUS || tokens.get(next).type() == TType.MINUS) {
            next++;
        }
        if (tokens.get(next).type() == TType.NUMBER) {
            return parseTerm(true);
        }
        Token sign = advance();
        boolean signed = peek().type() == TType.PLUS || peek().type() == TType.MINUS;
        Argument operand = signed ? parseSigned() : parseSetTerm();
        if (operand.value() instanceof PVal.Num number && operand.start().type() != TType.QUESTION) {
            PVal.Num value = sign.type() == TType.PLUS ? number : negated(number);
            return new Argument(sign, new Operand.Value(value), "N");
        }
        deferExpression(incorrectOperandCount(sign.value(), 1));
        return new Argument(sign, null, null);
    }

    private Argument parseSetTerm() {
        if (peek().type() != TType.LPAREN || peekNestedStatement()) {
            return parseTerm(true);
        }
        String errorBefore = deferredError;
        advance();
        termDepth++;
        Argument inner = parseSetValue(OR_LEVEL);
        if (peek().type() != TType.RPAREN) {
            throw validationEx(NOT_WELL_FORMED + "Expected RIGHT_PAREN");
        }
        advance();
        termDepth--;
        List<Seg> segments = new ArrayList<>(inner.path() == null ? List.of() : inner.path().segments());
        if (!addPathSteps(segments)) {
            return inner;
        }
        if (inner.path() == null) {
            deferredError = errorBefore;
            defer("Unexpected path component at " + position(inner.start()));
            return new Argument(inner.start(), null, null);
        }
        return new Argument(inner.start(), new Operand.Attribute(new Path(List.copyOf(segments))), null);
    }

    /** Whether the whole value is a set_add or set_delete call, alone or in parentheses. */
    private boolean peekSetMutation() {
        int call = pos;
        while (tokens.get(call).type() == TType.LPAREN) {
            call++;
        }
        String name = tokens.get(call).value();
        if (!isCall(call) || !"set_add".equalsIgnoreCase(name) && !"set_delete".equalsIgnoreCase(name)) {
            return false;
        }
        int next = call + 1;
        int open = call - pos;
        do {
            switch (tokens.get(next).type()) {
                case LPAREN -> open++;
                case RPAREN -> open--;
                case EOF -> {
                    return true;
                }
                default -> { }
            }
            next++;
        } while (open > 0);
        return operatorLevel(tokens.get(next)) == 0;
    }

    private SetClause parseSetMutation(Path target) {
        int parentheses = 0;
        while (peek().type() == TType.LPAREN) {
            advance();
            parentheses++;
        }
        SetClause mutation = parseSetMutationCall(target);
        for (int i = 0; i < parentheses; i++) {
            consume(TType.RPAREN);
        }
        return mutation;
    }

    private SetClause parseSetMutationCall(Path target) {
        Token function = advance();
        String name = function.value().toUpperCase(Locale.ROOT);
        String errorBeforeCall = deferredError;
        List<Argument> arguments = parseCallArguments(function, true);
        String shapeError = callShapeError(function, addPathSteps(new ArrayList<>()));
        if (shapeError == null && arguments.size() != 2) {
            shapeError = name + " must have exactly two arguments at " + position(function);
        }
        if (shapeError != null) {
            deferredError = errorBeforeCall;
            defer(shapeError);
            return new SetAdd(target, null);
        }
        Argument first = arguments.getFirst();
        Argument second = arguments.getLast();
        if (!target.equals(first.path())) {
            defer("The first argument to " + name + " must equal the assignment value at " + position(function));
        } else if (second.type() == null || !SET_TYPES.contains(second.type())) {
            defer("The second argument to " + name + " must be a value with type SET at " + position(first.start()));
        }
        return "set_add".equalsIgnoreCase(function.value())
                ? new SetAdd(target, second.value()) : new SetDelete(target, second.value());
    }

    private String position(Token token) {
        if (token.type() == TType.STRING) {
            long quotes = token.value().chars().filter(c -> c == '\'').count();
            return position(token.start(), token.value().length() + 2 + (int) quotes);
        }
        boolean quoted = statement.charAt(token.start()) == '"';
        return position(token.start(), token.value().length() + (quoted ? 2 : 0));
    }

    private String position(int start, int length) {
        if (lineIndex == null) {
            lineIndex = new LineIndex(statement);
        }
        return lineIndex.position(start, length);
    }

    /**
     * The line breaks of a statement, found in one pass over it, so that naming a position takes a binary search
     * instead of a scan from the start of the statement for every one named.
     */
    static final class LineIndex {
        private final int[] lineBreaks;

        LineIndex(String text) {
            lineBreaks = IntStream.range(0, text.length()).filter(i -> text.charAt(i) == '\n').toArray();
        }

        /** {@code line:column:length} for a term at {@code start}, counting from 1. */
        String position(int start, int length) {
            int found = Arrays.binarySearch(lineBreaks, start);
            int breaksBefore = found >= 0 ? found : -found - 1;
            int lineStart = breaksBefore == 0 ? 0 : lineBreaks[breaksBefore - 1] + 1;
            return (breaksBefore + 1) + ":" + (start - lineStart + 1) + ":" + length;
        }
    }

    private static Operand listAppend(List<Argument> arguments) {
        return arguments.size() == UPDATE_FUNCTION_OPERANDS
                ? new Operand.ListAppend(arguments.getFirst().operand(), arguments.getLast().operand()) : null;
    }

    private static Operand ifNotExists(List<Argument> arguments) {
        return arguments.size() == UPDATE_FUNCTION_OPERANDS
                ? new Operand.IfNotExists(arguments.getFirst().path(), arguments.getLast().operand()) : null;
    }

    private Path parseSimplePath() {
        requireSimplePathStart();
        return parsePath();
    }

    private Path parsePath() {
        requireTermStart();
        List<Seg> segments = new ArrayList<>();
        segments.add(new Seg.Name(expectIdent()));
        addPathSteps(segments);
        return new Path(List.copyOf(segments));
    }

    private boolean addPathSteps(List<Seg> segments) {
        int start = segments.size();
        while (true) {
            switch (peek().type()) {
                case DOT -> {
                    advance();
                    segments.add(new Seg.Name(expectDotComponent()));
                }
                case LBRACKET -> {
                    advance();
                    segments.add(new Seg.Index(expectListIndex()));
                    consume(TType.RBRACKET);
                }
                default -> {
                    return start < segments.size();
                }
            }
        }
    }

    private long expectListIndex() {
        Token t = advance();
        if (t.type() == TType.NUMBER) {
            try {
                long index = Long.parseLong(t.value());
                if (index < 0 || index > Integer.MAX_VALUE) {
                    int sign = index < 0 ? 1 : 0;
                    defer("List index is not within the allowable range; index: [" + t.value() + "] at "
                            + position(t.start() + sign, t.value().length() - sign));
                }
                return index;
            } catch (NumberFormatException expected) {
                // Falls through to the shared rejection below.
            }
        }
        throw validationEx("Expected a list index, got: '" + t.value() + "'");
    }

    private PVal parseValue() {
        return parseValue(null);
    }

    // Reads a literal with a stack of its open collections instead of recursion, so a deep literal
    // cannot exhaust the Java stack.
    private PVal parseValue(String literalPath) {
        Deque<OpenCollection> open = new ArrayDeque<>();
        String path = literalPath;
        while (true) {
            if (open.size() == DynamoDbAttributeValueValidator.MAX_NESTING_LEVELS) {
                defer(DynamoDbAttributeValueValidator.NESTING_EXCEEDED + " under " + path);
            }
            requireTermStart();
            boolean nestedStatement = peekNestedStatement();
            Token t = nestedStatement ? peek() : advance();
            String nested = path == null ? "root" : path;
            OpenCollection parent = open.peek();
            PVal value = nestedStatement ? parseNestedValue(parent, path) : switch (t.type()) {
                case STRING   -> new PVal.Str(t.value());
                case NUMBER   -> checkedNumber(new PVal.Num(t.value()), nested);
                case BOOL     -> new PVal.Bool(Boolean.parseBoolean(t.value()));
                case NULL     -> new PVal.Null();
                case QUESTION -> {
                    if (path != null) {
                        defer(refusedMember("Parameter", parent, path) + " at " + position(t));
                    }
                    yield resolveParam();
                }
                case LBRACKET, LBRACE, LBAG -> {
                    open.push(new OpenCollection(t, nested));
                    termDepth++;
                    yield null;
                }
                case PLUS, MINUS -> checkedNumber(parseSignedNumber(t), nested);
                default -> parseCallValue(t, parent, path);
            };
            if (parent != null && parent.close == TType.RBAG) {
                checkBagMember(parent, value, t);
            }
            while (true) {
                OpenCollection top = open.peek();
                if (top == null) {
                    return value;
                }
                if (value != null) {
                    if (top.close == TType.RBRACE) {
                        checkDuplicateKey(top.fields, top.key, top.path, top.open);
                    }
                    top.add(value);
                    if (peek().type() == TType.COMMA) {
                        advance();
                    }
                }
                if (peek().type() == top.close) {
                    advance();
                    open.pop();
                    termDepth--;
                    value = closed(top);
                    continue;
                }
                path = nextPath(top, open.size());
                break;
            }
        }
    }

    private PVal parseCallValue(Token name, OpenCollection parent, String path) {
        String expectedValue = "Expected value literal or ?, got: " + name.value();
        if (name.type() == TType.MISSING && parent != null) {
            defer(refusedMember("Missing", parent, path) + " at " + position(name));
            return new PVal.Null();
        }
        if (name.type() != TType.IDENT) {
            throw validationEx(expectedValue);
        }
        if (!isCall(pos - 1)) {
            boolean steps = addPathSteps(new ArrayList<>());
            if (parent != null && isAliasName(name)) {
                defer(refusedMember(steps ? "Path" : "Id", parent, path) + " at " + position(name));
            }
            deferExpression(expectedValue);
            return new PVal.Null();
        }
        if (parent != null) {
            defer(refusedMember("Call", parent, path) + " at " + position(name));
        }
        parseCall(name, false);
        deferExpression(expectedValue);
        return new PVal.Null();
    }

    private static final Set<TType> STATEMENT_STARTS = EnumSet.of(TType.SELECT, TType.INSERT, TType.UPDATE,
            TType.DELETE);

    private boolean peekNestedStatement() {
        int next = pos;
        while (tokens.get(next).type() == TType.LPAREN) {
            next++;
        }
        return STATEMENT_STARTS.contains(tokens.get(next).type());
    }

    // Reads a statement in a term, with the parentheses around it, and returns its keyword. DynamoDB checks
    // only the syntax inside it, and refuses a nested INSERT, UPDATE or DELETE before any term check.
    private Token parseNestedStatement() {
        int parentheses = 0;
        while (peek().type() == TType.LPAREN) {
            advance();
            parentheses++;
        }
        Token keyword = peek();
        if (keyword.type() != TType.SELECT) {
            nestedStatements.add(new NestedStatement(keyword, termDepth == 1));
        }
        String fromClause = fromClauseError;
        String deferred = deferredError;
        String expression = expressionError;
        termDepth++;
        switch (keyword.type()) {
            case SELECT -> parseSelect(false);
            case INSERT -> parseInsert();
            case UPDATE -> parseUpdate();
            default -> parseDelete();
        }
        termDepth--;
        fromClauseError = fromClause;
        deferredError = deferred;
        expressionError = expression;
        for (int i = 0; i < parentheses; i++) {
            if (peek().type() != TType.RPAREN) {
                throw validationEx(NOT_WELL_FORMED + "Expected RIGHT_PAREN");
            }
            advance();
        }
        return keyword;
    }

    private void parseNestedTerm() {
        Token keyword = parseNestedStatement();
        String shapeError = callShapeError(keyword, addPathSteps(new ArrayList<>()));
        defer(shapeError != null ? shapeError : "Unsupported token in expression: SELECT at " + position(keyword));
    }

    private PVal parseNestedValue(OpenCollection parent, String path) {
        if (parent == null) {
            parseNestedTerm();
        } else {
            Token keyword = parseNestedStatement();
            defer(refusedMember("Select", parent, path) + " at " + position(keyword));
        }
        return new PVal.Null();
    }

    private static String unsupportedType(String type, String path) {
        return "Unsupported data type: " + type + " under key " + path;
    }

    private static String refusedMember(String type, OpenCollection parent, String path) {
        boolean firstInBag = parent.close == TType.RBAG && parent.items.isEmpty();
        return firstInBag ? BAG_MEMBER_TYPES : unsupportedType(type, path);
    }

    private static final class OpenCollection {
        private final Token open;
        private final TType close;
        private final String path;
        private final List<PVal> items = new ArrayList<>();
        private final Map<String, PVal> fields = new LinkedHashMap<>();
        private String key;
        private String memberType;
        private boolean invalid;

        OpenCollection(Token open, String path) {
            this.open = open;
            this.close = switch (open.type()) {
                case LBRACKET -> TType.RBRACKET;
                case LBRACE -> TType.RBRACE;
                default -> TType.RBAG;
            };
            this.path = path;
        }

        void add(PVal value) {
            if (close == TType.RBRACE) {
                fields.put(key, value);
            } else {
                items.add(value);
            }
        }
    }

    // No message names a path below the deepest level DynamoDB allows, so paths stop growing there.
    private String nextPath(OpenCollection collection, int depth) {
        String step = switch (collection.close) {
            case RBRACE -> {
                collection.key = parseFieldKey(collection.path);
                yield "." + collection.key;
            }
            case RBRACKET -> "[" + collection.items.size() + "]";
            default -> "";
        };
        return depth > DynamoDbAttributeValueValidator.MAX_NESTING_LEVELS ? collection.path : collection.path + step;
    }

    private PVal closed(OpenCollection collection) {
        return switch (collection.close) {
            case RBRACKET -> new PVal.ListOf(List.copyOf(collection.items));
            case RBRACE -> new PVal.Tuple(collection.fields);
            default -> closedBag(collection);
        };
    }

    private static final String TUPLE_KEY_TYPE = "Tuple keys must be of type String. Actual type: ";

    private String parseFieldKey(String tuplePath) {
        requireTermStart();
        Token start = peek();
        Token number = signedNumberAt(pos);
        String kind = number != null ? (isDecimalLiteral(number.value()) ? "DECIMAL" : "INT") : keyKind(start);
        if (kind != null) {
            defer(TUPLE_KEY_TYPE + kind + " under " + tuplePath + " at " + keyPosition(start, number));
        } else if (start.value().isEmpty()) {
            defer(EMPTY_PATH_COMPONENT);
        }
        switch (start.type()) {
            case MISSING -> advance();
            case SELECT, INSERT, UPDATE, DELETE -> parseNestedStatement();
            case IDENT -> {
                if (peekCall()) {
                    parseCall(advance(), false);
                } else {
                    parsePath();
                }
            }
            default -> {
                parseValue();
                if (start.type() == TType.STRING) {
                    addPathSteps(new ArrayList<>());
                }
            }
        }
        if (peek().type() != TType.COLON) {
            throw validationEx(NOT_WELL_FORMED + "Expected COLON");
        }
        advance();
        return start.value();
    }

    private Token signedNumberAt(int index) {
        int next = index;
        while (tokens.get(next).type() == TType.PLUS || tokens.get(next).type() == TType.MINUS) {
            next++;
        }
        return tokens.get(next).type() == TType.NUMBER ? tokens.get(next) : null;
    }

    private String keyKind(Token token) {
        TType following = tokens.get(pos + 1).type();
        boolean pathStep = following == TType.DOT || following == TType.LBRACKET;
        return switch (token.type()) {
            case STRING -> pathStep ? "Path" : null;
            case IDENT -> {
                if (isCall(pos)) {
                    yield AGGREGATE_FUNCTIONS.contains(token.value().toLowerCase(Locale.ROOT)) ? "CallAgg" : CALL;
                }
                yield pathStep ? "Path" : "Id";
            }
            case NULL -> "NULL";
            case BOOL -> "BOOL";
            case MISSING -> "Missing";
            case QUESTION -> "Parameter";
            case LBRACKET -> "List";
            case LBAG -> "Bag";
            case LBRACE -> "Struct";
            case SELECT, INSERT, UPDATE, DELETE -> "Select";
            default -> throw validationEx("Expected attribute name, got: '" + token.value() + "'");
        };
    }

    private String keyPosition(Token start, Token number) {
        if (number != null) {
            int sign = number.value().startsWith("-") ? 1 : 0;
            return position(number.start() + sign, number.value().length() - sign);
        }
        return position(start);
    }

    private static boolean isDecimalLiteral(String number) {
        return number.chars().anyMatch(c -> c == '.' || c == 'e' || c == 'E');
    }

    private void checkDuplicateKey(Map<String, PVal> fields, String key, String tuplePath, Token at) {
        if (fields.containsKey(key)) {
            defer("Duplicate keys in tuple. Key: " + key + " under " + tuplePath + " at " + position(at));
        }
    }

    private static final MathContext DECIMAL_LITERAL = new MathContext(38, RoundingMode.HALF_EVEN);

    // DynamoDB rounds a literal written with a point or an exponent to 38 digits, and counts the
    // digits of one written without them.
    private PVal.Num checkedNumber(PVal.Num number, String literalPath) {
        if (deferredError != null) {
            return number;
        }
        BigDecimal value = new BigDecimal(number.v());
        boolean decimal = isDecimalLiteral(number.v());
        if (decimal && DECIMAL_LITERAL.getPrecision() < value.precision()) {
            value = value.round(DECIMAL_LITERAL);
            number = new PVal.Num(value.toString());
        }
        String problem = DynamoDbNumberUtils.partiQLNumberProblem(value);
        if (problem != null) {
            defer(problem + " under " + literalPath);
        }
        return number;
    }

    private PVal.Num parseSignedNumber(Token sign) {
        Token operand = advance();
        PVal.Num number = switch (operand.type()) {
            case NUMBER -> new PVal.Num(operand.value());
            case PLUS, MINUS -> parseSignedNumber(operand);
            default -> throw validationEx("Unsupported operator in Condition Expression. Operator: " + sign.value());
        };
        if (sign.type() == TType.PLUS) {
            return number;
        }
        return negated(number);
    }

    private static PVal.Num negated(PVal.Num number) {
        return new PVal.Num(number.v().startsWith("-") ? number.v().substring(1) : "-" + number.v());
    }

    // Stands in for a bag DynamoDB refuses, so the statement can be read to its end.
    private static final PVal.Bag REFUSED_BAG = new PVal.Bag("SS", List.of());

    private static final String BAG_MEMBER_TYPES =
            "Unsupported data type in Bag. DynamoDB only supports either numbers or strings in bags";

    // A collection member is refused before DynamoDB looks inside it.
    private void checkBagMember(OpenCollection bag, PVal member, Token start) {
        String type = member == null ? null : typeCode(member);
        boolean first = bag.items.isEmpty();
        if (first && ("S".equals(type) || "N".equals(type))) {
            bag.memberType = type;
        }
        if (type == null || !type.equals(bag.memberType)) {
            bag.invalid = true;
            defer(first ? BAG_MEMBER_TYPES + " at " + position(start) : BAG_MEMBER_TYPES);
        }
    }

    private PVal closedBag(OpenCollection bag) {
        if (bag.items.isEmpty()) {
            defer("Empty bags are not supported");
            return REFUSED_BAG;
        }
        if (bag.invalid) {
            return REFUSED_BAG;
        }
        if (deferredError == null) {
            checkDistinctMembers(bag.memberType, bag.items);
        }
        return new PVal.Bag(bag.memberType + "S", List.copyOf(bag.items));
    }

    private boolean errorPending() {
        return fromClauseError != null || deferredError != null || expressionError != null;
    }

    private void defer(String message) {
        if (deferredError == null) {
            deferredError = message;
        }
    }

    private void deferExpression(String message) {
        if (expressionError == null) {
            expressionError = message;
        }
    }

    private String takeError() {
        String error = deferredError != null ? deferredError : expressionError;
        deferredError = null;
        expressionError = null;
        return error;
    }

    private void checkDistinctMembers(String memberType, List<PVal> members) {
        boolean numbers = memberType.equals("N");
        List<String> texts = members.stream()
                .map(member -> member instanceof PVal.Num n ? n.v() : ((PVal.Str) member).v())
                .toList();
        long distinct = texts.stream()
                .map(text -> numbers ? DynamoDbNumberUtils.validateAndNormalize(text) : text)
                .distinct()
                .count();
        if (distinct < texts.size()) {
            defer("One or more parameter values were invalid: Input collection ["
                    + String.join(", ", texts) + "] contains duplicates" + (numbers ? "! under root" : "."));
        }
    }

    private PVal resolveParam() {
        if (paramIdx >= parameters.size()) {
            defer("Number of parameters in request and statement don't match.");
            return new PVal.Null();
        }
        JsonNode p = parameters.get(paramIdx++);
        String type = DynamoDbAttributeValueValidator.typeOf(p);
        return switch (type) {
            case "S"    -> new PVal.Str(JsonNodes.asText(p.get("S")));
            case "N"    -> new PVal.Num(JsonNodes.asText(p.get("N")));
            case "BOOL" -> new PVal.Bool(JsonNodes.asBoolean(p.get("BOOL"), false));
            case "NULL" -> new PVal.Null();
            default     -> new PVal.Av(type, p);
        };
    }

    private String expectIdent() {
        Token t = advance();
        if (t.type() != TType.IDENT) throw validationEx("Expected identifier, got: '" + t.value() + "'");
        return t.value();
    }

    private String expectDotComponent() {
        Token t = advance();
        if (t.type() != TType.IDENT || isKeyword(t)) {
            throw validationEx(NOT_WELL_FORMED + "Invalid path dot component");
        }
        return t.value();
    }

    private void consume(TType type) {
        Token t = advance();
        if (t.type() != type) throw validationEx("Expected " + type + ", got: '" + t.value() + "'");
    }

    private Token peek() { return tokens.get(pos); }

    private Token advance() {
        Token t = tokens.get(pos);
        if (t.type() != TType.EOF) pos++;
        return t;
    }

    static AwsException validationEx(String msg) {
        return new AwsException("ValidationException", msg, 400);
    }
}
