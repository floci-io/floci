package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AccessDeniedModel;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.Response;

/** Glue's Iceberg REST endpoint answers a request IAM refuses in the Iceberg {@code ErrorModel}. */
@ApplicationScoped
public class GlueIcebergAccessDenied implements AccessDeniedModel {

    private final IcebergRestExceptionMapper mapper = new IcebergRestExceptionMapper();

    @Override
    public Response accessDenied(String message) {
        return mapper.toResponse(IcebergRestException.accessDenied(message));
    }
}
