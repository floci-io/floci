package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The source keys a service sets beside the global ones when it publishes to an SNS topic, read from the table
 * {@code tools/aws/regen_sns_publisher_keys.py} generates from the Amazon SNS developer guide: each key, the global key
 * whose value it holds, and the principals the guide's policy statements grant under it, each with the namespaces of
 * the actions granted. The guide says these keys hold "the 12-digit AWS account ID on whose behalf the service is
 * publishing data", and grants {@code ses.amazonaws.com} {@code sns:Publish} under {@code aws:SourceOwner}.
 */
final class SnsPublisherKeys {

    /** A key, the global key whose value it holds, and the principals granted under it with their namespaces. */
    record Key(String name, String valueOf, Map<String, Set<String>> principals) {}

    private static final List<Key> KEYS = VendoredResources.read(
            "aws/sns-publisher-keys.json", "SNS publisher keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("keys").isObject() || document.path("keys").isEmpty()) {
                    throw new IllegalStateException("Malformed SNS publisher key table");
                }
                List<Key> keys = new ArrayList<>();
                for (Map.Entry<String, JsonNode> key : document.path("keys").properties()) {
                    String valueOf = key.getValue().path("valueOf").asString("");
                    JsonNode granted = key.getValue().path("principals");
                    if (valueOf.isEmpty() || !granted.isObject() || granted.isEmpty()) {
                        throw new IllegalStateException("Malformed SNS publisher key table: " + key.getKey()
                                + " gives no key it holds the value of, or no principal");
                    }
                    Map<String, Set<String>> principals = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonNode> principal : granted.properties()) {
                        Set<String> namespaces = new LinkedHashSet<>();
                        principal.getValue().forEach(namespace -> namespaces.add(namespace.asString("")));
                        principals.put(ServicePrincipals.canonical(principal.getKey()),
                                Collections.unmodifiableSet(namespaces));
                    }
                    keys.add(new Key(key.getKey(), valueOf, Collections.unmodifiableMap(principals)));
                }
                return List.copyOf(keys);
            });

    private SnsPublisherKeys() {}

    /**
     * Adds to {@code conditions} each key the guide grants {@code servicePrincipal}, in any partition's form, under,
     * on a resource of a namespace it is granted, holding the value {@code conditions} gives the key it holds the
     * value of; none when that key has no value.
     */
    static void put(Map<String, List<String>> conditions, String servicePrincipal, String resourceArn) {
        String principal = ServicePrincipals.canonical(servicePrincipal);
        for (Key key : KEYS) {
            Set<String> namespaces = key.principals().getOrDefault(principal, Set.of());
            List<String> value = IamConditionContextResolver.conditionValues(conditions, key.valueOf());
            if (!value.isEmpty()
                    && namespaces.stream().anyMatch(namespace -> AwsArnUtils.isArnFor(resourceArn, namespace))) {
                conditions.put(key.name(), value);
            }
        }
    }
}
