package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsErrorResponse;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/**
 * Writes a {@link CliThrottlingException} with the same status and body as {@code AwsExceptionMapper}
 * gives any other {@code AwsException}, plus the command's delay in two headers: {@code Retry-After}
 * in seconds (RFC 6585, read by the AWS SDK for JavaScript v3) and {@code x-amz-retry-after} in
 * milliseconds (the only one botocore and the other AWS SDKs read). JAX-RS picks this mapper over the
 * generic one because it names the more specific type.
 */
@Provider
public final class CliThrottlingExceptionMapper implements ExceptionMapper<CliThrottlingException> {

    static final String X_AMZ_RETRY_AFTER = "x-amz-retry-after";

    @Override
    public Response toResponse(CliThrottlingException exception) {
        int seconds = exception.retryAfterSeconds();
        return Response.status(exception.getHttpStatus())
                .type(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.RETRY_AFTER, Integer.toString(seconds))
                // long arithmetic: Integer.MAX_VALUE seconds is more milliseconds than an int holds.
                .header(X_AMZ_RETRY_AFTER, Long.toString(seconds * 1000L))
                .entity(new AwsErrorResponse(exception.jsonType(), exception.getMessage()))
                .build();
    }
}
