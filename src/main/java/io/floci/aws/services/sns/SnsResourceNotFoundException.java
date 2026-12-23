package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;

/** The answer AWS gives a tag call on a topic that does not exist, whose name differs between Query and JSON. */
final class SnsResourceNotFoundException extends AwsException {

    SnsResourceNotFoundException() {
        super("ResourceNotFound", "Resource does not exist", 404);
    }

    @Override
    public String jsonType() {
        return "ResourceNotFoundException";
    }
}
