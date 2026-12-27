package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The unique id a bucket or access point policy keeps each role or user it names by, the S3 User Guide naming "S3
 * resource-based policies (bucket policies and access point policies)". The IAM User Guide says such an ARN "transforms
 * to the role's unique principal ID when you save the policy", that it is shown by "a reverse transformation back to
 * the role ARN", and that once the principal is deleted "The policy no longer applies, even if you recreate the role"
 * and "the principal ID appears in resource-based policies because AWS can no longer map it back to a valid ARN", as
 * AWS's evaluation suite records {@code GetBucketPolicy} answering for a deleted user. A user renamed is mapped back to
 * its new ARN, the guide saying "resource-based policies in Amazon S3 are automatically updated to use the new name and
 * path".
 */
final class S3PolicyPrincipalIds {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private S3PolicyPrincipalIds() {
    }

    /**
     * The unique id {@code idOf} gives each principal of the {@code AWS} type a {@code Principal} element of
     * {@code policy} names that IAM resolves when the policy is saved ({@link StoredPolicyForm#resolvedOnSave}), by
     * its ARN; empty for a policy that is not JSON.
     */
    static Map<String, String> kept(String policy, Function<String, Optional<String>> idOf) {
        Map<String, String> kept = new HashMap<>();
        Optional<JsonNode> document = read(policy);
        if (document.isEmpty()) {
            return kept;
        }
        for (Named named : awsPrincipals(document.get())) {
            String arn = named.arn();
            if (StoredPolicyForm.resolvedOnSave(arn)) {
                idOf.apply(arn).ifPresent(id -> kept.put(arn, id));
            }
        }
        return kept;
    }

    /**
     * {@code policy} as it is shown and evaluated: each principal {@code kept} gives an id written as the ARN
     * {@code heldArn} gives that id from the ARN it was kept by, a user renamed since shown under its new name and
     * path, or as the id itself when {@code heldArn} gives none, the principal deleted; {@code policy} itself when each
     * is still held under the ARN it was kept by.
     */
    static String shown(String policy, Map<String, String> kept,
                        BiFunction<String, String, Optional<String>> heldArn) {
        if (policy == null || kept == null || kept.isEmpty()) {
            return policy;
        }
        Map<String, String> rewritten = new HashMap<>();
        kept.forEach((arn, id) -> {
            String shownAs = heldArn.apply(arn, id).orElse(id);
            if (!shownAs.equals(arn)) {
                rewritten.put(arn, shownAs);
            }
        });
        if (rewritten.isEmpty()) {
            return policy;
        }
        Optional<JsonNode> document = read(policy);
        if (document.isEmpty()) {
            return policy;
        }
        for (Named named : awsPrincipals(document.get())) {
            String shownAs = rewritten.get(named.arn());
            if (shownAs != null) {
                named.rewrite().accept(shownAs);
            }
        }
        return StoredPolicyForm.compact(MAPPER, document.get());
    }

    private static Optional<JsonNode> read(String policy) {
        if (policy == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(StoredPolicyForm.readerKeepingDecimalScale(MAPPER).readTree(policy));
        } catch (JacksonException ignored) {
            // A policy is checked as JSON before it is stored, so one that is not has nothing kept to show.
            return Optional.empty();
        }
    }

    private static List<JsonNode> statements(JsonNode document) {
        JsonNode statement = document.get("Statement");
        if (statement instanceof ArrayNode list) {
            List<JsonNode> statements = new ArrayList<>();
            list.forEach(statements::add);
            return statements;
        }
        return statement == null ? List.of() : List.of(statement);
    }

    /** A principal of the {@code AWS} type a {@code Principal} element names, and how to write another in its place. */
    private record Named(String arn, Consumer<String> rewrite) {
    }

    /** Each principal of the {@code AWS} type the {@code Principal} elements of {@code document} name, in order. */
    private static List<Named> awsPrincipals(JsonNode document) {
        List<Named> named = new ArrayList<>();
        for (JsonNode statement : statements(document)) {
            if (!(statement.get("Principal") instanceof ObjectNode principal)) {
                continue;
            }
            JsonNode aws = principal.get("AWS");
            if (aws instanceof StringNode value) {
                named.add(new Named(value.stringValue(), arn -> principal.put("AWS", arn)));
            } else if (aws instanceof ArrayNode list) {
                for (int index = 0; index < list.size(); index++) {
                    if (list.get(index) instanceof StringNode value) {
                        int at = index;
                        named.add(new Named(value.stringValue(), arn -> list.set(at, StringNode.valueOf(arn))));
                    }
                }
            }
        }
        return named;
    }
}
