package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerRuntimeInvokerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private FakeSageMakerContainer container;
    private EndpointResource endpoint;
    private SageMakerRuntimeInvoker invoker;

    @BeforeEach
    void startContainer() throws IOException {
        container = FakeSageMakerContainer.start();
        container.responseType("text/csv");
        container.respond("1");
        endpoint = container.endpoint("churn");
        SageMakerService service = mock(SageMakerService.class);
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
                targetModel, "1,2".getBytes(StandardCharsets.UTF_8)));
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
    void aContainerClientErrorIsReturnedAsItIs() {
        container.status(415);
        container.responseType(null);
        container.respond("unsupported");

        Reply reply = invoke("churn", null);

        assertEquals(415, reply.statusCode());
        assertNull(reply.contentType());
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
