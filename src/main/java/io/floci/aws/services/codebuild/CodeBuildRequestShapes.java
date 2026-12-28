package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Checks the webhook, resource policy, build deletion, cache and visibility requests against the constraints generated
 * by {@code tools/aws/regen_codebuild_constraint_shapes.py}.
 */
final class CodeBuildRequestShapes {

    static final String INVALID_INPUT = "InvalidInputException";

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/codebuild-request-constraints.json", "CodeBuild request constraints",
            RequestConstraintCheck.standardMessages(INVALID_INPUT));

    private CodeBuildRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        List<String> violations = CHECK.violations(operation, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(INVALID_INPUT, violations);
        }
    }
}
