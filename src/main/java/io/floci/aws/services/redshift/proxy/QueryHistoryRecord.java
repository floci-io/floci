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
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Completed, canceled, or failed query entry for {@code pg_catalog.sys_query_history}. */
record QueryHistoryRecord(int userId, long queryId, int sessionId, String databaseName, String username,
                          String queryType, String status, Instant startTime, Instant endTime, long elapsedMicros,
                          String errorMessage, long returnedRows, long returnedBytes, String queryText,
                          boolean serverless, String userQueryHash, String queryUuid) {

    static final String STATUS_SUCCESS = "success";
    static final String STATUS_FAILED = "failed";
    static final String STATUS_CANCELED = "canceled";
    static final String SQLSTATE_QUERY_CANCELED = "57014";
    private static final int MAX_QUERY_TEXT_LENGTH = 4000;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 512;
    private static final int MAX_DATABASE_NAME_LENGTH = 128;
    private static final int MAX_USERNAME_LENGTH = 128;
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
        long queryId = ctx != null ? ctx.queryId() : CopyLoadError.nextQueryId();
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
                 "EXECUTE", "DEALLOCATE", "DECLARE", "FETCH", "CLOSE", "LOCK", "CALL", "DO" -> "UTILITY";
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

    private static String sha1Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            return "";
        }
    }
}
