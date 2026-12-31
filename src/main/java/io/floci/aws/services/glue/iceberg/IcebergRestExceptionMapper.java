package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.ProtocolErrorResponses;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Answers an Iceberg REST catalog error with the specification's {@code ErrorModel}, not the AWS JSON envelope. */
@Provider
public final class IcebergRestExceptionMapper implements ExceptionMapper<IcebergRestException> {

    @Override
    public Response toResponse(IcebergRestException exception) {
        return ProtocolErrorResponses.wrappedJson("error", exception.type(), exception.getMessage(), exception.code());
    }
}
