package io.floci.aws.services.rds.telemetry;

import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;

import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class PostgresActivity {

    // Querying a view can run functions as the collector. Its owner must already have the collector's privileges.
    private static final String EXTENSION_SCHEMA = """
            SELECT pg_catalog.quote_ident(n.nspname)
            FROM pg_catalog.pg_extension e
            JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace
            JOIN pg_catalog.pg_class v ON v.relnamespace = n.oid AND v.relname = 'pg_stat_statements'
            JOIN pg_catalog.pg_roles owner ON owner.oid = v.relowner
            JOIN pg_catalog.pg_depend d ON d.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
              AND d.objid = v.oid AND d.refclassid = 'pg_catalog.pg_extension'::pg_catalog.regclass
              AND d.refobjid = e.oid AND d.deptype = 'e'
            WHERE e.extname = 'pg_stat_statements'
              AND (owner.rolsuper OR owner.rolname = current_user)
              AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')
              AND pg_catalog.has_table_privilege(v.oid, 'SELECT')
              AND EXISTS (
                SELECT 1 FROM pg_catalog.pg_settings settings
                WHERE settings.name = 'shared_preload_libraries'
                  AND settings.setting ~ '(^|,)[[:space:]]*"?([^,]*/)?pg_stat_statements([.]so)?"?[[:space:]]*(,|$)'
              )
            """;
    private static final String ACTIVITY = """
            SELECT a.pid, a.datname, a.usename, pg_catalog.host(a.client_addr),
                   a.wait_event_type, a.wait_event, %s AS query_id,
                   pg_catalog.left(%s, 1024) AS normalized_sql, pg_catalog.left(a.query, 1024) AS query,
                   count(*) OVER () AS active_sessions,
                   CASE WHEN a.wait_event_type = 'Lock' THEN pg_catalog.pg_blocking_pids(a.pid) END
            FROM pg_catalog.pg_stat_activity a
            %s
            WHERE a.state = 'active' AND a.backend_type = 'client backend' AND a.pid <> pg_backend_pid()
            ORDER BY a.query_start, a.pid
            LIMIT 32
            """;
    private static final String STATEMENTS_JOIN = """
            LEFT JOIN %s.pg_stat_statements s
              ON s.queryid = a.query_id AND s.dbid = a.datid AND s.userid = a.usesysid AND s.toplevel
            """;
    private static final String WITHOUT_NORMALIZED_SQL = "NULL::text";
    private static final int QUERY_TIMEOUT_SECONDS = 2;

    private PostgresActivity() {}

    static PostgresLoadSample sample(Connection connection) throws SQLException {
        // pg_stat_activity gained query IDs in PostgreSQL 14.
        boolean queryIdsSupported = connection.getMetaData().getDatabaseMajorVersion() >= 14;
        String queryId = queryIdsSupported ? "a.query_id" : "NULL::bigint";
        String schema = queryIdsSupported ? extensionSchema(connection) : null;
        if (schema != null) {
            try {
                return read(connection, ACTIVITY.formatted(queryId, "s.query", STATEMENTS_JOIN.formatted(schema)));
            } catch (SQLException failure) {
                // A view can outlive shared_preload_libraries or be dropped during sampling.
                switch (failure.getSQLState()) {
                    case "55000", "42P01", "42703", "42501", "3F000" -> {
                        // Fall through to activity without the optional extension.
                    }
                    case null, default -> throw failure;
                }
            }
        }
        return read(connection, ACTIVITY.formatted(queryId, WITHOUT_NORMALIZED_SQL, ""));
    }

    private static String extensionSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rows = statement.executeQuery(EXTENSION_SCHEMA)) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private static PostgresLoadSample read(Connection connection, String query) throws SQLException {
        // The outer join preserves the sample timestamp even when the database is idle.
        String sql = "SELECT statement_timestamp(), activity.* FROM (SELECT 1) tick LEFT JOIN LATERAL ("
                + query + ") activity ON true";
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rows = statement.executeQuery(sql)) {
                return sampleRows(rows);
            }
        }
    }

    private static PostgresLoadSample sampleRows(ResultSet rows) throws SQLException {
        rows.next();
        Instant observedAt = rows.getObject(1, OffsetDateTime.class).toInstant();
        long activeSessions = rows.getLong(11);
        List<Session> sessions = new ArrayList<>();
        do {
            int pid = rows.getInt(2);
            if (!rows.wasNull()) {
                String normalizedSql = rows.getString(9);
                sessions.add(new Session(pid, rows.getString(3), rows.getString(4), rows.getString(5),
                        rows.getString(6), rows.getString(7), rows.getObject(8, Long.class),
                        normalizedSql == null ? rows.getString(10) : normalizedSql, normalizedSql != null,
                        blockers(rows.getArray(12))));
            }
        } while (rows.next());
        return new PostgresLoadSample(observedAt, activeSessions, sessions);
    }

    private static List<Integer> blockers(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        try {
            return Arrays.stream((Integer[]) array.getArray()).distinct().sorted().toList();
        } finally {
            array.free();
        }
    }
}
