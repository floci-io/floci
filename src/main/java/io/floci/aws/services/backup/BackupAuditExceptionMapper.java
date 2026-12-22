package io.floci.aws.services.backup;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Writes a {@link BackupAuditException} as AWS does: the error type in {@code X-Amzn-ErrorType}, AWS's body. */
@Provider
public final class BackupAuditExceptionMapper implements ExceptionMapper<BackupAuditException> {

    private final ObjectMapper objectMapper;

    @Inject
    public BackupAuditExceptionMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Response toResponse(BackupAuditException exception) {
        ObjectNode body = objectMapper.createObjectNode();
        if (exception.namesAResource()) {
            body.putNull("Arn");
        }
        body.put("Code", exception.code());
        body.putNull("Context");
        if (exception.namesAResource()) {
            body.putNull("CreatorRequestId");
        }
        body.put("Message", exception.getMessage());
        body.putNull("Type");
        return Response.status(exception.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .header("X-Amzn-Errortype", exception.getErrorCode())
                .entity(body)
                .build();
    }
}
