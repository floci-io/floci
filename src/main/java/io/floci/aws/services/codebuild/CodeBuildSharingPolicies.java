package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.PolicyDocument;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a resource policy may share: a project or a report group, with the actions
 * {@code tools/aws/fetch_codebuild_sharing_actions.py} vendors from the CodeBuild user guide.
 */
final class CodeBuildSharingPolicies {

    static final String PROJECT = "project";
    static final String REPORT_GROUP = "report-group";

    private static final ObjectReader READER = JacksonConfig.jsonMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, Set<String>> SHAREABLE_ACTIONS = VendoredResources.read(
            "aws/codebuild-sharing-actions.json", "CodeBuild sharing actions",
            in -> byType(READER.readTree(in).path("actions")));

    private CodeBuildSharingPolicies() {
    }

    private static Map<String, Set<String>> byType(JsonNode actions) {
        Map<String, Set<String>> byType = new HashMap<>();
        actions.propertyStream().forEach(type -> byType.put(type.getKey(), type.getValue().valueStream()
                .map(CodeBuildSharingPolicies::normalized)
                .collect(Collectors.toUnmodifiableSet())));
        return Map.copyOf(byType);
    }

    /** The parts of {@code arn}, refused unless it names a resource a policy can share. */
    static AwsArnUtils.Arn requireShareable(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "codebuild")
                || !SHAREABLE_ACTIONS.containsKey(AwsArnUtils.parse(arn).resourceType())) {
            throw new AwsException(CodeBuildRequestShapes.INVALID_INPUT, "Resource ARN is invalid", 400);
        }
        return AwsArnUtils.parse(arn);
    }

    /** Refuses a policy that is no policy document or allows more than the resource's type can be shared with. */
    static void requireValid(String policy, String resourceType) {
        JsonNode document;
        try {
            document = READER.readTree(policy);
        } catch (JacksonException e) {
            throw unparsable();
        }
        List<JsonNode> statements = document != null && document.isObject()
                ? PolicyDocument.statementsOf(document) : List.of();
        if (statements.isEmpty()) {
            throw unparsable();
        }
        for (JsonNode statement : statements) {
            if (!statement.isObject() || !statement.has("Action") && !statement.has("NotAction")) {
                throw unparsable();
            }
            if (!allowsOnly(statement.path("Action"), SHAREABLE_ACTIONS.get(resourceType))) {
                throw new AwsException(CodeBuildRequestShapes.INVALID_INPUT, "Proposed policy was not valid: "
                        + "InvalidPolicy: Input policy containing action that is not allowed for resource type "
                        + "codebuild:" + (PROJECT.equals(resourceType) ? "Project" : "ReportGroup"), 400);
            }
        }
    }

    private static boolean allowsOnly(JsonNode action, Set<String> shareable) {
        return action.isArray()
                ? !action.isEmpty() && action.valueStream().map(CodeBuildSharingPolicies::normalized)
                        .allMatch(shareable::contains)
                : shareable.contains(normalized(action));
    }

    private static String normalized(JsonNode action) {
        return JsonNodes.asText(action).toLowerCase(Locale.ROOT);
    }

    private static AwsException unparsable() {
        return new AwsException(CodeBuildRequestShapes.INVALID_INPUT, "Problem parsing given policy", 400);
    }
}
