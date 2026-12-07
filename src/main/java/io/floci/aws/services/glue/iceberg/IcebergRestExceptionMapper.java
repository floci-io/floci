package io.floci.aws.services.glue.iceberg;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.util.LinkedHashMap;
import java.util.Map;

/** Answers an Iceberg REST catalog error with the specification's {@code ErrorModel}, not the AWS JSON envelope. */
@Provider
public final class IcebergRestExceptionMapper implements ExceptionMapper<IcebergRestException> {

    @Override
    public Response toResponse(IcebergRestException exception) {
        return errorModel(exception.code(), exception.type(), exception.getMessage());
    }

    /** The specification's {@code ErrorModel} for an error of {@code type}, answered with {@code code} as its status. */
    public static Response errorModel(int code, String type, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", type);
        error.put("code", code);
        return Response.status(code)
                .type(MediaType.APPLICATION_JSON)
                .entity(Map.of("error", error))
                .build();
    }
}
