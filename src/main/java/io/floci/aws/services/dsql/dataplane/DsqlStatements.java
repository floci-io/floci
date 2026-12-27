package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.core.common.PostgresWire;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The statements of a query as Aurora DSQL reads them. DSQL's own syntax ({@code CREATE INDEX
 * ASYNC}, {@code AWS IAM GRANT} and {@code REVOKE}) becomes the calls into the cluster's
 * {@code sys} schema that implement it, and a statement DSQL refuses becomes a call to
 * {@code sys._reject} with the SQLSTATE and message DSQL answers (measured on AWS, eu-west-1,
 * 2026-10-16), so the database raises the error and the transaction fails as DSQL's does. The
 * refusals of an {@code EXCEPTION} block and of an explicit cursor in PL/pgSQL are the exception:
 * their SQLSTATE is from DSQL's user guide and their messages are Floci's own, not measured. What
 * DSQL refuses that the catalog can tell (types, temporary and partitioned tables, {@code TRUNCATE}
 * triggers) is refused inside the database instead.
 */
public final class DsqlStatements {

    private static final Set<String> ADVISORY_LOCKS = Set.of(
            "pg_advisory_lock", "pg_advisory_lock_shared", "pg_try_advisory_lock", "pg_try_advisory_lock_shared",
            "pg_advisory_xact_lock", "pg_advisory_xact_lock_shared", "pg_try_advisory_xact_lock",
            "pg_try_advisory_xact_lock_shared", "pg_advisory_unlock", "pg_advisory_unlock_shared",
            "pg_advisory_unlock_all");
    private static final Set<String> COLUMN_CONSTRAINTS = Set.of(
            "DEFAULT", "NOT", "CHECK", "UNIQUE", "PRIMARY", "REFERENCES", "GENERATED", "CONSTRAINT", "COLLATE");
    private static final Set<String> TABLE_CONSTRAINTS = Set.of(
            "CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN", "EXCLUDE");
    private static final String RESERVED_PREFIX = "dsql.";
    private static final Set<String> ISOLATION_PARAMETERS = Set.of("default_transaction_isolation", "transaction_isolation");
    private static final Set<String> ROLE_KINDS = Set.of("ROLE", "USER", "GROUP");
    /** What PostgreSQL 16 lets {@code REVOKE <option> OPTION FOR} take back of a role's grant. */
    private static final Set<String> ROLE_GRANT_OPTIONS = Set.of("ADMIN", "INHERIT", "SET");
    private static final Set<String> RENAME_TARGETS = Set.of("RENAME", "COLUMN", "CONSTRAINT", "ATTRIBUTE");
    private static final Pattern SIMPLE_IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_$]*");
    /**
     * The role procedures Floci itself calls, with their signatures: on a shared server a client's
     * own call would hand role DDL to the database without its names translated.
     */
    private static final Map<String, String> INTERNAL_ROUTINES = Map.of(
            "run_role_ddl", "text",
            "drop_roles", "text[], boolean",
            "aws_iam_grant", "text, text",
            "aws_iam_revoke", "text, text");

    private DsqlStatements() {
    }

    /** One statement of a query, and the command tag a client should see for it when it differs. */
    public record Statement(String sql, String commandTag) {
    }

    /** The statements of {@code query}, each rewritten as DSQL reads it, in order. */
    public static List<Statement> rewrite(String query) {
        return rewrite(query, RoleNames.IDENTITY);
    }

    /**
     * The statements of {@code query}, each rewritten as DSQL reads it, in order, with the roles
     * it names as {@code names} has them in the database.
     */
    public static List<Statement> rewrite(String query, RoleNames names) {
        List<Statement> statements = new ArrayList<>();
        for (List<Token> tokens : split(tokenize(query))) {
            if (tokens.isEmpty()) {
                continue;
            }
            String text = query.substring(tokens.get(0).start(), tokens.get(tokens.size() - 1).end());
            statements.add(rewrite(text, tokens, names));
        }
        return statements;
    }

    /**
     * A query as the database runs it, and the command tag each of its statements shows, null where
     * the database's own is right.
     */
    public record Query(String sql, List<String> commandTags) {

        /** Whether any statement shows a command tag other than the database's. */
        public boolean overridesTags() {
            return commandTags.stream().anyMatch(tag -> tag != null);
        }
    }

    /**
     * The whole query as the database runs it: the statements rewritten and joined, or, when none
     * needed rewriting, the query exactly as the client sent it.
     */
    public static Query rewriteQuery(String query) {
        return rewriteQuery(query, RoleNames.IDENTITY);
    }

    /**
     * The whole query as the database runs it, with the roles it names as {@code names} has them
     * in the database. With {@link RoleNames#IDENTITY} it is {@link #rewriteQuery(String)}.
     */
    public static Query rewriteQuery(String query, RoleNames names) {
        List<String> parts = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        boolean changed = false;
        for (List<Token> tokens : split(tokenize(query))) {
            if (tokens.isEmpty()) {
                continue;
            }
            String text = query.substring(tokens.get(0).start(), tokens.get(tokens.size() - 1).end());
            Statement statement = rewrite(text, tokens, names);
            changed |= statement.commandTag() != null || !statement.sql().equals(text);
            parts.add(statement.sql());
            tags.add(statement.commandTag());
        }
        return new Query(changed ? String.join(";\n", parts) : query, tags);
    }

    /** {@code sys._reject} raising {@code state} with {@code message}, as a statement. */
    public static String reject(String state, String message, String detail) {
        return "SELECT sys._reject(" + PostgresWire.quoteLiteral(state) + ", " + PostgresWire.quoteLiteral(message)
                + (detail == null ? "" : ", " + PostgresWire.quoteLiteral(detail)) + ")";
    }

    /**
     * The statement with each role it names as {@code names} has it in the database, then rewritten
     * as DSQL reads it. A name too long to carry the backend's prefix within PostgreSQL's 63-byte
     * identifier, counted in UTF-8 bytes, refuses the statement.
     */
    private static Statement rewrite(String text, List<Token> tokens, RoleNames names) {
        if (names.isIdentity()) {
            return rewrite(text, tokens);
        }
        Statement internal = internalRoutineCall(tokens);
        if (internal != null) {
            return internal;
        }
        int base = tokens.get(0).start();
        StringBuilder translated = new StringBuilder();
        int copied = 0;
        boolean changed = false;
        for (int index : roleNamePositions(tokens)) {
            Token token = tokens.get(index);
            if (token.malformed()) {
                // Left as written, so PostgreSQL refuses it as it would without Floci.
                continue;
            }
            boolean string = token.type() == Type.STRING;
            String logical = string ? token.value() : identifier(token);
            // A string constant names a role exactly, as a quoted identifier does.
            String backend = names.toBackend(logical, string || token.type() == Type.QUOTED_IDENTIFIER);
            if (backend.equals(logical)) {
                continue;
            }
            // PostgreSQL would truncate a longer name, and a login by the full name would not find it.
            if (logical.getBytes(StandardCharsets.UTF_8).length > PrefixedRoleNames.MAX_LOGICAL
                    || backend.getBytes(StandardCharsets.UTF_8).length > PrefixedRoleNames.MAX_IDENTIFIER_BYTES) {
                return rejected("42602", "role name \"" + logical + "\" is too long for Floci's external backend (max "
                        + PrefixedRoleNames.MAX_LOGICAL + " bytes)");
            }
            // A string constant goes back as a quoted identifier, which SET ROLE and SET SESSION
            // AUTHORIZATION read alike, and whose quoting, unlike a string's, does not depend on
            // standard_conforming_strings. The prefixed name is never none.
            translated.append(text, copied, token.start() - base)
                    .append(roleIdentifier(backend, string || token.type() == Type.QUOTED_IDENTIFIER));
            copied = token.end() - base;
            changed = true;
        }
        if (!changed) {
            return rewrite(text, tokens);
        }
        String sql = translated.append(text, copied, text.length()).toString();
        return rewrite(sql, tokenize(sql));
    }

    /**
     * A call the client wrote to one of Floci's internal routines, refused as PostgreSQL refuses a
     * routine that does not exist: {@code sys.run_role_ddl}, {@code sys.drop_roles},
     * {@code sys.aws_iam_grant} and {@code sys.aws_iam_revoke}, and any {@code sys._*} routine,
     * each qualified with {@code sys}: an unqualified name may be the client's own table or function. Read from the client's tokens, before Floci adds calls of its own.
     * A name spelled with {@code U&} escapes is read as it decodes. An unqualified call PostgreSQL
     * resolves through a {@code search_path} naming {@code sys}, or a call built inside a routine
     * body, is not seen here; what untranslated role DDL can do there is bounded by PostgreSQL 16's
     * CREATEROLE and by what {@code sys._record_backend_roles} records: only roles under the
     * cluster's prefix, reached through ADMIN options its own roles were given.
     */
    private static Statement internalRoutineCall(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!isName(tokens, i) || !"(".equals(tokens.get(i + 1).text()) || tokens.get(i + 1).type() != Type.SYMBOL) {
                continue;
            }
            String routine = identifier(tokens.get(i));
            boolean qualified = i >= 2 && ".".equals(tokens.get(i - 1).text()) && tokens.get(i - 1).type() == Type.SYMBOL;
            boolean inSys = qualified && isName(tokens, i - 2) && "sys".equals(identifier(tokens.get(i - 2)));
            boolean internal = inSys && (INTERNAL_ROUTINES.containsKey(routine) || routine.startsWith("_"));
            if (internal) {
                String kind = "CALL".equals(word(tokens, qualified ? i - 3 : i - 1)) ? "procedure" : "function";
                String signature = INTERNAL_ROUTINES.getOrDefault(routine, argumentTypes(tokens, i + 1));
                return rejected("42883", kind + " sys." + routine + "(" + signature + ") does not exist");
            }
        }
        return null;
    }

    /** The arguments of the call whose parenthesis is at {@code open}, each of an unknown type. */
    private static String argumentTypes(List<Token> tokens, int open) {
        List<String> types = new ArrayList<>();
        int depth = 0;
        boolean argument = false;
        for (int i = open + 1; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            boolean symbol = token.type() == Type.SYMBOL;
            if (symbol && "(".equals(token.text())) {
                depth++;
            } else if (symbol && ")".equals(token.text())) {
                if (depth == 0) {
                    break;
                }
                depth--;
            } else if (symbol && ",".equals(token.text()) && depth == 0) {
                types.add("unknown");
                argument = false;
                continue;
            }
            argument = true;
        }
        if (argument) {
            types.add("unknown");
        }
        return String.join(", ", types);
    }

    private static Statement rewrite(String text, List<Token> tokens) {
        String first = word(tokens, 0);
        String second = word(tokens, 1);
        String third = word(tokens, 2);

        if ("AWS".equals(first) && "IAM".equals(second) && ("GRANT".equals(third) || "REVOKE".equals(third))) {
            Statement iam = iamGrant(tokens, "GRANT".equals(third));
            if (iam != null) {
                return iam;
            }
        }
        if ("DROP".equals(first) && ("ROLE".equals(second) || "USER".equals(second) || "GROUP".equals(second))) {
            Statement drop = dropRoles(tokens);
            if (drop != null) {
                return drop;
            }
        }
        if ("CREATE".equals(first)) {
            int at = 1;
            if ("UNIQUE".equals(word(tokens, at))) {
                at++;
            }
            if ("INDEX".equals(word(tokens, at)) && "ASYNC".equals(word(tokens, at + 1))) {
                return createIndexAsync(text, tokens, at + 1);
            }
            if ("DATABASE".equals(second)) {
                return rejected("0A000", "CREATE DATABASE not supported");
            }
            if ("TABLESPACE".equals(second)) {
                return rejected("0A000", "unsupported statement: CreateTableSpace");
            }
            if ("EXTENSION".equals(second)) {
                return rejected("0A000", "unsupported statement: CreateExtension");
            }
            int sequence = indexOfWord(tokens, "SEQUENCE");
            if (sequence > 0 && sequence <= 3 && onlyWords(tokens, 1, sequence, Set.of("TEMP", "TEMPORARY", "UNLOGGED"))) {
                Statement refused = sequenceCache(tokens);
                if (refused != null) {
                    return refused;
                }
            }
        }
        if ("TRUNCATE".equals(first)) {
            return rejected("0A000", "unsupported statement: Truncate");
        }
        if ("LISTEN".equals(first)) {
            return rejected("0A000", "unsupported statement: Listen");
        }
        if ("NOTIFY".equals(first)) {
            return rejected("0A000", "unsupported statement: Notify");
        }
        if ("UNLISTEN".equals(first)) {
            return rejected("0A000", "unsupported statement: Unlisten");
        }
        if ("VACUUM".equals(first)) {
            return rejected("0A000", "unsupported VACUUM statement");
        }
        Statement plpgsql = plpgsqlBody(tokens, first);
        if (plpgsql != null) {
            return plpgsql;
        }
        if ("GRANT".equals(first) || "REVOKE".equals(first)) {
            int on = indexOfWord(tokens, "ON");
            if (on > 0 && "DATABASE".equals(word(tokens, on + 1))) {
                return rejected("0A000", "unsupported object type in " + first);
            }
        }
        if ("ALTER".equals(first) && "DATABASE".equals(second)
                && (indexOfWord(tokens, "SET") > 0 || indexOfWord(tokens, "RESET") > 0)) {
            return rejected("0A000", "unsupported statement: AlterDatabaseSet");
        }
        if ("ALTER".equals(first) && "TABLE".equals(second)) {
            Statement refused = alterTableAdd(tokens);
            if (refused != null) {
                return refused;
            }
            refused = alterTableValidate(tokens);
            if (refused != null) {
                return refused;
            }
        }
        Statement setting = setting(tokens, first);
        if (setting != null) {
            return setting;
        }
        Statement isolation = isolation(tokens, first, second);
        if (isolation != null) {
            return isolation;
        }
        Statement role = roleDdl(text, tokens, first, second);
        if (role != null) {
            return role;
        }
        Statement locking = lockingClause(tokens);
        if (locking != null) {
            return locking;
        }
        Statement lock = advisoryLock(tokens);
        return lock != null ? lock : new Statement(text, null);
    }

    /** A call of an advisory lock function, of which DSQL has none. */
    private static Statement advisoryLock(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            String name = nameAt(tokens, i);
            if (name != null && ADVISORY_LOCKS.contains(name) && "(".equals(tokens.get(i + 1).text())) {
                return rejected("0A000", "function " + name + " not supported");
            }
        }
        return null;
    }

    /**
     * {@code DO}, {@code CREATE FUNCTION} or {@code CREATE PROCEDURE} in PL/pgSQL that uses what DSQL's
     * user guide says it refuses with {@code 0A000}: an {@code EXCEPTION} block or an explicit cursor.
     * The guide gives no message and does not say when it refuses; the messages are Floci's own, and
     * it refuses the statement that carries the body. An advisory lock the body calls is refused as
     * one a client calls itself.
     */
    private static Statement plpgsqlBody(List<Token> tokens, String first) {
        boolean block = "DO".equals(first);
        int kind = "OR".equals(word(tokens, 1)) ? 3 : 1;
        boolean routine = "CREATE".equals(first)
                && ("FUNCTION".equals(word(tokens, kind)) || "PROCEDURE".equals(word(tokens, kind)));
        if (!block && !routine) {
            return null;
        }
        String language = block ? "plpgsql" : "";
        Token body = null;
        for (int i = 1; i < tokens.size(); i++) {
            if ("LANGUAGE".equals(word(tokens, i - 1)) && isNameOrString(tokens, i)) {
                language = settingValue(tokens.get(i));
            } else if (tokens.get(i).type() == Type.STRING && (block || "AS".equals(word(tokens, i - 1)))) {
                body = tokens.get(i);
            }
        }
        if (body == null || !"plpgsql".equalsIgnoreCase(language)) {
            return null;
        }
        List<Token> code = tokenize(body.value());
        if (hasExceptionBlock(code)) {
            return rejected("0A000", "EXCEPTION blocks not supported in PL/pgSQL");
        }
        if (declaresCursor(code) || routine && passesCursor(tokens, kind + 1)) {
            return rejected("0A000", "explicit cursors not supported in PL/pgSQL");
        }
        return advisoryLock(code);
    }

    /** {@code EXCEPTION WHEN}, which {@code RAISE EXCEPTION} never reads as. */
    private static boolean hasExceptionBlock(List<Token> code) {
        for (int i = 1; i < code.size(); i++) {
            if ("EXCEPTION".equals(word(code, i)) && "WHEN".equals(word(code, i + 1))
                    && !"CASE".equals(word(code, i - 1)) && !".".equals(code.get(i - 1).text())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a {@code DECLARE} section holds a cursor. {@code OPEN}, {@code FETCH}, {@code MOVE},
     * {@code CLOSE} and a loop over a cursor all need one declared there or passed in.
     */
    private static boolean declaresCursor(List<Token> code) {
        boolean declaring = false;
        for (int i = 0; i < code.size(); i++) {
            if ("DECLARE".equals(word(code, i))) {
                declaring = true;
            } else if (declaring && "BEGIN".equals(word(code, i))
                    && (";".equals(code.get(i - 1).text()) || "DECLARE".equals(word(code, i - 1)))) {
                // The BEGIN that opens the block: a column in an initializer may be named so.
                declaring = false;
            } else if (declaring && isName(code, i)
                    && ("DECLARE".equals(word(code, i - 1)) || ";".equals(code.get(i - 1).text()))) {
                int type = i + 1;
                while (Set.of("CONSTANT", "NO", "SCROLL").contains(word(code, type))) {
                    type++;
                }
                String next = type + 1 < code.size() ? code.get(type + 1).upper() : "";
                if ("CURSOR".equals(word(code, type)) && Set.of("FOR", "IS", "(").contains(next)) {
                    return true;
                }
                if ("pg_catalog".equals(nameAt(code, type)) && ".".equals(next)) {
                    type += 2;
                    next = type + 1 < code.size() ? code.get(type + 1).upper() : "";
                }
                if ("refcursor".equals(nameAt(code, type)) && !".".equals(next)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether a routine takes or returns a {@code refcursor}: in its parameters, which open at or
     * after {@code from}, or in the {@code RETURNS} that follows them. A parameter only named so is
     * none, and neither is a name after the signature, as in a {@code SET search_path}.
     */
    private static boolean passesCursor(List<Token> tokens, int from) {
        int open = from;
        while (open < tokens.size() && !symbol(tokens, open, "(")) {
            open++;
        }
        int close = closing(tokens, open);
        if (cursorTypeWithin(tokens, open, close)) {
            return true;
        }
        if (!"RETURNS".equals(word(tokens, close + 1))) {
            return false;
        }
        int type = close + 2;
        if ("TABLE".equals(word(tokens, type)) && symbol(tokens, type + 1, "(")) {
            return cursorTypeWithin(tokens, type + 1, closing(tokens, type + 1));
        }
        if ("SETOF".equals(word(tokens, type))) {
            type++;
        }
        while (isName(tokens, type) && symbol(tokens, type + 1, ".")) {
            type += 2;
        }
        return isCursorType(tokens, type);
    }

    /** Whether a parameter or column between the parentheses at {@code open} and {@code close} is a cursor. */
    private static boolean cursorTypeWithin(List<Token> tokens, int open, int close) {
        Set<String> ends = Set.of(",", ")", "=", ":", "[", "DEFAULT");
        for (int i = open + 1; i < close && i + 1 < tokens.size(); i++) {
            if (isCursorType(tokens, i) && ends.contains(tokens.get(i + 1).upper())) {
                return true;
            }
        }
        return false;
    }

    /** Whether the name at {@code index} is the type {@code refcursor}, by itself or as {@code pg_catalog}'s. */
    private static boolean isCursorType(List<Token> tokens, int index) {
        return "refcursor".equals(nameAt(tokens, index))
                && (!symbol(tokens, index - 1, ".") || "pg_catalog".equals(nameAt(tokens, index - 2)));
    }

    /** The index of the parenthesis closing the one at {@code open}, or the end when none does. */
    private static int closing(List<Token> tokens, int open) {
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            if (symbol(tokens, i, "(")) {
                depth++;
            } else if (symbol(tokens, i, ")")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return tokens.size();
    }

    private static boolean symbol(List<Token> tokens, int index, String text) {
        return index >= 0 && index < tokens.size() && tokens.get(index).type() == Type.SYMBOL
                && text.equals(tokens.get(index).text());
    }

    /** The name at {@code index}, as PostgreSQL folds it, or null when the token there is none. */
    private static String nameAt(List<Token> tokens, int index) {
        return isName(tokens, index) ? identifier(tokens.get(index)) : null;
    }

    private static Statement iamGrant(List<Token> tokens, boolean grant) {
        if (tokens.size() != 6 || tokens.get(5).type() != Type.STRING) {
            return null;
        }
        String preposition = word(tokens, 4);
        if (!(grant ? "TO" : "FROM").equals(preposition)) {
            return null;
        }
        Token role = tokens.get(3);
        String roleName = switch (role.type()) {
            case WORD -> role.folded();
            case QUOTED_IDENTIFIER -> role.value();
            default -> null;
        };
        if (roleName == null) {
            return null;
        }
        String call = "CALL sys.aws_iam_" + (grant ? "grant" : "revoke") + "("
                + PostgresWire.quoteLiteral(roleName) + ", " + PostgresWire.quoteLiteral(tokens.get(5).value()) + ")";
        return new Statement(call, grant ? "AWS IAM GRANT" : "AWS IAM REVOKE");
    }

    /**
     * {@code CREATE [UNIQUE] INDEX ASYNC [IF NOT EXISTS] [name] ON [ONLY] table ...}: the
     * statement without {@code ASYNC}, the index's name and its table, for
     * {@code sys.create_index_async}, which answers the job id DSQL answers.
     */
    private static Statement createIndexAsync(String text, List<Token> tokens, int asyncAt) {
        Token async = tokens.get(asyncAt);
        int base = tokens.get(0).start();
        String statement = text.substring(0, async.start() - base) + text.substring(async.end() - base);
        int at = asyncAt + 1;
        if ("IF".equals(word(tokens, at)) && "NOT".equals(word(tokens, at + 1)) && "EXISTS".equals(word(tokens, at + 2))) {
            at += 3;
        }
        String indexName = null;
        if (!"ON".equals(word(tokens, at)) && at < tokens.size()) {
            indexName = identifier(tokens.get(at));
            at++;
        }
        if (!"ON".equals(word(tokens, at))) {
            return new Statement(statement, null);
        }
        at++;
        if ("ONLY".equals(word(tokens, at))) {
            at++;
        }
        int tableStart = at;
        while (at < tokens.size() && !"(".equals(tokens.get(at).text()) && !"USING".equals(word(tokens, at))) {
            at++;
        }
        if (tableStart >= at) {
            return new Statement(statement, null);
        }
        String table = text.substring(tokens.get(tableStart).start() - base, tokens.get(at - 1).end() - base);
        String call = "SELECT job_id FROM sys.create_index_async(" + dollarQuoted(statement) + ", "
                + (indexName == null ? "NULL" : PostgresWire.quoteLiteral(indexName)) + ", "
                + PostgresWire.quoteLiteral(table) + ")";
        return new Statement(call, null);
    }

    /** The sequence's {@code CACHE}, read from the statement's tokens so comments and names do not count. */
    private static Statement sequenceCache(List<Token> tokens) {
        String cache = null;
        for (int i = 0; i + 1 < tokens.size() && cache == null; i++) {
            if ("CACHE".equals(word(tokens, i))) {
                boolean negative = "-".equals(tokens.get(i + 1).text());
                int at = negative ? i + 2 : i + 1;
                if (at < tokens.size() && tokens.get(at).type() == Type.NUMBER) {
                    cache = (negative ? "-" : "") + tokens.get(at).text();
                }
            }
        }
        if (cache == null) {
            return rejected("0A000", "CREATE SEQUENCE is not supported without an explicit cache size. please"
                    + " define CACHE greater than or equal to 65536 or equal to 1");
        }
        long size;
        try {
            size = Long.parseLong(cache);
        } catch (NumberFormatException e) {
            // Past a bigint, or not an integer: the database's own error is what DSQL answers too (measured).
            return null;
        }
        if (size != 1 && size < 65536) {
            return rejected("22023", "CACHE (" + size + ") must be greater than or equal to 65536 or equal to 1");
        }
        return null;
    }

    /** {@code ALTER TABLE ... ADD [COLUMN] name type <constraint>} and {@code ADD CONSTRAINT}. */
    private static Statement alterTableAdd(List<Token> tokens) {
        for (int i = 2; i < tokens.size(); i++) {
            if (!"ADD".equals(word(tokens, i))) {
                continue;
            }
            int at = i + 1;
            if (TABLE_CONSTRAINTS.contains(word(tokens, at))) {
                if (isNotValidConstraint(tokens, at)) {
                    continue;
                }
                return rejected("0A000", "unsupported ALTER TABLE ADD CONSTRAINT statement");
            }
            if ("COLUMN".equals(word(tokens, at))) {
                at++;
            }
            if ("IF".equals(word(tokens, at)) && "NOT".equals(word(tokens, at + 1))) {
                at += 3;
            }
            int depth = 0;
            for (int j = at + 1; j < tokens.size(); j++) {
                String text = tokens.get(j).text();
                if ("(".equals(text)) {
                    depth++;
                } else if (")".equals(text)) {
                    depth--;
                } else if (depth == 0 && ",".equals(text)) {
                    break;
                } else if (depth == 0 && tokens.get(j).type() == Type.WORD
                        && COLUMN_CONSTRAINTS.contains(tokens.get(j).upper())) {
                    return rejected("0A000", "ALTER TABLE ADD COLUMN with constraint not supported");
                }
            }
        }
        return null;
    }

    /**
     * {@code ADD [CONSTRAINT name] FOREIGN KEY ... NOT VALID} or {@code CHECK (...) NOT VALID} within its
     * own clause, which DSQL accepts (enforced for new writes, existing rows unchecked). Without
     * {@code NOT VALID} it is refused.
     */
    private static boolean isNotValidConstraint(List<Token> tokens, int constraintAt) {
        int at = constraintAt;
        if ("CONSTRAINT".equals(word(tokens, at))) {
            at += 2;
        }
        boolean foreignKey = "FOREIGN".equals(word(tokens, at)) && "KEY".equals(word(tokens, at + 1));
        if (!foreignKey && !"CHECK".equals(word(tokens, at))) {
            return false;
        }
        int depth = 0;
        for (int j = at; j < tokens.size(); j++) {
            String text = tokens.get(j).text();
            if ("(".equals(text)) {
                depth++;
            } else if (")".equals(text)) {
                depth--;
            } else if (depth == 0 && ",".equals(text)) {
                return false;
            } else if (depth == 0 && "NOT".equals(word(tokens, j)) && "VALID".equals(word(tokens, j + 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code ALTER TABLE ... VALIDATE CONSTRAINT}, which DSQL refuses. The {@code ALTER TABLE ASYNC name}
     * form is not refused here and reaches the database unchanged.
     */
    private static Statement alterTableValidate(List<Token> tokens) {
        if (isAsyncAlterTable(tokens)) {
            return null;
        }
        for (int i = 1; i < tokens.size(); i++) {
            if ("VALIDATE".equals(word(tokens, i)) && "CONSTRAINT".equals(word(tokens, i + 1))) {
                return rejected("0A000", "unsupported ALTER TABLE VALIDATE CONSTRAINT statement");
            }
        }
        return null;
    }

    /** The {@code ASYNC} keyword after {@code ALTER TABLE} and a table name, not a table named async. */
    private static boolean isAsyncAlterTable(List<Token> tokens) {
        return "ASYNC".equals(word(tokens, 2)) && !"VALIDATE".equals(word(tokens, 3));
    }

    /**
     * DSQL reserves the {@code dsql} prefix as PostgreSQL reserves an extension's (measured,
     * eu-west-1, 2026-10-20): setting or resetting a {@code dsql.} parameter, with {@code SET} or
     * {@code RESET} in any statement or with {@code set_config}, is {@code 42602}, and showing one
     * {@code 42704}, as for a parameter that does not exist. {@code set_config} of any other dotted
     * parameter named in the statement is not supported, though {@code SET} of one is.
     */
    private static Statement setting(List<Token> tokens, String first) {
        if ("SHOW".equals(first)) {
            String name = parameterName(tokens, 1);
            if (name.startsWith(RESERVED_PREFIX)) {
                return rejected("42704", "unrecognized configuration parameter \"" + name + "\"");
            }
        }
        for (int i = 0; i + 1 < tokens.size(); i++) {
            String word = word(tokens, i);
            if ("SET".equals(word) || "RESET".equals(word)) {
                int at = "SESSION".equals(word(tokens, i + 1)) || "LOCAL".equals(word(tokens, i + 1)) ? i + 2 : i + 1;
                String name = parameterName(tokens, at);
                if (name.startsWith(RESERVED_PREFIX)) {
                    return reservedPrefix(name);
                }
                if ("SET".equals(word) && ISOLATION_PARAMETERS.contains(name)) {
                    return notSupported(name);
                }
            }
            boolean setConfig = "SET_CONFIG".equals(word) || tokens.get(i).type() == Type.QUOTED_IDENTIFIER
                    && "set_config".equals(tokens.get(i).value());
            if (setConfig && i + 2 < tokens.size() && "(".equals(tokens.get(i + 1).text())
                    && tokens.get(i + 2).type() == Type.STRING) {
                String name = tokens.get(i + 2).value();
                if (name.startsWith(RESERVED_PREFIX)) {
                    return reservedPrefix(name);
                }
                if (name.contains(".") || ISOLATION_PARAMETERS.contains(name)) {
                    return notSupported(name);
                }
            }
        }
        return null;
    }

    /**
     * {@code DROP ROLE|USER|GROUP [IF EXISTS] name, ...}: the call that refuses a role an IAM role or
     * user is mapped to, as DSQL does (measured), and otherwise drops them as the caller.
     */
    private static Statement dropRoles(List<Token> tokens) {
        int at = 2;
        boolean ifExists = "IF".equals(word(tokens, at)) && "EXISTS".equals(word(tokens, at + 1));
        if (ifExists) {
            at += 2;
        }
        List<String> names = new ArrayList<>();
        for (int i = at; i < tokens.size(); i += 2) {
            Token name = tokens.get(i);
            // A role specifier PostgreSQL refuses here is left for PostgreSQL to refuse.
            boolean specifier = name.type() == Type.WORD && PrefixedRoleNames.SPECIFIERS.contains(name.folded());
            if (specifier || name.type() != Type.WORD && name.type() != Type.QUOTED_IDENTIFIER) {
                return null;
            }
            names.add(PostgresWire.quoteLiteral(identifier(name)));
            if (i + 1 < tokens.size() && !",".equals(tokens.get(i + 1).text())) {
                return null;
            }
        }
        // Names and commas alternate, so a list that ends in a comma is left for PostgreSQL to refuse.
        if (names.isEmpty() || (tokens.size() - at) % 2 == 0) {
            return null;
        }
        return new Statement("CALL sys.drop_roles(ARRAY[" + String.join(", ", names) + "]::text[], " + ifExists + ")",
                "DROP ROLE");
    }

    private static Statement notSupported(String parameter) {
        return rejected("0A000", "setting configuration parameter \"" + parameter + "\" not supported");
    }

    /**
     * A statement on roles, which DSQL counts as DDL (measured) though PostgreSQL fires no event
     * trigger for one: {@code CREATE} or {@code ALTER ROLE|USER|GROUP}, and {@code GRANT} or
     * {@code REVOKE} of a role, which names no object with {@code ON}. {@code sys.run_role_ddl}
     * counts it, then runs it as the caller, under PostgreSQL's command tag.
     */
    private static Statement roleDdl(String text, List<Token> tokens, String first, String second) {
        boolean createOrAlter = ("CREATE".equals(first) || "ALTER".equals(first)) && ROLE_KINDS.contains(second)
                && !"MAPPING".equals(word(tokens, 2));
        boolean grantOrRevoke = ("GRANT".equals(first) || "REVOKE".equals(first)) && indexOfWord(tokens, "ON") < 0;
        if (!createOrAlter && !grantOrRevoke) {
            return null;
        }
        return new Statement("CALL sys.run_role_ddl(" + dollarQuoted(text) + ")", first + " ROLE");
    }

    private static Statement reservedPrefix(String name) {
        return new Statement(reject("42602", "invalid configuration parameter name \"" + name + "\"",
                "\"dsql\" is a reserved prefix."), null);
    }

    /** The parameter named from {@code at} on, its parts joined by dots, as PostgreSQL folds its case. */
    private static String parameterName(List<Token> tokens, int at) {
        StringBuilder name = new StringBuilder();
        for (int i = at; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == Type.WORD || token.type() == Type.QUOTED_IDENTIFIER) {
                name.append(identifier(token));
            } else if (".".equals(token.text()) && token.type() == Type.SYMBOL && name.length() > 0) {
                name.append('.');
                continue;
            } else {
                break;
            }
            if (i + 1 >= tokens.size() || !".".equals(tokens.get(i + 1).text())) {
                break;
            }
        }
        return name.toString();
    }

    private static Statement isolation(List<Token> tokens, String first, String second) {
        boolean setsCharacteristics = "SET".equals(first) && ("TRANSACTION".equals(second)
                || ("SESSION".equals(second) && "CHARACTERISTICS".equals(word(tokens, 2))));
        boolean begins = "BEGIN".equals(first) || ("START".equals(first) && "TRANSACTION".equals(second));
        if (setsCharacteristics || begins) {
            int level = indexOfWord(tokens, "LEVEL");
            if (level > 0 && "ISOLATION".equals(word(tokens, level - 1))) {
                String chosen = word(tokens, level + 1) + " " + word(tokens, level + 2);
                String name = switch (chosen) {
                    case "REPEATABLE READ" -> null;
                    case "READ COMMITTED", "READ UNCOMMITTED" -> chosen;
                    default -> word(tokens, level + 1);
                };
                if (name != null) {
                    return rejected("0A000", "Unsupported isolation level: " + name);
                }
            }
        }
        return null;
    }

    private static Statement lockingClause(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!"FOR".equals(word(tokens, i))) {
                continue;
            }
            String next = word(tokens, i + 1);
            if ("SHARE".equals(next) || ("NO".equals(next) && "KEY".equals(word(tokens, i + 2))
                    && "UPDATE".equals(word(tokens, i + 3)))) {
                return rejected("0A000", "locking clauses other than FOR UPDATE/FOR KEY SHARE are not supported");
            }
        }
        return null;
    }

    private static Statement rejected(String state, String message) {
        return new Statement(reject(state, message, null), null);
    }

    // ── Role names ────────────────────────────────────────────────────────────

    /**
     * The indexes of the tokens that name a role where the statement's grammar places one: role
     * DDL and the role lists of {@code GRANT} and {@code REVOKE}, ownership ({@code OWNER TO},
     * {@code REASSIGN} and {@code DROP OWNED}), {@code SET ROLE}, {@code SET SESSION AUTHORIZATION},
     * {@code CREATE SCHEMA ... AUTHORIZATION}, policies, default privileges, {@code DROP ROLE} and
     * {@code AWS IAM GRANT|REVOKE}. Specifiers are included; the caller leaves what
     * {@link RoleNames} keeps as it is.
     */
    private static Set<Integer> roleNamePositions(List<Token> tokens) {
        Set<Integer> at = new TreeSet<>();
        String first = word(tokens, 0);
        String second = word(tokens, 1);
        switch (first) {
            case "CREATE", "ALTER" -> {
                boolean alter = "ALTER".equals(first);
                if (ROLE_KINDS.contains(second) && !"MAPPING".equals(word(tokens, 2))) {
                    roleDdlNames(tokens, alter, at);
                } else if ("POLICY".equals(second)) {
                    policyRoles(tokens, at);
                } else if (!alter && "SCHEMA".equals(second)) {
                    for (int i = 2; i <= 6 && i < tokens.size(); i++) {
                        if ("AUTHORIZATION".equals(word(tokens, i))) {
                            addName(tokens, i + 1, at);
                            break;
                        }
                    }
                } else if (alter && "DEFAULT".equals(second) && "PRIVILEGES".equals(word(tokens, 2))) {
                    int i = 3;
                    if ("FOR".equals(word(tokens, i)) && ("ROLE".equals(word(tokens, i + 1))
                            || "USER".equals(word(tokens, i + 1)))) {
                        i = roleList(tokens, i + 2, false, at);
                    }
                    while (i < tokens.size() && !"GRANT".equals(word(tokens, i)) && !"REVOKE".equals(word(tokens, i))) {
                        i++;
                    }
                    grantRoles(tokens, i, at);
                }
                if (alter) {
                    for (int i = 2; i + 2 < tokens.size(); i++) {
                        // A column, constraint or attribute called owner, renamed, is not the OWNER TO clause.
                        boolean renamed = RENAME_TARGETS.contains(word(tokens, i - 1));
                        if (!renamed && "OWNER".equals(word(tokens, i)) && "TO".equals(word(tokens, i + 1))) {
                            addName(tokens, i + 2, at);
                        }
                    }
                }
            }
            case "GRANT", "REVOKE" -> grantRoles(tokens, 0, at);
            case "SET" -> setRole(tokens, at);
            case "DROP" -> {
                if (ROLE_KINDS.contains(second)) {
                    int i = 2;
                    if ("IF".equals(word(tokens, i)) && "EXISTS".equals(word(tokens, i + 1))) {
                        i += 2;
                    }
                    roleList(tokens, i, false, at);
                } else if ("OWNED".equals(second) && "BY".equals(word(tokens, 2))) {
                    roleList(tokens, 3, false, at);
                }
            }
            case "REASSIGN" -> {
                if ("OWNED".equals(second) && "BY".equals(word(tokens, 2))) {
                    int i = roleList(tokens, 3, false, at);
                    if ("TO".equals(word(tokens, i))) {
                        addName(tokens, i + 1, at);
                    }
                }
            }
            case "AWS" -> {
                String third = word(tokens, 2);
                if ("IAM".equals(second) && ("GRANT".equals(third) || "REVOKE".equals(third))) {
                    addName(tokens, 3, at);
                }
            }
            default -> {
            }
        }
        return at;
    }

    /**
     * {@code CREATE|ALTER ROLE|USER|GROUP name}: the role, the role lists of its options
     * ({@code IN ROLE}, {@code IN GROUP}, {@code ROLE}, {@code ADMIN}, {@code USER}) and a new name
     * after {@code RENAME TO}. What follows {@code SET} or {@code RESET} names a parameter, not a role.
     */
    private static void roleDdlNames(List<Token> tokens, boolean alter, Set<Integer> at) {
        if (!(alter && "ALL".equals(word(tokens, 2)))) {
            addName(tokens, 2, at);
        }
        int i = 3;
        while (i < tokens.size()) {
            String word = word(tokens, i);
            if ("SET".equals(word) || "RESET".equals(word)) {
                return;
            }
            if ("RENAME".equals(word) && "TO".equals(word(tokens, i + 1))) {
                addName(tokens, i + 2, at);
                return;
            }
            if ("IN".equals(word) && ("ROLE".equals(word(tokens, i + 1)) || "GROUP".equals(word(tokens, i + 1)))) {
                i = roleList(tokens, i + 2, false, at);
            } else if ("ROLE".equals(word) || "ADMIN".equals(word) || "USER".equals(word)) {
                i = roleList(tokens, i + 1, false, at);
            } else {
                i++;
            }
        }
    }

    /**
     * {@code GRANT} or {@code REVOKE} from {@code g}: of a role, the roles granted and the grantees,
     * after {@code ADMIN|INHERIT|SET OPTION FOR} in a {@code REVOKE}; of privileges {@code ON} an
     * object, the grantees; and the role after {@code GRANTED BY}.
     */
    private static void grantRoles(List<Token> tokens, int g, Set<Integer> at) {
        boolean grant = "GRANT".equals(word(tokens, g));
        if (!grant && !"REVOKE".equals(word(tokens, g))) {
            return;
        }
        String preposition = grant ? "TO" : "FROM";
        int on = -1;
        for (int i = g + 1; i < tokens.size() && on < 0; i++) {
            if ("ON".equals(word(tokens, i))) {
                on = i;
            }
        }
        Set<Integer> found = new TreeSet<>();
        int i;
        if (on < 0) {
            i = g + 1;
            if (!grant && ROLE_GRANT_OPTIONS.contains(word(tokens, i)) && "OPTION".equals(word(tokens, i + 1))
                    && "FOR".equals(word(tokens, i + 2))) {
                i += 3;
            }
            i = roleList(tokens, i, false, found);
        } else {
            i = on + 1;
            while (i < tokens.size() && !preposition.equals(word(tokens, i))) {
                i++;
            }
        }
        if (!preposition.equals(word(tokens, i))) {
            return;
        }
        i = roleList(tokens, i + 1, true, found);
        for (; i + 1 < tokens.size(); i++) {
            if ("GRANTED".equals(word(tokens, i)) && "BY".equals(word(tokens, i + 1))) {
                addName(tokens, i + 2, found);
                break;
            }
        }
        at.addAll(found);
    }

    /** {@code CREATE|ALTER POLICY name ON table ... TO role, ...}, but not {@code RENAME TO}. */
    private static void policyRoles(List<Token> tokens, Set<Integer> at) {
        for (int i = 3; i < tokens.size(); i++) {
            String word = word(tokens, i);
            if ("USING".equals(word) || "WITH".equals(word) || "RENAME".equals(word) || "(".equals(tokens.get(i).text())) {
                return;
            }
            if ("TO".equals(word)) {
                roleList(tokens, i + 1, false, at);
                return;
            }
        }
    }

    /**
     * {@code SET [SESSION|LOCAL] ROLE name} (or {@code TO} or {@code =} name) and
     * {@code SET [SESSION|LOCAL] SESSION AUTHORIZATION name}, where the name may also be a string
     * constant, written back as a quoted identifier. PostgreSQL takes a role named {@code none},
     * however it is written, for
     * {@code SET ROLE NONE}, so that one is left as it is.
     */
    private static void setRole(List<Token> tokens, Set<Integer> at) {
        int i = 1;
        String scope = word(tokens, i);
        if (("SESSION".equals(scope) || "LOCAL".equals(scope)) && !"AUTHORIZATION".equals(word(tokens, i + 1))) {
            i++;
        }
        if ("ROLE".equals(word(tokens, i))) {
            int value = i + 1;
            if ("TO".equals(word(tokens, value)) || value < tokens.size() && "=".equals(tokens.get(value).text())
                    && tokens.get(value).type() == Type.SYMBOL) {
                value++;
            }
            if (isNameOrString(tokens, value) && !"none".equals(settingValue(tokens.get(value)))) {
                at.add(value);
            }
        } else if ("SESSION".equals(word(tokens, i)) && "AUTHORIZATION".equals(word(tokens, i + 1))
                && isNameOrString(tokens, i + 2)) {
            at.add(i + 2);
        }
    }

    /**
     * The names from {@code from} on, separated by commas, each preceded by {@code GROUP} where
     * {@code grantees} allows it; the index after the list.
     */
    private static int roleList(List<Token> tokens, int from, boolean grantees, Set<Integer> at) {
        int i = from;
        while (i < tokens.size()) {
            if (grantees && "GROUP".equals(word(tokens, i))) {
                i++;
            }
            if (!isName(tokens, i)) {
                return i;
            }
            at.add(i);
            i++;
            Token next = i < tokens.size() ? tokens.get(i) : null;
            if (next == null || next.type() != Type.SYMBOL || !",".equals(next.text())) {
                return i;
            }
            i++;
        }
        return i;
    }

    private static void addName(List<Token> tokens, int index, Set<Integer> at) {
        if (isName(tokens, index)) {
            at.add(index);
        }
    }

    private static boolean isNameOrString(List<Token> tokens, int index) {
        return isName(tokens, index) || index >= 0 && index < tokens.size() && tokens.get(index).type() == Type.STRING;
    }

    /** The value a {@code SET} sees in a name or string constant. */
    private static String settingValue(Token token) {
        return token.type() == Type.STRING ? token.value() : identifier(token);
    }

    private static boolean isName(List<Token> tokens, int index) {
        if (index < 0 || index >= tokens.size()) {
            return false;
        }
        Type type = tokens.get(index).type();
        return type == Type.WORD || type == Type.QUOTED_IDENTIFIER;
    }

    /** {@code name} as an identifier: quoted when it was or when PostgreSQL would fold it otherwise. */
    private static String roleIdentifier(String name, boolean quoted) {
        if (!quoted && SIMPLE_IDENTIFIER.matcher(name).matches()) {
            return name;
        }
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    // ── Tokens ────────────────────────────────────────────────────────────────

    enum Type { WORD, QUOTED_IDENTIFIER, STRING, NUMBER, SYMBOL }

    /**
     * One token. {@code malformed} marks a {@code U&} identifier or string PostgreSQL refuses (a bad
     * escape, code point or {@code UESCAPE} character, or a missing closing quote), whose
     * {@code value} is only a best-effort decoding.
     */
    record Token(Type type, String text, String value, int start, int end, boolean malformed) {
        Token(Type type, String text, String value, int start, int end) {
            this(type, text, value, start, end, false);
        }

        String upper() {
            return text.toUpperCase(Locale.ROOT);
        }

        /**
         * The word as PostgreSQL folds an unquoted identifier in a UTF-8 database: only the ASCII
         * letters {@code A}-{@code Z} are lowered, so {@code Émile} stays {@code Émile}, the same
         * name as the quoted {@code "Émile"}.
         */
        String folded() {
            StringBuilder folded = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                folded.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
            }
            return folded.toString();
        }
    }

    static List<Token> tokenize(String sql) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            i = skipSpaceAndComments(sql, i);
            if (i >= n) {
                break;
            }
            char c = sql.charAt(i);
            if ((c == 'U' || c == 'u') && i + 2 < n && sql.charAt(i + 1) == '&'
                    && (sql.charAt(i + 2) == '"' || sql.charAt(i + 2) == '\'')) {
                i = unicodeEscaped(sql, i, tokens);
            } else if (c == '\'' || ((c == 'E' || c == 'e') && i + 1 < n && sql.charAt(i + 1) == '\'')) {
                boolean escapes = c != '\'';
                int start = i;
                i += escapes ? 2 : 1;
                StringBuilder value = new StringBuilder();
                while (i < n) {
                    char d = sql.charAt(i);
                    if (escapes && d == '\\' && i + 1 < n) {
                        value.append(sql.charAt(i + 1));
                        i += 2;
                    } else if (d == '\'' && i + 1 < n && sql.charAt(i + 1) == '\'') {
                        value.append('\'');
                        i += 2;
                    } else if (d == '\'') {
                        i++;
                        break;
                    } else {
                        value.append(d);
                        i++;
                    }
                }
                tokens.add(new Token(Type.STRING, sql.substring(start, i), value.toString(), start, i));
            } else if (c == '"') {
                int start = i++;
                StringBuilder value = new StringBuilder();
                while (i < n) {
                    char d = sql.charAt(i);
                    if (d == '"' && i + 1 < n && sql.charAt(i + 1) == '"') {
                        value.append('"');
                        i += 2;
                    } else if (d == '"') {
                        i++;
                        break;
                    } else {
                        value.append(d);
                        i++;
                    }
                }
                tokens.add(new Token(Type.QUOTED_IDENTIFIER, sql.substring(start, i), value.toString(), start, i));
            } else if (c == '$' && dollarTagEnd(sql, i) > 0) {
                int tagEnd = dollarTagEnd(sql, i);
                String tag = sql.substring(i, tagEnd);
                int close = sql.indexOf(tag, tagEnd);
                int end = close < 0 ? n : close + tag.length();
                String value = sql.substring(tagEnd, close < 0 ? n : close);
                tokens.add(new Token(Type.STRING, sql.substring(i, end), value, i, end));
                i = end;
            } else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                tokens.add(new Token(Type.WORD, sql.substring(start, i), null, start, i));
            } else if (Character.isDigit(c)) {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '.')) {
                    i++;
                }
                tokens.add(new Token(Type.NUMBER, sql.substring(start, i), null, start, i));
            } else {
                tokens.add(new Token(Type.SYMBOL, String.valueOf(c), null, i, i + 1));
                i++;
            }
        }
        return tokens;
    }

    /**
     * The {@code U&"..."} identifier or {@code U&'...'} string at {@code start}, with the
     * {@code UESCAPE 'c'} clause that may follow it, added to {@code tokens} as one token whose value
     * has its escapes decoded, as PostgreSQL decodes them: so {@code sys.U&"run\005frole\005fddl"}
     * names {@code sys.run_role_ddl}. A token PostgreSQL would refuse is marked malformed. The index
     * after the token.
     */
    private static int unicodeEscaped(String sql, int start, List<Token> tokens) {
        char quote = sql.charAt(start + 2);
        int i = start + 3;
        StringBuilder raw = new StringBuilder();
        boolean closed = false;
        while (i < sql.length()) {
            char d = sql.charAt(i);
            if (d == quote && i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                raw.append(quote);
                i += 2;
            } else if (d == quote) {
                i++;
                closed = true;
                break;
            } else {
                raw.append(d);
                i++;
            }
        }
        char escape = '\\';
        int clauseEnd = uescapeEnd(sql, i);
        if (clauseEnd > 0) {
            escape = sql.charAt(clauseEnd - 2);
            i = clauseEnd;
        }
        Unescaped decoded = unicodeUnescaped(raw.toString(), escape);
        Type type = quote == '"' ? Type.QUOTED_IDENTIFIER : Type.STRING;
        tokens.add(new Token(type, sql.substring(start, i), decoded.value(), start, i,
                !closed || decoded.malformed()));
        return i;
    }

    /** The index after a {@code UESCAPE 'c'} clause starting at or after {@code from}, or -1 if none does. */
    private static int uescapeEnd(String sql, int from) {
        int i = skipSpaceAndComments(sql, from);
        String keyword = "UESCAPE";
        if (!sql.regionMatches(true, i, keyword, 0, keyword.length())) {
            return -1;
        }
        i += keyword.length();
        if (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            return -1;
        }
        i = skipSpaceAndComments(sql, i);
        if (i + 2 < sql.length() && sql.charAt(i) == '\'' && sql.charAt(i + 1) != '\'' && sql.charAt(i + 2) == '\'') {
            return i + 3;
        }
        return -1;
    }

    private static int skipSpaceAndComments(String sql, int from) {
        int i = from;
        while (i < sql.length()) {
            if (Character.isWhitespace(sql.charAt(i))) {
                i++;
            } else if (sql.startsWith("--", i)) {
                // PostgreSQL ends the comment at either line break.
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            } else if (sql.startsWith("/*", i)) {
                int depth = 1;
                i += 2;
                while (i < sql.length() && depth > 0) {
                    if (sql.startsWith("/*", i)) {
                        depth++;
                        i += 2;
                    } else if (sql.startsWith("*/", i)) {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
            } else {
                return i;
            }
        }
        return i;
    }

    /** A {@code U&} body decoded, and whether PostgreSQL would refuse it. */
    record Unescaped(String value, boolean malformed) {
    }

    /**
     * {@code raw} with {@code escape} followed by four hex digits, or by {@code +} and six, read as
     * that code point, and a doubled {@code escape} as itself, as PostgreSQL decodes it. What
     * PostgreSQL refuses makes the result malformed: an escape character that is a hex digit,
     * {@code +}, a quote or white space; an escape followed by anything else; code point 0 or one
     * past U+10FFFF; and a UTF-16 surrogate not in a high-low pair. The value then keeps such an
     * escape as written, a best effort that only the guard against internal routine calls reads.
     */
    static Unescaped unicodeUnescaped(String raw, char escape) {
        boolean malformed = (escape < 128 && Character.digit(escape, 16) >= 0) || escape == '+' || escape == '\''
                || escape == '"' || Character.isWhitespace(escape);
        StringBuilder value = new StringBuilder(raw.length());
        int pendingHigh = -1;
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            int codePoint = -1;
            int length = 1;
            if (c == escape && i + 1 < raw.length() && raw.charAt(i + 1) == escape) {
                value.append(escape);
                i += 2;
                malformed |= pendingHigh >= 0;
                pendingHigh = -1;
                continue;
            } else if (c == escape && i + 1 < raw.length() && raw.charAt(i + 1) == '+') {
                codePoint = hexCodePoint(raw, i + 2, 6);
                length = 8;
            } else if (c == escape) {
                codePoint = hexCodePoint(raw, i + 1, 4);
                length = 5;
            } else {
                value.append(c);
                i++;
                malformed |= pendingHigh >= 0;
                pendingHigh = -1;
                continue;
            }
            if (codePoint <= 0) {
                malformed = true;
                value.append(c);
                i++;
                pendingHigh = -1;
                continue;
            }
            if (codePoint <= Character.MAX_VALUE && Character.isHighSurrogate((char) codePoint)) {
                malformed |= pendingHigh >= 0;
                pendingHigh = codePoint;
            } else if (codePoint <= Character.MAX_VALUE && Character.isLowSurrogate((char) codePoint)) {
                if (pendingHigh < 0) {
                    malformed = true;
                } else {
                    value.appendCodePoint(Character.toCodePoint((char) pendingHigh, (char) codePoint));
                }
                pendingHigh = -1;
            } else {
                malformed |= pendingHigh >= 0;
                pendingHigh = -1;
                value.appendCodePoint(codePoint);
            }
            i += length;
        }
        malformed |= pendingHigh >= 0;
        return new Unescaped(value.toString(), malformed);
    }

    /** The code point written as {@code digits} hex digits at {@code from}, or -1 if they are not that. */
    private static int hexCodePoint(String raw, int from, int digits) {
        if (from + digits > raw.length()) {
            return -1;
        }
        int codePoint = 0;
        for (int i = from; i < from + digits; i++) {
            char d = raw.charAt(i);
            int digit = d < 128 ? Character.digit(d, 16) : -1;
            if (digit < 0) {
                return -1;
            }
            codePoint = codePoint * 16 + digit;
        }
        return Character.isValidCodePoint(codePoint) ? codePoint : -1;
    }

    private static int dollarTagEnd(String sql, int at) {
        int i = at + 1;
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            if (i == at + 1 && Character.isDigit(sql.charAt(i))) {
                return -1;
            }
            i++;
        }
        return i < sql.length() && sql.charAt(i) == '$' ? i + 1 : -1;
    }

    static List<List<Token>> split(List<Token> tokens) {
        List<List<Token>> statements = new ArrayList<>();
        List<Token> current = new ArrayList<>();
        int depth = 0;
        for (Token token : tokens) {
            if ("(".equals(token.text()) && token.type() == Type.SYMBOL) {
                depth++;
            } else if (")".equals(token.text()) && token.type() == Type.SYMBOL) {
                depth = Math.max(0, depth - 1);
            }
            if (";".equals(token.text()) && token.type() == Type.SYMBOL && depth == 0) {
                statements.add(current);
                current = new ArrayList<>();
            } else {
                current.add(token);
            }
        }
        statements.add(current);
        return statements;
    }

    private static String word(List<Token> tokens, int index) {
        if (index < 0 || index >= tokens.size() || tokens.get(index).type() != Type.WORD) {
            return "";
        }
        return tokens.get(index).upper();
    }

    private static int indexOfWord(List<Token> tokens, String word) {
        for (int i = 0; i < tokens.size(); i++) {
            if (word.equals(word(tokens, i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean onlyWords(List<Token> tokens, int from, int to, Set<String> allowed) {
        for (int i = from; i < to; i++) {
            if (!allowed.contains(word(tokens, i))) {
                return false;
            }
        }
        return true;
    }

    private static String identifier(Token token) {
        return switch (token.type()) {
            case QUOTED_IDENTIFIER -> token.value();
            case WORD -> token.folded();
            default -> token.text();
        };
    }

    private static String dollarQuoted(String value) {
        String tag = "$dsql$";
        int n = 0;
        while (value.contains(tag)) {
            tag = "$dsql" + (++n) + "$";
        }
        return tag + value + tag;
    }
}
