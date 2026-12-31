package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestConstraintCheck;
import tools.jackson.databind.JsonNode;

/** Request constraints vendored from botocore by regen_xray_shapes.py. */
final class XrayRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/xray-request-shapes.json", "X-Ray request shapes",
            new RequestConstraintCheck.StandardMessages("InvalidRequestException") {
                @Override
                public AwsException type(String path, String type) {
                    return new AwsException("SerializationException", path + " must be a " + type + ".", 400);
                }
            });

    private XrayRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }
}
