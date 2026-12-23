package io.floci.aws.services.rds.telemetry;

import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class PostgresPlans {

    private static final Logger LOG = Logger.getLogger(PostgresPlans.class);
    private static final DateTimeFormatter LOG_TIMESTAMP = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .appendPattern(" z").toFormatter(Locale.ROOT);
    private static final String LOG_TAIL = """
            SELECT pg_catalog.pg_read_binary_file(path, GREATEST(0, size - 262144), 262144, true)
            FROM pg_catalog.pg_current_logfile('jsonlog') AS log(path)
            CROSS JOIN LATERAL pg_catalog.pg_stat_file(path, true)
            WHERE path IS NOT NULL
            """;
    private static final String EXPLAIN_SOURCE = "explain_ExecutorEnd";
    private static final String EXPLAIN_FILE = "auto_explain.c";

    private PostgresPlans() {}

    static boolean hasJsonLog(Connection connection) throws SQLException {
        if (connection.getMetaData().getDatabaseMajorVersion() < 15) {
            return false;
        }
        String enabled = """
                SELECT pg_catalog.current_setting('logging_collector') = 'on'
                  AND 'jsonlog' = ANY (pg_catalog.regexp_split_to_array(
                    pg_catalog.current_setting('log_destination'), '[[:space:]]*,[[:space:]]*'))
                """;
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(2);
            try (ResultSet rows = statement.executeQuery(enabled)) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    static List<Plan> read(Connection connection, ObjectMapper mapper, Instant after, Instant through)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(2);
            try (ResultSet rows = statement.executeQuery(LOG_TAIL)) {
                return rows.next() ? parse(rows.getBytes(1), mapper, after, through) : List.of();
            }
        }
    }

    static List<Plan> parse(byte[] tail, ObjectMapper mapper, Instant after, Instant through) {
        if (tail == null) {
            return List.of();
        }
        String log = new String(tail, StandardCharsets.UTF_8);
        List<Plan> plans = new ArrayList<>();
        log.lines().filter(line -> line.contains(EXPLAIN_SOURCE) && line.contains(EXPLAIN_FILE)).forEach(line -> {
            try {
                Plan plan = parseLine(mapper.readTree(line), mapper, after, through);
                if (plan != null) {
                    plans.add(plan);
                }
            } catch (JacksonException | DateTimeParseException ignored) {
                // The bounded log tail can start in the middle of a JSON record.
                LOG.trace("Skipped an incomplete or malformed PostgreSQL plan record");
            }
        });
        return plans;
    }

    private static Plan parseLine(JsonNode log, ObjectMapper mapper, Instant after, Instant through) {
        if (!EXPLAIN_SOURCE.equals(log.path("func_name").asString(""))
                || !EXPLAIN_FILE.equals(log.path("file_name").asString(""))
                || !"client backend".equals(log.path("backend_type").asString(""))
                || "floci-postgres-telemetry".equals(log.path("application_name").asString(""))) {
            return null;
        }
        Instant loggedAt = ZonedDateTime.from(LOG_TIMESTAMP.parse(log.path("timestamp").asString(""))).toInstant();
        if (!loggedAt.isAfter(after) || loggedAt.isAfter(through)) {
            return null;
        }
        String message = log.path("message").asString("");
        int start = message.indexOf("\n{");
        if (!message.startsWith("duration: ") || start < 0) {
            return null;
        }
        if (!(mapper.readTree(message.substring(start + 1)) instanceof ObjectNode plan)) {
            return null;
        }
        String sql = plan.path("Query Text").asString("");
        String db = log.path("dbname").asString("");
        String user = log.path("user").asString("");
        int pid = log.path("pid").asInt();
        if (sql.isBlank() || !plan.path("Plan").isObject() || db.isBlank() || user.isBlank() || pid <= 0) {
            return null;
        }
        long queryId = log.path("query_id").asLong();
        plan.remove(List.of("Query Text", "Query Parameters"));
        return new Plan(loggedAt, pid, db, user, queryId == 0 ? null : queryId, sql, plan.toString());
    }
}
