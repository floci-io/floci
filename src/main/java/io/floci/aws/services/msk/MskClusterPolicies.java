package io.floci.aws.services.msk;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonDocuments;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.msk.model.MskCluster;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * A cluster policy as PutClusterPolicy takes it. MSK keeps one of at most 20 KB (MSK developer guide, "Amazon MSK
 * resource-based policies"), and refuses a role ARN with a wildcard in it as a principal with "The cluster policy is
 * not valid" (Amazon Managed Service for Prometheus user guide, the Kafka exporter's cluster policy). No source gives
 * the text for a document that is no policy at all, which is refused with the same one, or for one too large. A
 * statement is one of a resource-based policy as the IAM User Guide's JSON policy elements give it: "The Effect element
 * is required", "Statements must include either an Action or NotAction element", and "You must use the Principal
 * element in resource-based policies".
 */
final class MskClusterPolicies {

    /** 20 KB, in the bytes of the document's UTF-8. */
    static final int MAX_BYTES = 20 * 1024;
    static final String NOT_VALID = "The cluster policy is not valid";
    /** The characters of a version after its first, as the guides print one: {@code K3T4TT2Z381HKD}. */
    private static final String VERSION_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int VERSION_LENGTH = 14;
    private static final List<String> EFFECTS = List.of("Allow", "Deny");

    private MskClusterPolicies() {
    }

    /**
     * Refuses a policy MSK would not keep for {@code cluster}, naming the member it refused: as {@link #check(String)},
     * and a statement reaching an action of a namespace the AMP user guide says the cluster's type does not accept in
     * its policy ("Serverless clusters do not accept cluster policies with kafka-cluster actions",
     * {@link IamAuthorizedActions#clusterPolicyRefusals}). Its message is Floci's own: no AWS source gives MSK's.
     */
    static void check(String policy, MskCluster cluster) {
        check(policy);
        List<IamAuthorizedActions.ClusterPolicyRefusal> refusals = IamAuthorizedActions.clusterPolicyRefusals(
                AwsArnUtils.parse(cluster.getClusterArn()).service());
        for (IamAuthorizedActions.ClusterPolicyRefusal refusal : refusals) {
            if (!refusal.value().equals(cluster.getClusterType())) {
                continue;
            }
            for (JsonNode statement : PolicyDocument.statementsOf(JacksonConfig.jsonMapper().readTree(policy))) {
                if (IamPolicyEvaluator.statementReachesNamespace(statement, refusal.namespace())) {
                    throw MskService.badRequest("policy", "A " + refusal.value() + " cluster does not accept a "
                            + "cluster policy with " + refusal.namespace() + " actions.");
                }
            }
        }
    }

    /** Refuses a policy MSK would not keep, naming the member it refused. */
    static void check(String policy) {
        if (policy == null) {
            throw MskService.badRequest("policy", "policy is required.");
        }
        if (policy.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw MskService.badRequest("policy", "policy must be at most 20 KB.");
        }
        if (!JsonDocuments.isObject(policy)) {
            throw MskService.badRequest("policy", NOT_VALID);
        }
        List<JsonNode> statements = PolicyDocument.statementsOf(JacksonConfig.jsonMapper().readTree(policy));
        if (statements.isEmpty() || !statements.stream().allMatch(MskClusterPolicies::isStatement)) {
            throw MskService.badRequest("policy", NOT_VALID);
        }
        for (JsonNode statement : statements) {
            if (awsPrincipals(statement.path("Principal")).stream().anyMatch(MskClusterPolicies::isWildcardRole)) {
                throw MskService.badRequest("policy", NOT_VALID);
            }
        }
    }

    /** A new version for a kept policy, in the form the guides print one. */
    static String newVersion() {
        SecureRandom random = new SecureRandom();
        StringBuilder version = new StringBuilder("K");
        while (version.length() < VERSION_LENGTH) {
            version.append(VERSION_CHARACTERS.charAt(random.nextInt(VERSION_CHARACTERS.length())));
        }
        return version.toString();
    }

    /** Whether a statement reads as one: an object with an effect, an action element and a principal element. */
    private static boolean isStatement(JsonNode statement) {
        JsonNode effect = statement.path("Effect");
        return statement.isObject() && effect.isString() && EFFECTS.contains(JsonNodes.asText(effect))
                && (statement.has("Action") || statement.has("NotAction"))
                && (statement.has("Principal") || statement.has("NotPrincipal"));
    }

    /** Whether a principal is the ARN of a role with a wildcard in it. */
    private static boolean isWildcardRole(String principal) {
        return principal.contains("*") && AwsArnUtils.isArn(principal)
                && AwsArnShapes.isIamRole(AwsArnUtils.parse(principal));
    }

    /** The AWS principals a statement names, one or a list of them. */
    private static List<String> awsPrincipals(JsonNode principal) {
        JsonNode aws = principal.path("AWS");
        List<String> named = new ArrayList<>();
        if (aws.isString()) {
            named.add(JsonNodes.asText(aws));
        } else if (aws.isArray()) {
            aws.forEach(value -> named.add(JsonNodes.asText(value, "")));
        }
        return named;
    }
}
