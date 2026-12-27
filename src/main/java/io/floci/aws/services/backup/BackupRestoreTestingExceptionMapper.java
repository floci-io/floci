package io.floci.aws.services.backup;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Writes a {@link BackupRestoreTestingException} as AWS does: the error type in {@code X-Amzn-ErrorType}, AWS's body. */
@Provider
public final class BackupRestoreTestingExceptionMapper implements ExceptionMapper<BackupRestoreTestingException> {

    private final ObjectMapper objectMapper;

    @Inject
    public BackupRestoreTestingExceptionMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Response toResponse(BackupRestoreTestingException exception) {
        ObjectNode body = objectMapper.createObjectNode();
        if (exception.code() == null) {
            body.putNull("Context");
        } else {
            body.put("Code", exception.code());
        }
        body.put("Message", exception.getMessage());
        return Response.status(exception.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .header("X-Amzn-Errortype", exception.getErrorCode())
                .entity(body)
                .build();
    }
}
