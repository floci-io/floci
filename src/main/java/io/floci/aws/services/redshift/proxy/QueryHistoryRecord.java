package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Completed, canceled, or failed query entry for {@code pg_catalog.sys_query_history}. */
record QueryHistoryRecord(int userId, long queryId, int sessionId, String databaseName, String username,
                          String queryType, String status, Instant startTime, Instant endTime, long elapsedMicros,
                          String errorMessage, long returnedRows, long returnedBytes, String queryText,
                          boolean serverless, String userQueryHash, String genericQueryHash, String queryUuid) {

    static final String STATUS_SUCCESS = "success";
    static final String STATUS_FAILED = "failed";
    static final String STATUS_CANCELED = "canceled";
    static final String SQLSTATE_QUERY_CANCELED = "57014";
    private static final int MAX_QUERY_TEXT_LENGTH = 4000;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 512;
    private static final int MAX_DATABASE_NAME_LENGTH = 128;
    private static final int MAX_USERNAME_LENGTH = 128;
    private static final Set<String> UNARY_PREFIX_KEYWORDS = Set.of(
            "select", "where", "and", "or", "not", "in", "is", "as", "by", "on", "set", "values",
            "case", "when", "then", "else", "between", "like", "ilike", "limit", "offset", "having",
            "union", "intersect", "except", "all", "distinct", "from", "into", "return", "using",
            "default", "over", "partition", "order", "group", "range", "rows", "preceding",
            "following", "cast", "interval", "similar", "to", "at", "time", "zone");
    private static final Pattern INLINE_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(aws_secret_access_key|aws_session_token|aws_access_key_id|master_symmetric_key|password|token)\\s*=\\s*[^\\s,;'\"]+");
    private static final Pattern QUOTED_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(password|credentials)\\s+'[^']*'");

    static QueryHistoryRecord of(int userId, long queryId, int sessionId, String databaseName, String username,
                                 String rawSql, String status, Instant startTime, Instant endTime,
                                 String errorMessage, long returnedRows, long returnedBytes, boolean serverless) {
        Instant started = startTime != null ? startTime : Instant.now();
        Instant ended = endTime != null ? endTime : Instant.now();
        long elapsedMicros = Math.max(0L, ChronoUnit.MICROS.between(started, ended));
        String sanitized = RedshiftAuditSql.sanitize(rawSql == null ? "" : rawSql);
        String queryText = CopyLoadError.limit(sanitized, MAX_QUERY_TEXT_LENGTH);
        String boundedError = sanitizeErrorMessage(errorMessage);
        return new QueryHistoryRecord(
                userId,
                queryId,
                sessionId,
                CopyLoadError.limit(databaseName == null ? "" : databaseName, MAX_DATABASE_NAME_LENGTH),
                CopyLoadError.limit(username == null ? "" : username, MAX_USERNAME_LENGTH),
                classifyQueryType(rawSql),
                status,
                started,
                ended,
                elapsedMicros,
                boundedError,
                Math.max(0L, returnedRows),
                Math.max(0L, returnedBytes),
                queryText,
                serverless,
                sha1Hex(queryText),
                sha1Hex(normalizeForGenericHash(sanitized)),
                UUID.randomUUID().toString());
    }

    static void recordCopyQuery(Consumer<QueryHistoryRecord> sink, CopyBackendSession backend, String rawSql,
                                String status, String errorMessage, Instant fallbackStart, boolean serverless) {
        if (sink == null || rawSql == null) {
            return;
        }
        CopyLoadError.Context ctx = backend != null ? backend.lastCopyContext() : null;
        int userId = ctx != null ? ctx.userId() : 0;
        int sessionId = ctx != null ? ctx.sessionId() : 0;
        long queryId = ctx != null ? ctx.queryId()
                : (backend != null ? backend.nextQueryId() : CopyLoadError.nextQueryId());
        Instant queryStart = ctx != null && ctx.started() != null ? ctx.started() : fallbackStart;
        String dbName = backend != null ? backend.databaseName() : null;
        String user = backend != null ? backend.username() : null;
        sink.accept(of(
                userId, queryId, sessionId, dbName, user, rawSql, status,
                queryStart, Instant.now(), errorMessage, 0L, 0L, serverless));
    }

    static String statusForError(String sqlState) {
        return SQLSTATE_QUERY_CANCELED.equals(sqlState) ? STATUS_CANCELED : STATUS_FAILED;
    }

    static String sanitizeErrorMessage(String errorMessage) {
        if (errorMessage == null || errorMessage.isEmpty()) {
            return null;
        }
        String sanitized = INLINE_SECRET_PATTERN.matcher(errorMessage).replaceAll("$1=[REDACTED]");
        sanitized = QUOTED_SECRET_PATTERN.matcher(sanitized).replaceAll("$1 '[REDACTED]'");
        sanitized = RedshiftAuditSql.sanitize(sanitized);
        return CopyLoadError.limit(sanitized, MAX_ERROR_MESSAGE_LENGTH);
    }

    static String classifyQueryType(String sql) {
        if (sql == null || sql.isBlank()) {
            return "OTHER";
        }
        List<RedshiftAuditSql.Token> tokens = RedshiftAuditSql.tokens(sql);
        if (tokens.isEmpty() || tokens.getFirst().kind() != RedshiftAuditSql.Kind.WORD) {
            return "OTHER";
        }
        String first = tokens.getFirst().text().toUpperCase(Locale.ROOT);
        return switch (first) {
            case "SELECT", "WITH", "VALUES", "TABLE" -> "SELECT";
            case "INSERT" -> "INSERT";
            case "UPDATE", "MERGE" -> "UPDATE";
            case "DELETE" -> "DELETE";
            case "COPY" -> "COPY";
            case "UNLOAD" -> "UNLOAD";
            case "CREATE" -> isCreateTableAs(tokens) ? "CTAS" : "DDL";
            case "ALTER", "DROP", "TRUNCATE", "GRANT", "REVOKE", "COMMENT" -> "DDL";
            case "ANALYZE", "VACUUM", "SET", "RESET", "SHOW", "EXPLAIN", "BEGIN", "COMMIT",
                 "ROLLBACK", "ABORT", "START", "END", "SAVEPOINT", "RELEASE", "PREPARE",
                 "EXECUTE", "DEALLOCATE", "DECLARE", "FETCH", "CLOSE", "LOCK", "CALL", "DO",
                 "REFRESH" -> "UTILITY";
            default -> "OTHER";
        };
    }

    private static boolean isCreateTableAs(List<RedshiftAuditSql.Token> tokens) {
        int tableIndex = -1;
        for (int i = 1; i < Math.min(tokens.size(), 5); i++) {
            RedshiftAuditSql.Token token = tokens.get(i);
            if (token.keyword("TABLE")) {
                tableIndex = i;
                break;
            }
            if (!token.keyword("TEMP") && !token.keyword("TEMPORARY") && !token.keyword("LOCAL")
                    && !token.keyword("GLOBAL") && !token.keyword("UNLOGGED")) {
                return false;
            }
        }
        if (tableIndex < 0) {
            return false;
        }
        int parenDepth = 0;
        for (int i = tableIndex + 1; i < tokens.size(); i++) {
            RedshiftAuditSql.Token token = tokens.get(i);
            if (token.kind() == RedshiftAuditSql.Kind.SYMBOL) {
                if ("(".equals(token.text())) {
                    parenDepth++;
                } else if (")".equals(token.text()) && parenDepth > 0) {
                    parenDepth--;
                }
            } else if (parenDepth == 0 && token.keyword("AS")) {
                return true;
            }
        }
        return false;
    }

    /** Extracts the primary message ({@code 'M'}) field from a PostgreSQL {@code ErrorResponse} payload. */
    static String extractErrorMessage(byte[] errorBody) {
        return extractErrorField(errorBody, (byte) 'M');
    }

    /** Extracts the SQLSTATE ({@code 'C'}) field from a PostgreSQL {@code ErrorResponse} payload. */
    static String extractSqlState(byte[] errorBody) {
        return extractErrorField(errorBody, (byte) 'C');
    }

    private static String extractErrorField(byte[] errorBody, byte targetField) {
        if (errorBody == null || errorBody.length == 0) {
            return null;
        }
        int index = 0;
        while (index < errorBody.length && errorBody[index] != 0) {
            byte fieldType = errorBody[index++];
            int end = index;
            while (end < errorBody.length && errorBody[end] != 0) {
                end++;
            }
            if (fieldType == targetField) {
                return new String(errorBody, index, end - index, StandardCharsets.UTF_8);
            }
            index = end + 1;
        }
        return null;
    }

    /**
     * Normalizes SQL by replacing string, numeric, and bind-parameter literals with {@code ?} while
     * preserving identifiers (including embedded digits and quoted identifiers) and binary operators.
     */
    static String normalizeForGenericHash(String sql) {
        if (sql == null || sql.isBlank()) {
            return "";
        }
        List<RedshiftAuditSql.Token> tokens = RedshiftAuditSql.tokens(sql);
        if (tokens.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(sql.length());
        boolean prevAllowsUnarySign = true;
        boolean prevWasStringLiteral = false;
        int i = 0;
        while (i < tokens.size()) {
            RedshiftAuditSql.Token token = tokens.get(i);
            RedshiftAuditSql.Kind kind = token.kind();
            if (kind == RedshiftAuditSql.Kind.STRING) {
                if (!prevWasStringLiteral) {
                    appendToken(out, "?");
                }
                prevAllowsUnarySign = false;
                prevWasStringLiteral = true;
                i++;
                continue;
            }
            prevWasStringLiteral = false;
            if (kind == RedshiftAuditSql.Kind.SYMBOL && ("+".equals(token.text()) || "-".equals(token.text()))
                    && prevAllowsUnarySign) {
                int numericEnd = consumeNumericLiteral(tokens, i + 1);
                if (numericEnd > i + 1) {
                    appendToken(out, "?");
                    prevAllowsUnarySign = false;
                    i = numericEnd;
                    continue;
                }
            }
            if (kind == RedshiftAuditSql.Kind.SYMBOL && "$".equals(token.text())
                    && i + 1 < tokens.size() && isAdjacent(token, tokens.get(i + 1))
                    && isAllAsciiDigits(tokens.get(i + 1))) {
                appendToken(out, "?");
                prevAllowsUnarySign = false;
                i += 2;
                continue;
            }
            int numericEnd = consumeNumericLiteral(tokens, i);
            if (numericEnd > i) {
                appendToken(out, "?");
                prevAllowsUnarySign = false;
                i = numericEnd;
                continue;
            }
            if (kind == RedshiftAuditSql.Kind.IDENTIFIER) {
                appendToken(out, token.text());
                prevAllowsUnarySign = false;
            } else if (kind == RedshiftAuditSql.Kind.WORD) {
                String lower = token.text().toLowerCase(Locale.ROOT);
                appendToken(out, lower);
                prevAllowsUnarySign = UNARY_PREFIX_KEYWORDS.contains(lower);
            } else {
                appendToken(out, token.text());
                prevAllowsUnarySign = kind == RedshiftAuditSql.Kind.SYMBOL
                        && !")".equals(token.text()) && !"]".equals(token.text());
            }
            i++;
        }
        return out.toString();
    }

    private static int consumeNumericLiteral(List<RedshiftAuditSql.Token> tokens, int start) {
        if (start >= tokens.size()) {
            return start;
        }
        RedshiftAuditSql.Token first = tokens.get(start);
        int next;
        if (startsWithAsciiDigit(first)) {
            next = start + 1;
            if (next < tokens.size() && isAdjacent(first, tokens.get(next))
                    && isDotSymbol(tokens.get(next))
                    && !(next + 1 < tokens.size() && isDotSymbol(tokens.get(next + 1)))) {
                RedshiftAuditSql.Token dot = tokens.get(next);
                next++;
                if (next < tokens.size() && isAdjacent(dot, tokens.get(next))
                        && startsWithAsciiDigit(tokens.get(next))) {
                    next++;
                }
            }
        } else if (isDotSymbol(first) && start + 1 < tokens.size()
                && isAdjacent(first, tokens.get(start + 1))
                && startsWithAsciiDigit(tokens.get(start + 1))) {
            next = start + 2;
        } else {
            return start;
        }
        RedshiftAuditSql.Token last = tokens.get(next - 1);
        if (last.kind() == RedshiftAuditSql.Kind.WORD && endsWithExponentMarker(last.text())
                && next + 1 < tokens.size()
                && isAdjacent(last, tokens.get(next))
                && isSignSymbol(tokens.get(next))
                && isAdjacent(tokens.get(next), tokens.get(next + 1))
                && startsWithAsciiDigit(tokens.get(next + 1))) {
            next += 2;
        }
        return next;
    }

    private static boolean isAdjacent(RedshiftAuditSql.Token left, RedshiftAuditSql.Token right) {
        return right.start() == left.end();
    }

    private static boolean startsWithAsciiDigit(RedshiftAuditSql.Token token) {
        if (token.kind() != RedshiftAuditSql.Kind.WORD || token.text().isEmpty()) {
            return false;
        }
        char first = token.text().charAt(0);
        return first >= '0' && first <= '9';
    }

    private static boolean isAllAsciiDigits(RedshiftAuditSql.Token token) {
        if (token.kind() != RedshiftAuditSql.Kind.WORD || token.text().isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.text().length(); i++) {
            char c = token.text().charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean endsWithExponentMarker(String word) {
        if (word.isEmpty()) {
            return false;
        }
        char last = word.charAt(word.length() - 1);
        if (last != 'e' && last != 'E') {
            return false;
        }
        return !word.startsWith("0x") && !word.startsWith("0X");
    }

    private static boolean isDotSymbol(RedshiftAuditSql.Token token) {
        return token.kind() == RedshiftAuditSql.Kind.SYMBOL && ".".equals(token.text());
    }

    private static boolean isSignSymbol(RedshiftAuditSql.Token token) {
        return token.kind() == RedshiftAuditSql.Kind.SYMBOL
                && ("+".equals(token.text()) || "-".equals(token.text()));
    }

    private static void appendToken(StringBuilder out, String text) {
        if (!out.isEmpty()) {
            out.append(' ');
        }
        out.append(text);
    }

    private static String sha1Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            return "";
        }
    }
}
