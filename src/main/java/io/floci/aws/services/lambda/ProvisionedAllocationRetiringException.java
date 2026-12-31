package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;

/**
 * Put refused because the environments of the allocation it replaces are still stopping. The
 * conflict clears on its own once they are gone, so a caller may retry.
 */
public final class ProvisionedAllocationRetiringException extends AwsException {

    public ProvisionedAllocationRetiringException() {
        super("ResourceConflictException", "The previous provisioned allocation is still being removed", 409);
    }
}
