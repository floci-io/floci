package io.floci.aws.services.sagemaker;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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

    private HttpServer container;
    private Headers requestHeaders;
    private String requestBody;
    private int status = 200;
    private String responseType = "text/csv";
    private String responseBody = "1";
    private EndpointResource endpoint;
    private SageMakerRuntimeInvoker invoker;

    @BeforeEach
    void startContainer() throws IOException {
        container = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        container.createContext("/invocations", exchange -> {
            requestHeaders = exchange.getRequestHeaders();
            requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            if (responseType != null) {
                exchange.getResponseHeaders().add("Content-Type", responseType);
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        container.start();
        endpoint = new EndpointResource();
        endpoint.endpointName = "churn";
        endpoint.endpointStatus = "InService";
        endpoint.invokeHost = "127.0.0.1";
        endpoint.invokePort = container.getAddress().getPort();
        SageMakerService service = mock(SageMakerService.class);
        when(service.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint));
        when(service.endpoint(ACCOUNT, REGION, "missing")).thenReturn(Optional.empty());
        invoker = new SageMakerRuntimeInvoker(service);
    }

    @AfterEach
    void stopContainer() {
        container.stop(0);
    }

    private Reply invoke(String endpointName, String targetModel) {
        return invoker.invoke(ACCOUNT, REGION, endpointName, new Invocation("text/csv", "application/json",
                targetModel, "1,2".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sendsTheBodyAndHeadersAndReturnsTheContainersAnswer() {
        Reply reply = invoke("churn", "company_a/model.tar.gz");

        assertEquals("1,2", requestBody);
        assertEquals("text/csv", requestHeaders.getFirst("Content-Type"));
        assertEquals("application/json", requestHeaders.getFirst("Accept"));
        assertEquals("company_a/model.tar.gz", requestHeaders.getFirst("X-Amzn-SageMaker-Target-Model"));
        assertEquals(200, reply.statusCode());
        assertEquals("text/csv", reply.contentType());
        assertEquals("1", new String(reply.body(), StandardCharsets.UTF_8));
    }

    @Test
    void leavesOutTheTargetModelHeaderWhenNoModelIsNamed() {
        invoke("churn", null);

        assertNull(requestHeaders.getFirst("X-Amzn-SageMaker-Target-Model"));
    }

    @Test
    void aContainerClientErrorIsReturnedAsItIs() {
        status = 415;
        responseType = null;
        responseBody = "unsupported";

        Reply reply = invoke("churn", null);

        assertEquals(415, reply.statusCode());
        assertNull(reply.contentType());
    }

    @Test
    void aContainerServerErrorIsAModelErrorCarryingTheOriginalAnswer() {
        status = 503;
        responseBody = "model exploded";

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
        assertNull(requestBody);
    }
}
