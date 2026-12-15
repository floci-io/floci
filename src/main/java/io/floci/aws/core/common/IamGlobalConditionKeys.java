package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Every AWS global condition key the IAM user guide describes, with what the guide says of when a request carries it
 * and what it takes its value from, generated from the guide's global condition keys page and its principal key values
 * table, the Athena ODBC driver's release notes and the pages of the services that serve a resource only in its own
 * Region by {@code tools/aws/regen_iam_global_condition_keys.py}: the keys always included in the request context, the
 * value each has for an anonymous request, the keys a call a service makes on a caller's behalf has redacted, the HTTP
 * header the caller provides each in that AWS names one for, the keys that take the requester's IP address, whether
 * the request was sent using TLS or the Region called, and each key's value on a call a service makes with forward
 * access sessions and on one the principal makes directly; and the {@code aws:PrincipalType} the principal key values
 * table gives each principal.
 */
public final class IamGlobalConditionKeys {

    private record Table(Set<String> always, Map<String, String> anonymousValues, Set<String> redactedOnServiceCalls,
                         Map<String, String> headers, Map<String, Set<String>> valueSources,
                         Map<String, String> forwardedCallValues, Map<String, String> directCallValues,
                         Map<String, String> principalTypes, Set<String> calledInResourceRegion) {}

    private static final String REQUESTER_ADDRESS = "requesterAddress";
    private static final String SENT_OVER_TLS = "sentOverTls";
    private static final String REGION_CALLED = "regionCalled";

    private static final Table TABLE = VendoredResources.read(
            "aws/iam-global-condition-keys.json", "IAM global condition keys", input -> {
                JsonNode root = JacksonConfig.jsonMapper().readTree(input);
                JsonNode keys = root.path("keys");
                if (!keys.isObject() || keys.isEmpty() || !root.path("principalTypes").isObject()
                        || !root.path("calledInResourceRegion").isArray()) {
                    throw new IllegalStateException("Malformed IAM global condition key table");
                }
                Set<String> always = new LinkedHashSet<>();
                Map<String, String> anonymousValues = new LinkedHashMap<>();
                Set<String> redacted = new LinkedHashSet<>();
                Map<String, String> headers = new LinkedHashMap<>();
                Map<String, Set<String>> valueSources = new LinkedHashMap<>();
                Map<String, String> forwardedCallValues = new LinkedHashMap<>();
                Map<String, String> directCallValues = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> key : keys.properties()) {
                    JsonNode entry = key.getValue();
                    if (entry.path("always").asBoolean(false)) {
                        always.add(key.getKey());
                    }
                    if (entry.hasNonNull("anonymousValue")) {
                        anonymousValues.put(key.getKey(), entry.get("anonymousValue").asString());
                    }
                    if (entry.path("redactedOnServiceCalls").asBoolean(false)) {
                        redacted.add(key.getKey());
                    }
                    if (entry.hasNonNull("header")) {
                        headers.put(key.getKey(), entry.get("header").asString());
                    }
                    if (entry.hasNonNull("valueFrom")) {
                        String source = entry.get("valueFrom").asString();
                        if (!Set.of(REQUESTER_ADDRESS, SENT_OVER_TLS, REGION_CALLED).contains(source)) {
                            throw new IllegalStateException("Malformed IAM global condition key table: " + key.getKey()
                                    + " takes its value from " + source);
                        }
                        valueSources.computeIfAbsent(source, ignored -> new LinkedHashSet<>()).add(key.getKey());
                    }
                    if (entry.hasNonNull("forwardedCallValue")) {
                        forwardedCallValues.put(key.getKey(), entry.get("forwardedCallValue").asString());
                    }
                    if (entry.hasNonNull("directCallValue")) {
                        directCallValues.put(key.getKey(), entry.get("directCallValue").asString());
                    }
                }
                Map<String, String> principalTypes = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> principal : root.get("principalTypes").properties()) {
                    principalTypes.put(principal.getKey(), principal.getValue().asString());
                }
                Set<String> calledInResourceRegion = new LinkedHashSet<>();
                for (JsonNode namespace : root.get("calledInResourceRegion")) {
                    calledInResourceRegion.add(namespace.asString());
                }
                Map<String, Set<String>> sources = new LinkedHashMap<>();
                valueSources.forEach((source, sourced) -> sources.put(source, Set.copyOf(sourced)));
                return new Table(Set.copyOf(always), Map.copyOf(anonymousValues), Set.copyOf(redacted),
                        Map.copyOf(headers), Map.copyOf(sources), Map.copyOf(forwardedCallValues),
                        Map.copyOf(directCallValues), Map.copyOf(principalTypes), Set.copyOf(calledInResourceRegion));
            });

    private IamGlobalConditionKeys() {}

    /** The keys the guide says are always included in the request context. */
    public static Set<String> always() {
        return TABLE.always();
    }

    /** Each key the guide gives a value for an anonymous request, with that value. */
    public static Map<String, String> anonymousValues() {
        return TABLE.anonymousValues();
    }

    /** Whether the guide says a call a service makes on a caller's behalf has {@code key} redacted. */
    public static boolean redactedOnServiceCalls(String key) {
        return TABLE.redactedOnServiceCalls().contains(key);
    }

    /** Each key AWS says the caller provides in an HTTP header it names, with that header. */
    public static Map<String, String> headers() {
        return TABLE.headers();
    }

    /** The keys the guide says take the requester's IP address. */
    public static Set<String> requesterAddressKeys() {
        return TABLE.valueSources().getOrDefault(REQUESTER_ADDRESS, Set.of());
    }

    /** The keys the guide says take whether the request was sent using TLS. */
    public static Set<String> sentOverTlsKeys() {
        return TABLE.valueSources().getOrDefault(SENT_OVER_TLS, Set.of());
    }

    /** The keys the guide says take the AWS Region that was called in the request. */
    public static Set<String> regionCalledKeys() {
        return TABLE.valueSources().getOrDefault(REGION_CALLED, Set.of());
    }

    /** Each key the guide gives a value on a call a service makes with forward access sessions, with that value. */
    public static Map<String, String> forwardedCallValues() {
        return TABLE.forwardedCallValues();
    }

    /** Each key the guide gives a value on a call the principal makes directly, with that value. */
    public static Map<String, String> directCallValues() {
        return TABLE.directCallValues();
    }

    /**
     * The {@code aws:PrincipalType} the principal key values table gives {@code principal}, named as its row names it.
     *
     * @throws IllegalStateException when the table has no row of that name
     */
    public static String principalType(String principal) {
        String type = TABLE.principalTypes().get(principal);
        if (type == null) {
            throw new IllegalStateException("The principal key values table has no row of " + principal);
        }
        return type;
    }

    /**
     * Whether the service {@code namespace} says it serves a resource only at the endpoint of the Region the resource
     * is in, so that the Region a request it serves was called in is its resource's.
     */
    public static boolean calledInResourceRegion(String namespace) {
        return TABLE.calledInResourceRegion().contains(namespace);
    }
}
