package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsException;

/** The errors that more than one class of the service answers. */
final class RolesAnywhereErrors {

    private RolesAnywhereErrors() {
    }

    static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    static AwsException denied(String message) {
        return new AwsException("AccessDeniedException", message, 403);
    }

    static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }
}
