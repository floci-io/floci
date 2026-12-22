package io.floci.aws.services.redshift.spectrum;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Finds references to bound external schemas while ignoring literals and comments.
 *
 * <p>A qualified name only counts as a table reference where a table can appear: after
 * {@code FROM}, {@code JOIN}, {@code USING}, {@code INTO} or {@code UPDATE}, and in a comma-separated
 * {@code FROM} list. Anywhere else (a select list, {@code ON}, {@code WHERE}) {@code schema.name}
 * is a column qualifier, so a table aliased with an external schema's name is not mistaken for it.
 */
public final class ExternalReferenceScanner {

    /** Keywords after which the following names are table sources. */
    private static final Set<String> TABLE_INTRODUCERS = Set.of("from", "join", "using", "into", "update");

    /** Keywords after which {@code TABLE name} is a query that reads {@code name}. */
    private static final Set<String> TABLE_QUERY_PREDECESSORS = Set.of("union", "intersect", "except", "all",
            "distinct", "as");

    /** Functions whose argument list uses FROM as an expression separator, not to start a table list. */
    private static final Set<String> EXPRESSION_FROM_FUNCTIONS = Set.of("extract", "substring", "trim", "overlay", "position");

    /** Keywords that end a table-source list: what follows is an expression or a new clause. */
    private static final Set<String> CLAUSE_ENDERS = Set.of("select", "where", "group", "order", "having",
            "limit", "offset", "union", "intersect", "except", "on", "set", "values", "returning", "window",
            "fetch", "qualify");

    /** Words that may sit between CREATE and the kind of object it creates. */
    private static final Set<String> CREATE_MODIFIERS = Set.of("or", "replace", "temp", "temporary", "local",
            "unlogged", "materialized", "external", "recursive");

    /** The kinds of object that live in a schema, so an unqualified name goes to the current schema. */
    private static final Set<String> SCHEMA_OBJECT_KINDS = Set.of("table", "view", "function", "procedure",
            "sequence", "type");

    public record Reference(String schema, String table) {
    }

    private record Word(String value, boolean quoted) {
    }

    /** An identifier chain ({@code a.b.c}) or one structural character. */
    private record Token(List<Word> chain, char symbol) {

        boolean isChain() {
            return chain != null;
        }

        boolean isKeyword(String keyword) {
            return chain != null && chain.size() == 1 && !chain.getFirst().quoted()
                    && chain.getFirst().value().equals(keyword);
        }

        String keyword() {
            return chain != null && chain.size() == 1 && !chain.getFirst().quoted() ? chain.getFirst().value() : null;
        }
    }

    private ExternalReferenceScanner() {
    }

    public static Set<Reference> scan(String sql, Set<String> schemaNames) {
        Set<Reference> result = new LinkedHashSet<>();
        Deque<Boolean> outerContexts = new ArrayDeque<>();
        Deque<Boolean> expressionFromParens = new ArrayDeque<>();
        boolean tableContext = false;
        String previousKeyword = null;
        List<Token> tokens = tokenize(sql);
        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index);
            if (!token.isChain()) {
                switch (token.symbol()) {
                    case '(' -> {
                        outerContexts.push(tableContext);
                        expressionFromParens.push(previousKeyword != null && EXPRESSION_FROM_FUNCTIONS.contains(previousKeyword));
                    }
                    case ')' -> {
                        tableContext = !outerContexts.isEmpty() && outerContexts.pop();
                        if (!expressionFromParens.isEmpty()) {
                            expressionFromParens.pop();
                        }
                    }
                    case ';' -> {
                        tableContext = false;
                        outerContexts.clear();
                        expressionFromParens.clear();
                    }
                    default -> {
                        // a comma keeps the current context: it separates items of the same list
                    }
                }
                previousKeyword = null;
                continue;
            }
            String keyword = token.keyword();
            boolean expressionFrom = "from".equals(keyword)
                    && ("distinct".equals(previousKeyword) || !expressionFromParens.isEmpty() && expressionFromParens.peek());
            previousKeyword = keyword;
            if (expressionFrom) {
                continue;
            }
            if (startsTableQuery(tokens, index)) {
                tableContext = true;
            } else if (keyword != null && TABLE_INTRODUCERS.contains(keyword)) {
                tableContext = true;
            } else if (keyword != null && CLAUSE_ENDERS.contains(keyword)) {
                tableContext = false;
            } else if (tableContext) {
                Reference reference = reference(token.chain(), schemaNames);
                if (reference != null) {
                    result.add(reference);
                }
            }
        }
        return result;
    }

    public static boolean containsIdentifierPrefix(String sql, String prefix) {
        if (sql == null || prefix == null) {
            return false;
        }
        return tokenize(sql).stream().filter(Token::isChain).flatMap(token -> token.chain().stream())
                .anyMatch(word -> word.value().regionMatches(true, 0, prefix, 0, prefix.length()));
    }

    /**
     * The first external table or schema an {@code INSERT}, {@code UPDATE}, {@code DELETE}, {@code MERGE},
     * {@code TRUNCATE}, {@code COPY}, {@code SELECT INTO}, {@code CREATE TABLE}, {@code CREATE VIEW}, {@code CREATE INDEX},
     * {@code ALTER TABLE}, {@code ALTER SCHEMA ... RENAME TO} or {@code DROP} anywhere in
     * {@code sql} changes: every statement of a batch and every data-modifying CTE is checked, not only
     * the first write. The external DDL Floci implements is parsed before this is reached.
     */
    public static Optional<Reference> writeTarget(String sql, Set<String> schemaNames) {
        if (sql == null) {
            return Optional.empty();
        }
        List<Token> tokens = tokenize(sql);
        for (int i = 0; i < tokens.size(); i++) {
            Optional<Reference> moved = movedIntoExternalSchema(tokens, i, schemaNames);
            if (moved.isPresent()) {
                return moved;
            }
            Optional<Reference> renamed = renamedExternalSchema(tokens, i, schemaNames);
            if (renamed.isPresent()) {
                return renamed;
            }
            Optional<Reference> truncated = truncatedTarget(tokens, i, schemaNames);
            if (truncated.isPresent()) {
                return truncated;
            }
            int target = writeTargetIndex(tokens, i);
            if (target >= 0 && target < tokens.size() && tokens.get(target).isChain()) {
                Reference reference = reference(tokens.get(target).chain(), schemaNames);
                if (reference != null) {
                    return Optional.of(reference);
                }
            }
            Optional<Reference> dropped = droppedTarget(tokens, i, schemaNames);
            if (dropped.isPresent()) {
                return dropped;
            }
        }
        return Optional.empty();
    }

    private static Optional<Reference> movedIntoExternalSchema(List<Token> tokens, int i, Set<String> schemaNames) {
        if (!keywordAt(tokens, i, "alter") || !keywordAt(tokens, i + 1, "table")) {
            return Optional.empty();
        }
        int source = skipOnly(tokens, i + 2);
        if (keywordAt(tokens, source, "if") && keywordAt(tokens, source + 1, "exists")) {
            source += 2;
        }
        int operation = source + 1;
        if (keywordAt(tokens, operation, "rename") && keywordAt(tokens, operation + 1, "to")) {
            int target = operation + 2;
            if (target < tokens.size() && tokens.get(target).isChain()) {
                return Optional.ofNullable(reference(tokens.get(target).chain(), schemaNames));
            }
        }
        if (keywordAt(tokens, operation, "set") && keywordAt(tokens, operation + 1, "schema")) {
            int target = operation + 2;
            if (target < tokens.size() && tokens.get(target).isChain()) {
                Word schema = tokens.get(target).chain().getFirst();
                if (schemaNames.contains(schema.value())) {
                    return Optional.of(new Reference(schema.value(), ""));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The schema a statement puts an object in or changes, whatever the kind of object: {@code CREATE <kind>
     * schema.name} for any kind ({@code SEQUENCE}, {@code FUNCTION}, {@code EXTERNAL FUNCTION},
     * {@code MATERIALIZED VIEW}, ...) and any {@code ALTER SCHEMA schema ...}. The table a statement reads or
     * writes is {@link #scan} and {@link #writeTarget}'s business.
     */
    public static Optional<Reference> schemaChangeTarget(String sql, Set<String> schemaNames) {
        if (sql == null || schemaNames.isEmpty()) {
            return Optional.empty();
        }
        List<Token> tokens = tokenize(sql);
        for (int i = 0; i < tokens.size(); i++) {
            if (keywordAt(tokens, i, "alter") && keywordAt(tokens, i + 1, "schema")) {
                int name = keywordAt(tokens, i + 2, "if") && keywordAt(tokens, i + 3, "exists") ? i + 4 : i + 2;
                if (name < tokens.size() && tokens.get(name).isChain()
                        && schemaNames.contains(tokens.get(name).chain().getFirst().value())) {
                    return Optional.of(new Reference(tokens.get(name).chain().getFirst().value(), ""));
                }
            }
            if (keywordAt(tokens, i, "create")) {
                Optional<Reference> created = createdObject(tokens, i + 1, schemaNames);
                if (created.isPresent()) {
                    return created;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The unqualified relation names a statement reads or writes, which the {@code search_path} resolves. Aliases,
     * table functions and the names of the statement's own CTEs are left out, and so is the target of a
     * {@code SELECT INTO}, which {@link #createsUnqualifiedObject} reports.
     */
    public static Set<String> unqualifiedTables(String sql) {
        Set<String> result = new LinkedHashSet<>();
        if (sql == null) {
            return result;
        }
        List<Token> tokens = tokenize(sql);
        Set<String> cteNames = cteNames(tokens);
        Deque<Boolean> outerContexts = new ArrayDeque<>();
        Deque<Boolean> expressionFromParens = new ArrayDeque<>();
        boolean tableContext = false;
        boolean expectName = false;
        boolean inCopyStatement = false;
        String previousKeyword = null;
        for (int index = 0; index < tokens.size(); index++) {
            Token token = tokens.get(index);
            if (!token.isChain()) {
                switch (token.symbol()) {
                    case '(' -> {
                        outerContexts.push(tableContext);
                        expressionFromParens.push(previousKeyword != null
                                && EXPRESSION_FROM_FUNCTIONS.contains(previousKeyword));
                        tableContext = false;
                    }
                    case ')' -> {
                        tableContext = !outerContexts.isEmpty() && outerContexts.pop();
                        if (!expressionFromParens.isEmpty()) {
                            expressionFromParens.pop();
                        }
                    }
                    case ';' -> {
                        tableContext = false;
                        inCopyStatement = false;
                        outerContexts.clear();
                        expressionFromParens.clear();
                    }
                    default -> {
                        // a comma starts the next item of a FROM list
                    }
                }
                expectName = tableContext && token.symbol() == ',';
                previousKeyword = null;
                continue;
            }
            String keyword = token.keyword();
            if (isStatementStart(tokens, index) && "copy".equals(keyword)) {
                inCopyStatement = true;
            }
            boolean expressionFrom = "from".equals(keyword)
                    && ((inCopyStatement && outerContexts.isEmpty()) || "distinct".equals(previousKeyword)
                    || !expressionFromParens.isEmpty() && expressionFromParens.peek());
            if (expressionFrom) {
                previousKeyword = keyword;
                continue;
            }
            if (startsTableQuery(tokens, index)) {
                tableContext = true;
                expectName = true;
            } else if ("into".equals(keyword) && !"insert".equals(previousKeyword) && !"merge".equals(previousKeyword)) {
                tableContext = false;
                expectName = false;
            } else if (keyword != null && TABLE_INTRODUCERS.contains(keyword)) {
                tableContext = true;
                expectName = true;
            } else if (keyword != null && CLAUSE_ENDERS.contains(keyword)) {
                tableContext = false;
                expectName = false;
            } else if (tableContext && expectName && !"only".equals(keyword) && !"lateral".equals(keyword)) {
                boolean function = index + 1 < tokens.size() && !tokens.get(index + 1).isChain()
                        && tokens.get(index + 1).symbol() == '(';
                String name = token.chain().getFirst().value();
                if (token.chain().size() == 1 && !function && !cteNames.contains(name)) {
                    result.add(name);
                }
                expectName = false;
            }
            if (!tableContext) {
                collectUnqualifiedDdlTargets(tokens, index, cteNames, result);
            }
            previousKeyword = keyword;
        }
        return result;
    }

    /**
     * True when any statement in {@code sql} creates a view or materialized view
     * ({@code CREATE [OR REPLACE] [TEMP|TEMPORARY|LOCAL|RECURSIVE|MATERIALIZED]* VIEW}).
     */
    public static boolean createsView(String sql) {
        if (sql == null) {
            return false;
        }
        List<Token> tokens = tokenize(sql);
        for (int i = 0; i < tokens.size(); i++) {
            if (!keywordAt(tokens, i, "create")) {
                continue;
            }
            int index = i + 1;
            while (index < tokens.size() && tokens.get(index).keyword() != null
                    && CREATE_MODIFIERS.contains(tokens.get(index).keyword())) {
                index++;
            }
            if (keywordAt(tokens, index, "view")) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when {@code sql} contains no transaction-control commands, so the proxy can safely wrap a single- or
     * multi-statement Simple Query in an implicit transaction block.
     */
    public static boolean hasNoTransactionControl(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        List<Token> tokens = tokenize(sql);
        if (tokens.isEmpty()) {
            return false;
        }
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            String keyword = token.keyword();
            if ((isStatementStart(tokens, i) && ("end".equals(keyword) || "abort".equals(keyword)))
                    || "begin".equals(keyword) || "commit".equals(keyword) || "rollback".equals(keyword)
                    || "savepoint".equals(keyword) || "release".equals(keyword)
                    || ("start".equals(keyword) && keywordAt(tokens, i + 1, "transaction"))) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when a statement of {@code sql} is {@code COPY ... FROM STDIN}, whose data the client sends only after the
     * backend asks for it.
     */
    public static boolean hasCopyFromStdin(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        List<Token> tokens = tokenize(sql);
        for (int i = 0; i < tokens.size(); i++) {
            if (!isStatementStart(tokens, i) || !keywordAt(tokens, i, "copy")) {
                continue;
            }
            int depth = 0;
            for (int index = i + 1; index < tokens.size(); index++) {
                Token token = tokens.get(index);
                if (!token.isChain() && token.symbol() == '(') {
                    depth++;
                } else if (!token.isChain() && token.symbol() == ')') {
                    depth--;
                } else if (!token.isChain() && token.symbol() == ';' && depth == 0) {
                    break;
                } else if (depth == 0 && keywordAt(tokens, index, "from") && keywordAt(tokens, index + 1, "stdin")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isStatementStart(List<Token> tokens, int index) {
        return index == 0 || (!tokens.get(index - 1).isChain() && tokens.get(index - 1).symbol() == ';');
    }

    /**
     * True when the {@code TABLE} keyword at {@code index} starts a {@code TABLE name} query, the PostgreSQL
     * shorthand for {@code SELECT * FROM name}: at a statement start, as a subquery or CTE body, after a set
     * operator, after {@code CREATE TABLE ... AS}, or as the source of {@code INSERT INTO target [(columns)]}.
     * {@code CREATE TABLE}, {@code DROP TABLE} and other DDL keep their own preceding keyword and do not match.
     */
    private static boolean startsTableQuery(List<Token> tokens, int index) {
        if (!tokens.get(index).isKeyword("table")) {
            return false;
        }
        if (isStatementStart(tokens, index)) {
            return true;
        }
        Token previous = tokens.get(index - 1);
        if (!previous.isChain()) {
            if (previous.symbol() == '(') {
                return true;
            }
            return previous.symbol() == ')' && isInsertTarget(tokens, matchingOpenParen(tokens, index - 1) - 1);
        }
        String keyword = previous.keyword();
        if (keyword != null && TABLE_QUERY_PREDECESSORS.contains(keyword)) {
            return true;
        }
        return isInsertTarget(tokens, index - 1);
    }

    private static boolean isInsertTarget(List<Token> tokens, int target) {
        return target >= 2 && tokens.get(target).isChain()
                && keywordAt(tokens, target - 1, "into") && keywordAt(tokens, target - 2, "insert");
    }

    private static int matchingOpenParen(List<Token> tokens, int close) {
        int depth = 0;
        for (int i = close; i >= 0; i--) {
            Token token = tokens.get(i);
            if (token.isChain()) {
                continue;
            }
            if (token.symbol() == ')') {
                depth++;
            } else if (token.symbol() == '(') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static void collectUnqualifiedDdlTargets(List<Token> tokens, int i, Set<String> cteNames,
                                                     Set<String> result) {
        if (!isStatementStart(tokens, i)) {
            return;
        }
        if (keywordAt(tokens, i, "truncate")) {
            int target = skipOnly(tokens, keywordAt(tokens, i + 1, "table") ? i + 2 : i + 1);
            collectUnqualifiedTargetList(tokens, target, cteNames, result);
            return;
        }
        if (keywordAt(tokens, i, "drop") && keywordAt(tokens, i + 1, "table")) {
            int target = i + 2;
            if (keywordAt(tokens, target, "if") && keywordAt(tokens, target + 1, "exists")) {
                target += 2;
            }
            collectUnqualifiedTargetList(tokens, target, cteNames, result);
            return;
        }
        if (keywordAt(tokens, i, "alter") && keywordAt(tokens, i + 1, "table")) {
            int target = skipOnly(tokens, i + 2);
            if (keywordAt(tokens, target, "if") && keywordAt(tokens, target + 1, "exists")) {
                target += 2;
            }
            target = skipOnly(tokens, target);
            addUnqualifiedChain(tokens, target, cteNames, result);
            return;
        }
        if (keywordAt(tokens, i, "copy")) {
            addUnqualifiedChain(tokens, i + 1, cteNames, result);
        }
    }

    private static void collectUnqualifiedTargetList(List<Token> tokens, int target, Set<String> cteNames,
                                                     Set<String> result) {
        while (target < tokens.size() && tokens.get(target).isChain()) {
            addUnqualifiedChain(tokens, target, cteNames, result);
            int comma = target + 1;
            if (comma >= tokens.size() || tokens.get(comma).isChain() || tokens.get(comma).symbol() != ',') {
                return;
            }
            target = skipOnly(tokens, comma + 1);
        }
    }

    private static void addUnqualifiedChain(List<Token> tokens, int index, Set<String> cteNames, Set<String> result) {
        if (index < tokens.size() && tokens.get(index).isChain() && tokens.get(index).chain().size() == 1) {
            String name = tokens.get(index).chain().getFirst().value();
            if (!cteNames.contains(name)) {
                result.add(name);
            }
        }
    }

    /**
     * True when a statement creates a relation, view, function or other schema object under an unqualified name,
     * which goes to the session's current schema: {@code CREATE <kind> name} or {@code SELECT ... INTO name}.
     * Temporary objects go to the session's own temporary schema and are left out.
     */
    public static boolean createsUnqualifiedObject(String sql) {
        if (sql == null) {
            return false;
        }
        List<Token> tokens = tokenize(sql);
        for (int i = 0; i < tokens.size(); i++) {
            if (keywordAt(tokens, i, "create") && unqualifiedCreation(tokens, i + 1)) {
                return true;
            }
            if (keywordAt(tokens, i, "into") && i > 0 && !keywordAt(tokens, i - 1, "insert")
                    && !keywordAt(tokens, i - 1, "merge")) {
                int name = i + 1;
                if (keywordAt(tokens, name, "temp") || keywordAt(tokens, name, "temporary")) {
                    continue;
                }
                while (keywordAt(tokens, name, "unlogged") || keywordAt(tokens, name, "table")) {
                    name++;
                }
                if (name < tokens.size() && tokens.get(name).isChain() && tokens.get(name).chain().size() == 1) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean unqualifiedCreation(List<Token> tokens, int from) {
        int index = from;
        while (index < tokens.size() && tokens.get(index).keyword() != null
                && CREATE_MODIFIERS.contains(tokens.get(index).keyword())) {
            if (keywordAt(tokens, index, "temp") || keywordAt(tokens, index, "temporary")) {
                return false;
            }
            index++;
        }
        if (index >= tokens.size() || tokens.get(index).keyword() == null
                || !SCHEMA_OBJECT_KINDS.contains(tokens.get(index).keyword())) {
            return false;
        }
        index++;
        if (keywordAt(tokens, index, "if") && keywordAt(tokens, index + 1, "not") && keywordAt(tokens, index + 2, "exists")) {
            index += 3;
        }
        return index < tokens.size() && tokens.get(index).isChain() && tokens.get(index).chain().size() == 1;
    }

    /** The names a {@code WITH} clause defines: {@code name AS (} and {@code name (columns) AS (}. */
    private static Set<String> cteNames(List<Token> tokens) {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (!token.isChain() || token.chain().size() != 1) {
                continue;
            }
            int next = i + 1;
            if (!tokens.get(next).isChain() && tokens.get(next).symbol() == '(') {
                int depth = 0;
                while (next < tokens.size()) {
                    Token inner = tokens.get(next);
                    if (!inner.isChain() && inner.symbol() == '(') {
                        depth++;
                    } else if (!inner.isChain() && inner.symbol() == ')' && --depth == 0) {
                        break;
                    }
                    next++;
                }
                next++;
            }
            if (keywordAt(tokens, next, "as") && next + 1 < tokens.size() && !tokens.get(next + 1).isChain()
                    && tokens.get(next + 1).symbol() == '(') {
                names.add(token.chain().getFirst().value());
            }
        }
        return names;
    }

    /** The first qualified name after {@code CREATE}, before the definition starts with {@code (}, AS or ON. */
    private static Optional<Reference> createdObject(List<Token> tokens, int from, Set<String> schemaNames) {
        for (int index = from; index < tokens.size(); index++) {
            Token token = tokens.get(index);
            if (!token.isChain() || token.isKeyword("as") || token.isKeyword("on")) {
                return Optional.empty();
            }
            if (token.chain().size() >= 2) {
                return Optional.ofNullable(reference(token.chain(), schemaNames));
            }
        }
        return Optional.empty();
    }

    /** {@code ALTER SCHEMA a RENAME TO b}: renaming an external schema would leave its binding stale. */
    private static Optional<Reference> renamedExternalSchema(List<Token> tokens, int i, Set<String> schemaNames) {
        if (!keywordAt(tokens, i, "alter") || !keywordAt(tokens, i + 1, "schema")) {
            return Optional.empty();
        }
        int source = i + 2;
        if (source >= tokens.size() || !tokens.get(source).isChain()) {
            return Optional.empty();
        }
        if (!keywordAt(tokens, source + 1, "rename") || !keywordAt(tokens, source + 2, "to")) {
            return Optional.empty();
        }
        Word from = tokens.get(source).chain().getFirst();
        if (schemaNames.contains(from.value())) {
            return Optional.of(new Reference(from.value(), ""));
        }
        int target = source + 3;
        if (target < tokens.size() && tokens.get(target).isChain()) {
            Word to = tokens.get(target).chain().getFirst();
            if (schemaNames.contains(to.value())) {
                return Optional.of(new Reference(to.value(), ""));
            }
        }
        return Optional.empty();
    }

    /** {@code DROP TABLE a, b} and {@code DROP SCHEMA a, b}: any name of the list may be an external one. */
    private static Optional<Reference> droppedTarget(List<Token> tokens, int i, Set<String> schemaNames) {
        if (!keywordAt(tokens, i, "drop")) {
            return Optional.empty();
        }
        boolean table = keywordAt(tokens, i + 1, "table");
        if (!table && !keywordAt(tokens, i + 1, "schema")) {
            return Optional.empty();
        }
        int index = i + 2;
        if (keywordAt(tokens, index, "if") && keywordAt(tokens, index + 1, "exists")) {
            index += 2;
        }
        while (index < tokens.size() && tokens.get(index).isChain()) {
            List<Word> chain = tokens.get(index).chain();
            Reference reference = table ? reference(chain, schemaNames)
                    : schemaNames.contains(chain.getFirst().value()) ? new Reference(chain.getFirst().value(), "") : null;
            if (reference != null) {
                return Optional.of(reference);
            }
            boolean anotherName = index + 1 < tokens.size() && !tokens.get(index + 1).isChain()
                    && tokens.get(index + 1).symbol() == ',';
            index += anotherName ? 2 : tokens.size();
        }
        return Optional.empty();
    }

    private static int writeTargetIndex(List<Token> tokens, int i) {
        if (keywordAt(tokens, i, "create")) {
            int index = i + 1;
            while (keywordAt(tokens, index, "temp") || keywordAt(tokens, index, "temporary")
                    || keywordAt(tokens, index, "unlogged") || keywordAt(tokens, index, "local")) {
                index++;
            }
            if (keywordAt(tokens, index, "or") && keywordAt(tokens, index + 1, "replace")) {
                index += 2;
                while (keywordAt(tokens, index, "temp") || keywordAt(tokens, index, "temporary")) {
                    index++;
                }
            }
            if (keywordAt(tokens, index, "materialized")) {
                index++;
            }
            if (keywordAt(tokens, index, "unique")) {
                index++;
            }
            if (keywordAt(tokens, index, "index")) {
                return indexTable(tokens, index + 1);
            }
            if (!(keywordAt(tokens, index, "table") || keywordAt(tokens, index, "view"))) {
                return -1;
            }
            index++;
            if (keywordAt(tokens, index, "if") && keywordAt(tokens, index + 1, "not") && keywordAt(tokens, index + 2, "exists")) {
                index += 3;
            }
            return index;
        }
        if (keywordAt(tokens, i, "alter") && keywordAt(tokens, i + 1, "table")) {
            int index = skipOnly(tokens, i + 2);
            if (keywordAt(tokens, index, "if") && keywordAt(tokens, index + 1, "exists")) {
                index += 2;
            }
            return skipOnly(tokens, index);
        }
        if (keywordAt(tokens, i, "copy")) {
            return i + 1;
        }
        if (keywordAt(tokens, i, "into")) {
            int index = i + 1;
            while (keywordAt(tokens, index, "temp") || keywordAt(tokens, index, "temporary")
                    || keywordAt(tokens, index, "unlogged") || keywordAt(tokens, index, "table")) {
                index++;
            }
            return skipOnly(tokens, index);
        }
        if (keywordAt(tokens, i, "update")) {
            return skipOnly(tokens, i + 1);
        }
        if (keywordAt(tokens, i, "delete") && keywordAt(tokens, i + 1, "from")) {
            return skipOnly(tokens, i + 2);
        }
        return -1;
    }

    /** {@code CREATE INDEX [CONCURRENTLY] [IF NOT EXISTS] name ON [ONLY] table}: {@code from} follows INDEX. */
    private static int indexTable(List<Token> tokens, int from) {
        for (int index = from; index < from + 6 && index < tokens.size(); index++) {
            if (keywordAt(tokens, index, "on")) {
                return skipOnly(tokens, index + 1);
            }
        }
        return -1;
    }

    private static Optional<Reference> truncatedTarget(List<Token> tokens, int i, Set<String> schemaNames) {
        if (!keywordAt(tokens, i, "truncate")) {
            return Optional.empty();
        }
        int target = skipOnly(tokens, keywordAt(tokens, i + 1, "table") ? i + 2 : i + 1);
        while (target < tokens.size() && tokens.get(target).isChain()) {
            Reference reference = reference(tokens.get(target).chain(), schemaNames);
            if (reference != null) {
                return Optional.of(reference);
            }
            int comma = target + 1;
            if (comma >= tokens.size() || tokens.get(comma).isChain() || tokens.get(comma).symbol() != ',') {
                return Optional.empty();
            }
            target = skipOnly(tokens, comma + 1);
        }
        return Optional.empty();
    }

    private static int skipOnly(List<Token> tokens, int index) {
        return keywordAt(tokens, index, "only") ? index + 1 : index;
    }

    private static boolean keywordAt(List<Token> tokens, int index, String keyword) {
        return index < tokens.size() && tokens.get(index).isKeyword(keyword);
    }

    private static Reference reference(List<Word> chain, Set<String> schemas) {
        if (chain.size() >= 2 && schemas.contains(chain.get(0).value())) {
            return new Reference(chain.get(0).value(), chain.get(1).value());
        }
        if (chain.size() >= 3 && schemas.contains(chain.get(1).value())) {
            return new Reference(chain.get(1).value(), chain.get(2).value());
        }
        return null;
    }

    private static List<Token> tokenize(String sql) {
        List<Token> result = new ArrayList<>();
        List<SpectrumSqlLexer.Token> raw = SpectrumSqlLexer.tokenize(sql).tokens();
        int i = 0;
        while (i < raw.size()) {
            SpectrumSqlLexer.Token t = raw.get(i);
            if (t.kind() == SpectrumSqlLexer.Kind.WORD || t.kind() == SpectrumSqlLexer.Kind.QUOTED_WORD) {
                List<Word> chain = new ArrayList<>();
                chain.add(new Word(t.text(), t.kind() == SpectrumSqlLexer.Kind.QUOTED_WORD));
                i++;
                while (i + 1 < raw.size() && raw.get(i).kind() == SpectrumSqlLexer.Kind.OP
                        && ".".equals(raw.get(i).text())
                        && (raw.get(i + 1).kind() == SpectrumSqlLexer.Kind.WORD
                                || raw.get(i + 1).kind() == SpectrumSqlLexer.Kind.QUOTED_WORD)) {
                    chain.add(new Word(raw.get(i + 1).text(), raw.get(i + 1).kind() == SpectrumSqlLexer.Kind.QUOTED_WORD));
                    i += 2;
                }
                result.add(new Token(chain, '\0'));
            } else {
                // by kind, not by text: the string ';' is not a statement separator
                char symbol = switch (t.kind()) {
                    case LPAREN -> '(';
                    case RPAREN -> ')';
                    case COMMA -> ',';
                    case SEMICOLON -> ';';
                    default -> '\0';
                };
                if (symbol != '\0') {
                    result.add(new Token(null, symbol));
                }
                i++;
            }
        }
        return result;
    }
}
