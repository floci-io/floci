package io.floci.aws.services.pi;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PiDimensions {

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
    private static final List<String> SQL_DIMENSIONS = List.of(SQL_ID, "db.sql.db_id", STATEMENT);
    private static final Set<String> READ_ACTIONS =
            Set.of("GetResourceMetrics", "DescribeDimensionKeys", "GetDimensionKeyDetails");
    static final Map<String, List<String>> GROUPS = groups();

    private PiDimensions() {}

    private static Map<String, List<String>> groups() {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        groups.put("db", List.of("db.name"));
        groups.put("db.host", List.of("db.host.name"));
        groups.put(SQL, SQL_DIMENSIONS);
        groups.put(LOCK, List.of(LOCK_ID));
        groups.put(PLAN, List.of(PLAN_ID));
        groups.put("db.user", List.of("db.user.name"));
        groups.put("db.wait_event", List.of("db.wait_event.name", "db.wait_event.type"));
        groups.put("db.wait_event_type", List.of("db.wait_event_type.name"));
        return Collections.unmodifiableMap(groups);
    }

    public static Map<String, List<String>> conditions(String action, JsonNode request) {
        if (!READ_ACTIONS.contains(action) || request == null) {
            return Map.of();
        }
        Set<String> dimensions = new LinkedHashSet<>();
        switch (action) {
            case "GetResourceMetrics" -> request.path("MetricQueries").forEach(query -> {
                addGroup(dimensions, query.path("GroupBy"));
                dimensions.addAll(query.path("Filter").propertyNames());
            });
            case "DescribeDimensionKeys" -> {
                addGroup(dimensions, request.path("GroupBy"));
                addGroup(dimensions, request.path("PartitionBy"));
                dimensions.addAll(request.path("Filter").propertyNames());
            }
            case "GetDimensionKeyDetails" -> {
                String detail = DETAILS.get(request.path("Group").asString(""));
                if (detail != null) {
                    dimensions.add(detail);
                }
            }
            default -> throw new IllegalArgumentException(action);
        }
        return dimensions.isEmpty() ? Map.of() : Map.of("pi:Dimensions", List.copyOf(dimensions));
    }

    private static void addGroup(Set<String> dimensions, JsonNode group) {
        JsonNode names = group.path("Dimensions");
        if (names.isArray()) {
            names.forEach(name -> dimensions.add(name.asString()));
        } else {
            dimensions.addAll(GROUPS.getOrDefault(group.path("Group").asString(""), List.of()));
        }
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
            String id = digest(session.sql());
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

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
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
        return new AwsException("InvalidArgumentException", message, 400);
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
