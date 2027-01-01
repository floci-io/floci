package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What IAM answers a role's trust policy naming a principal it refuses, as
 * {@code tools/aws/fetch_iam_principal_refusals.py} vendors it into {@code aws/iam-principal-refusals.json} from AWS's
 * evaluation suite: by operation and principal type, the message naming the principal ("Invalid principal in policy:
 * \"AWS\":\"" followed by the ARN the document wrote) and the elements of the policy grammar's principal block the
 * suite's documents name it under, with the code and status botocore's IAM model gives the error.
 *
 * <p>Which principals a trust policy cannot name is {@code aws/iam-principal-types.json} ({@link StoredPolicyForm}),
 * from the IAM User Guide: a role or a user, as "If your Principal element in a role trust policy contains an ARN that
 * points to a specific IAM role, then that ARN transforms to the role's unique principal ID when you save the policy",
 * so one IAM does not hold has no id to transform to and the suite records it refused; and a user group, as "You
 * cannot identify a user group as a principal in a policy (such as a resource-based policy)".
 */
final class IamPrincipalRefusals {

    static final String RESOURCE_NAME = "aws/iam-principal-refusals.json";
    private static final String PLACEHOLDER = "{principal}";

    /**
     * One refusal: the code and status, the message by operation and principal type, and by operation the elements
     * the suite's documents name the principals it refuses under.
     */
    private record Refusal(String code, int status, Map<String, Map<String, String>> messages,
                           Map<String, Set<String>> elements) {
    }

    private static final class Holder {
        static final List<Refusal> REFUSALS = VendoredResources.read(RESOURCE_NAME, "IAM principal refusals",
                IamPrincipalRefusals::refusals);
    }

    private IamPrincipalRefusals() {
    }

    private static List<Refusal> refusals(InputStream input) throws IOException {
        JsonNode read = JacksonConfig.jsonMapper().readTree(input);
        List<Refusal> refusals = new ArrayList<>();
        for (Map.Entry<String, JsonNode> refusal : read.path("refusals").properties()) {
            JsonNode status = refusal.getValue().path("status");
            Map<String, Map<String, String>> messages = new HashMap<>();
            Map<String, Set<String>> elements = new HashMap<>();
            for (Map.Entry<String, JsonNode> operation : refusal.getValue().path("messages").properties()) {
                Map<String, String> byKind = new HashMap<>();
                Set<String> named = new HashSet<>();
                for (Map.Entry<String, JsonNode> kind : operation.getValue().properties()) {
                    String message = JsonNodes.asText(kind.getValue().path("message"), null);
                    List<String> under = JsonNodes.strings(kind.getValue().path("elements"));
                    if (message == null || !message.contains(PLACEHOLDER) || under.isEmpty()) {
                        throw new IllegalStateException("Malformed principal refusal: " + kind);
                    }
                    byKind.put(kind.getKey(), message);
                    named.addAll(under);
                }
                messages.put(operation.getKey(), Map.copyOf(byKind));
                elements.put(operation.getKey(), Set.copyOf(named));
            }
            if (!status.isInt() || messages.isEmpty()) {
                throw new IllegalStateException("Malformed principal refusal: " + refusal);
            }
            refusals.add(new Refusal(refusal.getKey(), status.intValue(), Map.copyOf(messages), Map.copyOf(elements)));
        }
        if (refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " records no refusal of a principal");
        }
        return List.copyOf(refusals);
    }

    /**
     * Refuses the trust policy {@code document} that {@code operation} writes when an element the suite records the
     * operation's refusals under names a principal a trust policy cannot name: a user group, or a role or user
     * {@code held} says IAM does not hold under that ARN. The first such principal in document order is the one named,
     * under the type the document gives it, where the suite records the operation's answer for that type; a principal
     * of a type it records none for is not refused. A document that is not JSON is left to what reads it as a policy.
     */
    static void checkTrustPolicy(String operation, String document, Predicate<String> held) {
        if (document == null) {
            return;
        }
        JsonNode root;
        try {
            root = JacksonConfig.jsonMapper().readTree(document);
        } catch (JacksonException e) {
            return;
        }
        Set<String> elements = elements(operation);
        JsonNode statements = root.path(StoredPolicyForm.blockElement("statement"));
        for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
            for (String element : StoredPolicyForm.blockElements("principal")) {
                if (!elements.contains(element)) {
                    continue;
                }
                for (Map.Entry<String, JsonNode> kind : statement.path(element).properties()) {
                    for (String principal : JsonNodes.strings(kind.getValue())) {
                        boolean refused = StoredPolicyForm.neverPrincipal(principal)
                                || StoredPolicyForm.resolvedOnSave(principal) && !held.test(principal);
                        if (refused) {
                            refusal(operation, kind.getKey(), principal);
                        }
                    }
                }
            }
        }
    }

    /** The elements the suite records refusals of {@code operation} under, of every code. */
    private static Set<String> elements(String operation) {
        Set<String> elements = new HashSet<>();
        for (Refusal refusal : Holder.REFUSALS) {
            elements.addAll(refusal.elements().getOrDefault(operation, Set.of()));
        }
        return elements;
    }

    private static void refusal(String operation, String kind, String principal) {
        List<Refusal> answering = Holder.REFUSALS.stream()
                .filter(refusal -> refusal.messages().getOrDefault(operation, Map.of()).containsKey(kind))
                .toList();
        if (answering.size() > 1) {
            throw new IllegalStateException(RESOURCE_NAME + " records two refusals of " + operation
                    + " naming a principal of type " + kind);
        }
        for (Refusal refusal : answering) {
            throw new AwsException(refusal.code(),
                    refusal.messages().get(operation).get(kind).replace(PLACEHOLDER, principal), refusal.status());
        }
    }
}
