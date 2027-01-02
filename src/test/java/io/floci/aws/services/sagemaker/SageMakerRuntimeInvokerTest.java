package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.StreamedReply;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerRuntimeInvokerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private FakeSageMakerContainer container;
    private EndpointResource endpoint;
    private SageMakerRuntimeInvoker invoker;
    private SageMakerService service;

    @BeforeEach
    void startContainer() throws IOException {
        container = FakeSageMakerContainer.start();
        container.responseType("text/csv");
        container.respond("1");
        endpoint = container.endpoint("churn");
        service = mock(SageMakerService.class);
        when(service.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint));
        when(service.endpoint(ACCOUNT, REGION, "missing")).thenReturn(Optional.empty());
        invoker = new SageMakerRuntimeInvoker(service);
    }

    @AfterEach
    void stopContainer() {
        container.close();
    }

    private Reply invoke(String endpointName, String targetModel) {
        return invoker.invoke(ACCOUNT, REGION, endpointName, new Invocation("text/csv", "application/json",
                targetModel, "1,2".getBytes(StandardCharsets.UTF_8)), null);
    }

    @Test
    void sendsTheBodyAndHeadersAndReturnsTheContainersAnswer() {
        Reply reply = invoke("churn", "company_a/model.tar.gz");

        assertEquals("1,2", container.lastRequest());
        assertEquals("text/csv", container.lastHeaders().getFirst("Content-Type"));
        assertEquals("application/json", container.lastHeaders().getFirst("Accept"));
        assertEquals("company_a/model.tar.gz", container.lastHeaders().getFirst("X-Amzn-SageMaker-Target-Model"));
        assertEquals(200, reply.statusCode());
        assertEquals("text/csv", reply.contentType());
        assertEquals("1", new String(reply.body(), StandardCharsets.UTF_8));
    }

    @Test
    void leavesOutTheTargetModelHeaderWhenNoModelIsNamed() {
        invoke("churn", null);

        assertNull(container.lastHeaders().getFirst("X-Amzn-SageMaker-Target-Model"));
    }

    @Test
    void aContainerClientErrorIsAModelErrorCarryingTheOriginalAnswer() {
        container.status(400);
        container.responseType(null);
        container.respond("bad input: 3 columns expected");

        SageMakerModelErrorException error = assertThrows(SageMakerModelErrorException.class,
                () -> invoke("churn", null));

        assertEquals(400, error.originalStatusCode());
        assertEquals("bad input: 3 columns expected", error.originalMessage());
        assertEquals("Received client error (400) from primary with message \"bad input: 3 columns expected\"",
                error.getMessage());
    }

    @Test
    void aLargeContainerClientErrorIsBoundedToMaxErrorBytes() {
        container.status(400);
        container.respond("x".repeat(SageMakerRuntimeInvoker.MAX_ERROR_BYTES + 128));

        SageMakerModelErrorException error = assertThrows(SageMakerModelErrorException.class,
                () -> invoke("churn", null));

        assertEquals(400, error.originalStatusCode());
        assertEquals(SageMakerRuntimeInvoker.MAX_ERROR_BYTES, error.originalMessage().length());
    }

    @Test
    void aContainerServerErrorIsAModelErrorCarryingTheOriginalAnswer() {
        container.status(503);
        container.respond("model exploded");

        SageMakerModelErrorException error = assertThrows(SageMakerModelErrorException.class,
                () -> invoke("churn", null));

        assertEquals(503, error.originalStatusCode());
        assertEquals("model exploded", error.originalMessage());
        assertEquals("Received server error (503) from primary with message \"model exploded\"", error.getMessage());
    }

    private StreamedReply stream(String endpointName, String targetVariant) {
        return invoker.stream(ACCOUNT, REGION, endpointName, new Invocation("text/csv", "application/jsonlines", null,
                "1,2".getBytes(StandardCharsets.UTF_8)), "trace-1", targetVariant);
    }

    @Test
    void anInvocationNamesTheVariantThatAnswered() {
        endpoint.hostedVariant = "AllTraffic";

        Reply reply = invoker.invoke(ACCOUNT, REGION, "churn", new Invocation("text/csv", null, null,
                "1,2".getBytes(StandardCharsets.UTF_8)), "AllTraffic");

        assertEquals("AllTraffic", reply.variant());
    }

    @Test
    void anInvocationOfAnotherVariantIsRefused() {
        endpoint.hostedVariant = "AllTraffic";

        AwsException error = assertThrows(AwsException.class, () -> invoker.invoke(ACCOUNT, REGION, "churn",
                new Invocation("text/csv", null, null, "1,2".getBytes(StandardCharsets.UTF_8)), "Other"));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Variant Other of endpoint churn is not hosted.", error.getMessage());
        assertNull(container.lastRequest());
    }

    @Test
    void aStreamedInvocationReturnsTheAnswerWithItsAttributesAndVariant() throws IOException {
        endpoint.hostedVariant = "AllTraffic";
        container.customAttributes("seen trace-1");

        StreamedReply reply = stream("churn", "AllTraffic");

        assertEquals("1,2", container.lastRequest());
        assertEquals("application/jsonlines", container.lastHeaders().getFirst("Accept"));
        assertEquals("trace-1", container.lastHeaders().getFirst("X-Amzn-SageMaker-Custom-Attributes"));
        assertEquals("text/csv", reply.contentType());
        assertEquals("seen trace-1", reply.customAttributes());
        assertEquals("AllTraffic", reply.variant());
        assertTrue(reply.timeLeft().compareTo(SageMakerRuntimeInvoker.STREAM_TIMEOUT) < 0,
                "the wait for the answer's start counts");
        try (InputStream body = reply.body()) {
            assertEquals("1", new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aStreamedInvocationOfAnotherVariantIsRefused() {
        endpoint.hostedVariant = "AllTraffic";

        AwsException error = assertThrows(AwsException.class, () -> stream("churn", "Other"));

        assertEquals("ValidationError", error.getErrorCode());
        endpoint.hostedVariant = null;
        assertThrows(AwsException.class, () -> stream("churn", "Other"));
        assertNull(container.lastRequest());
    }

    @Test
    void aStreamedAnswerWithoutCustomAttributesHasNone() throws IOException {
        StreamedReply reply = stream("churn", null);

        assertNull(reply.customAttributes());
        reply.body().close();
    }

    @Test
    void aLongErrorIsCutAndOneThatStallsEndsAtTheDeadline() {
        byte[] tooLong = new byte[SageMakerRuntimeInvoker.MAX_ERROR_BYTES + 1];
        assertEquals(SageMakerRuntimeInvoker.MAX_ERROR_BYTES, SageMakerRuntimeInvoker.errorText(
                new ByteArrayInputStream(tooLong), SageMakerRuntimeInvoker.STREAM_TIMEOUT).length());

        assertEquals("", SageMakerRuntimeInvoker.errorText(new SilentStream(null), Duration.ofMillis(1)));
    }

    @Test
    void anyErrorOfTheContainerIsAModelErrorWhenStreamed() {
        container.status(415);
        container.respond("unsupported");

        SageMakerModelErrorException error = assertThrows(SageMakerModelErrorException.class,
                () -> stream("churn", null));

        assertEquals(415, error.originalStatusCode());
        assertEquals("unsupported", error.originalMessage());
        assertEquals("Received client error (415) from primary with message \"unsupported\"", error.getMessage());
        assertEquals("ValidationError",
                assertThrows(AwsException.class, () -> stream("missing", null)).getErrorCode());
    }

    @Test
    void anUnknownEndpointIsAValidationError() {
        AwsException error = assertThrows(AwsException.class, () -> invoke("missing", null));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Endpoint missing of account " + ACCOUNT + " not found.", error.getMessage());
    }

    @Test
    void anEndpointThatIsNotInServiceIsAValidationError() {
        endpoint.endpointStatus = "Creating";

        AwsException error = assertThrows(AwsException.class, () -> invoke("churn", null));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("Endpoint churn is not InService.", error.getMessage());
        assertNull(container.lastRequest());
    }
}
