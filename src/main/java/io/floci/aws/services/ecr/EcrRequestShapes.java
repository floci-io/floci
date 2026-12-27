package io.floci.aws.services.ecr;

import io.floci.aws.core.common.RequestConstraintCheck;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.StringNode;

/**
 * Checks an ECR request against the constraints vendored in {@code aws/ecr-request-shapes.json} by
 * {@code tools/aws/regen_ecr_shapes.py}. A violation is {@code InvalidParameterException} in ECR's
 * form, {@code Invalid parameter at '<member>' failed to satisfy constraint: '<rule>'}, with the
 * member's path from the request's top level.
 */
final class EcrRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/ecr-request-shapes.json", "ECR request shapes",
            RequestConstraintCheck.standardMessages("InvalidParameterException"));

    private EcrRequestShapes() {
    }

    static void checkCreateTagMutability(JsonNode request) {
        if (request.hasNonNull("imageTagMutability")) {
            CHECK.checkMember("CreateRepository", "imageTagMutability", request.get("imageTagMutability"));
        }
        if (request.hasNonNull("imageTagMutabilityExclusionFilters")) {
            checkFilters(request.get("imageTagMutabilityExclusionFilters"));
        }
    }

    static void checkFilters(JsonNode filters) {
        CHECK.checkMember("CreateRepository", "imageTagMutabilityExclusionFilters", filters);
    }

    static void checkMutability(String mode) {
        CHECK.checkMember("PutImageTagMutability", "imageTagMutability", StringNode.valueOf(mode));
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }
}
