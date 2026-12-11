package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsExceptionMapper;
import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A throttling error with a delay keeps the body and status every other {@link AwsException} gets
 * and adds {@code Retry-After} in seconds and {@code x-amz-retry-after} in milliseconds; an error
 * without one gets neither header.
 */
class CliThrottlingExceptionMapperTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Test
    void addsBothRetryHeadersToTheUsualErrorResponse() throws Exception {
        Response response = new CliThrottlingExceptionMapper()
                .toResponse(new CliThrottlingException("Usage limit reached", 7));
        Response plain = new AwsExceptionMapper(JSON)
                .toResponse(new AwsException("ThrottlingException", "Usage limit reached", 429));

        assertEquals(429, response.getStatus());
        assertEquals("7", response.getHeaderString("Retry-After"));
        assertEquals("7000", response.getHeaderString("x-amz-retry-after"));
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        assertEquals(JSON.readTree(JSON.writeValueAsBytes(plain.getEntity())),
                JSON.readTree(JSON.writeValueAsBytes(response.getEntity())));
    }

    @Test
    void sendsAZeroDelayAsIs() {
        Response response = new CliThrottlingExceptionMapper().toResponse(new CliThrottlingException("limit", 0));

        assertEquals("0", response.getHeaderString("Retry-After"));
        assertEquals("0", response.getHeaderString("x-amz-retry-after"));
    }

    @Test
    void convertsTheLargestDelayToMillisecondsWithoutOverflow() {
        Response response = new CliThrottlingExceptionMapper()
                .toResponse(new CliThrottlingException("limit", Integer.MAX_VALUE));

        assertEquals("2147483647", response.getHeaderString("Retry-After"));
        assertEquals("2147483647000", response.getHeaderString("x-amz-retry-after"));
    }

    @Test
    void leavesBothHeadersOffAThrottlingErrorWithoutADelay() {
        Response response = new AwsExceptionMapper(JSON)
                .toResponse(new AwsException("ThrottlingException", "Usage limit reached", 429));

        assertNull(response.getHeaderString("Retry-After"));
        assertNull(response.getHeaderString("x-amz-retry-after"));
    }
}
