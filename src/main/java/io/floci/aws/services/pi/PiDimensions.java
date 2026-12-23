package io.floci.aws.services.pi;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.core.common.Digests.sha256Hex;

final class PiDimensions {

    static final String INVALID_ARGUMENT = "InvalidArgumentException";
    static final String SQL = "db.sql";
    static final String SQL_ID = "db.sql.id";
    static final String STATEMENT = "db.sql.statement";
    static final String LOCK = "db.lock_snapshot";
    static final String LOCK_ID = "db.lock_snapshot.id";
    static final String LOCK_TREES = "db.lock_snapshot.lock_trees";
    static final String PLAN = "db.execution_plan";
    static final String PLAN_ID = "db.execution_plan.id";
    static final String RAW_PLAN = "db.execution_plan.raw_plan";
    static final Map<String, String> DETAILS = Map.of(SQL, STATEMENT, LOCK, LOCK_TREES, PLAN, RAW_PLAN);
    static final Map<String, List<String>> GROUPS = RequestResources.conditionValueGroups("pi");

    private PiDimensions() {
    }

    static Group group(JsonNode node) {
        String group = node.path("Group").asString("");
        List<String> available = GROUPS.get(group);
        if (!node.isObject() || available == null) {
            throw invalid("Unsupported dimension group: " + group);
        }
        List<String> names = available;
        if (node.hasNonNull("Dimensions")) {
            names = strings(node.path("Dimensions"), "Dimensions");
            if (!available.containsAll(names)) {
                throw invalid("Dimensions must belong to " + group);
            }
        }
        int limit = PiService.integer(node, "Limit", 10, 1, 25);
        return new Group(names, limit);
    }

    static Map<String, String> filter(JsonNode node) {
        Map<String, String> filters = new LinkedHashMap<>();
        if (!node.isMissingNode() && !node.isNull()) {
            if (!node.isObject()) {
                throw invalid("Filter must be an object");
            }
            node.properties().forEach(entry -> {
                if (!GROUPS.values().stream().anyMatch(names -> names.contains(entry.getKey()))
                        || !entry.getValue().isString()) {
                    throw invalid("Invalid filter dimension: " + entry.getKey());
                }
                filters.put(entry.getKey(), entry.getValue().asString());
            });
        }
        return filters;
    }

    static List<String> strings(JsonNode node, String field) {
        if (!node.isArray() || node.isEmpty()) {
            throw invalid(field + " must be a nonempty array of strings");
        }
        List<String> strings = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString() || item.asString().isBlank()) {
                throw invalid(field + " must contain only nonempty strings");
            }
            if (!strings.contains(item.asString())) {
                strings.add(item.asString());
            }
        }
        return strings;
    }

    static Map<String, String> values(Session session) {
        Map<String, String> dimensions = new LinkedHashMap<>();
        put(dimensions, "db.name", session.database());
        put(dimensions, "db.host.name", session.host());
        put(dimensions, "db.user.name", session.user());
        String waitType = session.waitEventType();
        String type = waitType == null ? "CPU" : waitType;
        dimensions.put("db.wait_event.name", waitName(session));
        dimensions.put("db.wait_event.type", type);
        dimensions.put("db.wait_event_type.name", type);
        if (session.sql() != null && !session.sql().isBlank()) {
            String id = sha256Hex(session.sql());
            dimensions.put(SQL_ID, id);
            dimensions.put("db.sql.db_id", session.queryId() == null ? "pi-" + id : session.queryId().toString());
            dimensions.put(STATEMENT, truncate(session.sql()));
        }
        return dimensions;
    }

    static String waitName(Session session) {
        String type = session.waitEventType() == null ? "CPU" : session.waitEventType();
        return session.waitEvent() == null ? type : type + ":" + session.waitEvent();
    }

    private static void put(Map<String, String> dimensions, String name, String value) {
        if (value != null && !value.isBlank()) {
            dimensions.put(name, value);
        }
    }

    private static String truncate(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 500) {
            return text;
        }
        int end = 500;
        while ((bytes[end] & 0xc0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    static AwsException invalid(String message) {
        return new AwsException(INVALID_ARGUMENT, message, 400);
    }

    record Group(List<String> dimensions, int limit) {
        Map<String, String> select(Map<String, String> values) {
            Map<String, String> key = new LinkedHashMap<>();
            for (String dimension : dimensions) {
                String value = values.get(dimension);
                if (value == null) {
                    return null;
                }
                key.put(dimension, value);
            }
            return key;
        }
    }
}
