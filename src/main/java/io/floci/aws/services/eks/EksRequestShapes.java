package io.floci.aws.services.eks;

import io.floci.aws.core.common.RequestShapeCheck;
import tools.jackson.databind.JsonNode;

/**
 * Rejects an EKS request body member of the wrong JSON type before the operation reads it, so a member the model
 * types as a boolean, such as {@code resourcesVpcConfig.endpointPublicAccess}, is never a number Floci would read
 * as {@code true} while the IAM condition key of the same member carries no value. The body shapes come from the
 * vendored {@code aws/eks-request-shapes.json}, generated from botocore's EKS model by
 * {@code tools/aws/regen_eks_shapes.py}, and are walked by {@link RequestShapeCheck}.
 *
 * <p>EKS's own wording has not been measured, so it answers with {@link RequestShapeCheck#UNMEASURED_WORDING}, and
 * only a boolean member's scalar is checked: a structure, list or map of the wrong kind is refused too, any other
 * scalar is left to the operation, as before.
 */
final class EksRequestShapes {

    static final String RESOURCE_NAME = "aws/eks-request-shapes.json";

    private static final RequestShapeCheck.Operations OPERATIONS = new RequestShapeCheck.Operations(RESOURCE_NAME,
            "EKS request shapes", RequestShapeCheck.UNMEASURED_WORDING);

    private EksRequestShapes() {
    }

    /** Checks an EKS request body against the body shape of {@code operation}. */
    static void check(String operation, JsonNode request) {
        OPERATIONS.check(operation, request);
    }
}
