package io.floci.aws.services.rds;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The event categories of each source type, as {@code DescribeEventCategories} lists them and an event subscription
 * may name them.
 *
 * <p>They are the categories of the "event categories and event messages" pages of the RDS and the Aurora user
 * guides, taken together, because a subscription does not say which engine its sources run. A category those pages
 * write with another one, such as {@code maintenance, serverless}, is two.
 */
final class RdsEventCategories {

    private static final Map<String, List<String>> BY_SOURCE_TYPE = bySourceType();
    /** A SourceType the model takes and the guides publish no categories for. */
    private static final String ZERO_ETL = "zero-etl";
    private static final Set<String> SOURCE_TYPES = withZeroEtl(BY_SOURCE_TYPE.keySet());

    private RdsEventCategories() {
    }

    /** The model's SourceType valid values. */
    static Set<String> sourceTypes() {
        return SOURCE_TYPES;
    }

    /**
     * The categories of each source type, in alphabetical order. {@code zero-etl} is left out because the guides
     * publish none for it, and the Aurora guide's DB shard group categories are left out because the subscription
     * operations do not take {@code db-shard-group} as a source type.
     */
    static Map<String, List<String>> all() {
        return BY_SOURCE_TYPE;
    }

    /**
     * Whether a subscription to {@code sourceType} may name {@code category}. With no source type it may name any
     * one's. The guides publish no category of a zero-ETL integration, so nothing is refused for one. The case is
     * ignored, because the API reference itself writes {@code Availability, Backup}.
     */
    static boolean accepts(String sourceType, String category) {
        if (sourceType == null || sourceType.isBlank()) {
            return BY_SOURCE_TYPE.values().stream().anyMatch(categories -> holds(categories, category));
        }
        List<String> categories = BY_SOURCE_TYPE.get(sourceType);
        return categories == null || holds(categories, category);
    }

    private static boolean holds(List<String> categories, String category) {
        return categories.stream().anyMatch(category::equalsIgnoreCase);
    }

    private static Set<String> withZeroEtl(Set<String> categorized) {
        Set<String> types = new LinkedHashSet<>(categorized);
        types.add(ZERO_ETL);
        return Collections.unmodifiableSet(types);
    }

    private static Map<String, List<String>> bySourceType() {
        Map<String, List<String>> categories = new LinkedHashMap<>();
        categories.put("db-instance", List.of("availability", "backtrack", "backup", "configuration change",
                "creation", "deletion", "failover", "failure", "global database", "low storage", "maintenance",
                "notification", "read replica", "recovery", "restoration", "security", "security patching",
                "serverless"));
        categories.put("db-cluster", List.of("configuration change", "creation", "deletion", "failover", "failure",
                "global failover", "maintenance", "notification", "read replica", "serverless"));
        categories.put("db-parameter-group", List.of("configuration change"));
        categories.put("db-security-group", List.of("configuration change", "failure"));
        categories.put("db-snapshot", List.of("backup", "creation", "deletion", "failure", "notification",
                "restoration"));
        categories.put("db-cluster-snapshot", List.of("backup", "failure", "notification"));
        categories.put("db-proxy", List.of("configuration change", "creation", "deletion", "failure"));
        categories.put("custom-engine-version", List.of("creation", "failure", "restoring"));
        categories.put("blue-green-deployment", List.of("creation", "deletion", "failure", "notification"));
        return Collections.unmodifiableMap(categories);
    }
}
