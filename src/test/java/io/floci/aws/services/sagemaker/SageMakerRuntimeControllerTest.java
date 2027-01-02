package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// Takes a free port and releases it before dialing it, so it holds the ports lock exclusively.
@ResourceLock(ParallelLocks.PORTS)
class SageMakerRuntimeControllerTest {

    /**
     * #5664: an endpoint whose container is gone refuses the connection, with an exception that carries no message.
     * The invocation answers ModelError rather than failing on the missing message.
     */
    @Test
    @SuppressWarnings("unchecked")
    void anEndpointWhoseContainerRefusesTheConnectionAnswersModelError() throws IOException {
        SageMakerService service = mock(SageMakerService.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.resolveRegion(any())).thenReturn("us-east-1");
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "gone";
        endpoint.endpointStatus = "InService";
        endpoint.invokeHost = "127.0.0.1";
        endpoint.invokePort = closedPort();
        when(service.endpoint("000000000000", "us-east-1", "gone")).thenReturn(Optional.of(endpoint));

        Response response = new SageMakerRuntimeController(new SageMakerRuntimeInvoker(service),
                mock(SageMakerAsyncInference.class), regionResolver, JacksonConfig.jsonMapper())
                .invoke("gone", "text/plain", null, null, null, mock(HttpHeaders.class),
                        "hello".getBytes(StandardCharsets.UTF_8));

        assertEquals(424, response.getStatus());
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertEquals("ModelError", body.get("__type"));
        assertNotNull(body.get("message"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anAsyncBodyOverTheModeledSizeIsRefused() {
        SageMakerAsyncInference asyncInference = mock(SageMakerAsyncInference.class);
        RegionResolver regionResolver = mock(RegionResolver.class);

        Response response = new SageMakerRuntimeController(mock(SageMakerRuntimeInvoker.class), asyncInference,
                regionResolver, JacksonConfig.jsonMapper())
                .invokeAsync("churn", mock(HttpHeaders.class), new byte[128_001]);

        assertEquals(400, response.getStatus());
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertEquals("ValidationError", body.get("__type"));
        assertEquals("Invalid parameter at 'Body' failed to satisfy constraint: "
                + "'Member must have length less than or equal to 128000'", body.get("message"));
        verifyNoInteractions(asyncInference);
    }

    @Test
    void aContainerServerErrorKeepsItsStatusAndMessage() {
        SageMakerRuntimeInvoker invoker = mock(SageMakerRuntimeInvoker.class);
        when(invoker.invoke(any(), any(), any(), any(), any())).thenThrow(new SageMakerModelErrorException(500, "boom"));

        Response response = new SageMakerRuntimeController(invoker, mock(SageMakerAsyncInference.class),
                mock(RegionResolver.class), JacksonConfig.jsonMapper())
                .invoke("broken", "text/plain", null, null, null, mock(HttpHeaders.class), new byte[0]);

        assertEquals(424, response.getStatus());
        assertEquals(Map.of("__type", "ModelError",
                "Message", "Received server error (500) from primary with message \"boom\"",
                "OriginalStatusCode", 500, "OriginalMessage", "boom"), response.getEntity());
    }

    @Test
    void theVariantThatAnsweredIsReturnedInItsHeader() {
        SageMakerRuntimeInvoker invoker = mock(SageMakerRuntimeInvoker.class);
        when(invoker.invoke(any(), any(), any(), any(), any()))
                .thenReturn(new SageMakerRuntimeInvoker.Reply(200, "text/plain", new byte[0], "B"));

        Response response = new SageMakerRuntimeController(invoker, mock(SageMakerAsyncInference.class),
                mock(RegionResolver.class), JacksonConfig.jsonMapper())
                .invoke("ab", "text/plain", null, null, "B", mock(HttpHeaders.class), new byte[0]);

        assertEquals(200, response.getStatus());
        assertEquals("B", response.getHeaderString("x-Amzn-Invoked-Production-Variant"));
    }

    @Test
    void aStoredVariantNameAHeaderCannotCarryIsLeftOutOfTheReply() {
        SageMakerRuntimeInvoker invoker = mock(SageMakerRuntimeInvoker.class);
        when(invoker.invoke(any(), any(), any(), any(), any()))
                .thenReturn(new SageMakerRuntimeInvoker.Reply(200, "text/plain", new byte[0], "B\r\nX: y"));

        Response response = new SageMakerRuntimeController(invoker, mock(SageMakerAsyncInference.class),
                mock(RegionResolver.class), JacksonConfig.jsonMapper())
                .invoke("ab", "text/plain", null, null, null, mock(HttpHeaders.class), new byte[0]);

        assertEquals(200, response.getStatus());
        assertNull(response.getHeaderString("x-Amzn-Invoked-Production-Variant"));
    }

    @Test
    void aContainerClientErrorMapsToModelError424() {
        SageMakerRuntimeInvoker invoker = mock(SageMakerRuntimeInvoker.class);
        when(invoker.invoke(any(), any(), any(), any(), any()))
                .thenThrow(new SageMakerModelErrorException(400, "bad input: 3 columns expected"));

        Response response = new SageMakerRuntimeController(invoker, mock(SageMakerAsyncInference.class),
                mock(RegionResolver.class), JacksonConfig.jsonMapper())
                .invoke("broken", "text/plain", null, null, null, mock(HttpHeaders.class), new byte[0]);

        assertEquals(424, response.getStatus());
        assertEquals(Map.of("__type", "ModelError",
                "Message", "Received client error (400) from primary with message \"bad input: 3 columns expected\"",
                "OriginalStatusCode", 400, "OriginalMessage", "bad input: 3 columns expected"), response.getEntity());
    }

    @Test
    void anUnknownEndpointAnswersValidationError() {
        SageMakerService service = mock(SageMakerService.class);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.resolveRegion(any())).thenReturn("us-east-1");
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(service.endpoint("000000000000", "us-east-1", "missing")).thenReturn(Optional.empty());

        Response response = new SageMakerRuntimeController(new SageMakerRuntimeInvoker(service),
                mock(SageMakerAsyncInference.class), regionResolver, JacksonConfig.jsonMapper())
                .invoke("missing", "text/plain", null, null, null, mock(HttpHeaders.class), new byte[0]);

        assertEquals(400, response.getStatus());
        assertEquals(Map.of("__type", "ValidationError",
                "message", "Endpoint missing of account 000000000000 not found."), response.getEntity());
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
