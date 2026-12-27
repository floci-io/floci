package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.RequestConstraintCheck;
import tools.jackson.databind.JsonNode;

/** Checks Service Quotas requests against the constraints of {@code tools/aws/regen_servicequotas_shapes.py}. */
final class ServiceQuotasRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/servicequotas-request-shapes.json", "Service Quotas request shapes",
            RequestConstraintCheck.standardMessages("IllegalArgumentException"));

    private ServiceQuotasRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }
}
