package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Invokes the container behind an endpoint, for SageMaker Runtime's InvokeEndpoint and for the services that call an
 * endpoint themselves. Permissions are the caller's to check.
 */
@ApplicationScoped
public class SageMakerRuntimeInvoker {

    public static final String TARGET_MODEL_HEADER = "X-Amzn-SageMaker-Target-Model";

    private static final Logger LOG = Logger.getLogger(SageMakerRuntimeInvoker.class);

    private final SageMakerService service;
    private final HttpClient httpClient;

    /** What is sent to the container; every member but the body may be null, which leaves its header out. */
    public record Invocation(String contentType, String accept, String targetModel, byte[] body) { }

    /** The container's answer below 500, whose content type is null when it gave none. */
    public record Reply(int statusCode, String contentType, byte[] body) { }

    @Inject
    public SageMakerRuntimeInvoker(SageMakerService service) {
        this.service = service;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    /**
     * Sends the invocation to the endpoint's container and returns its answer, a 4xx included.
     *
     * @throws AwsException {@code ValidationError} when the account has no such endpoint in the Region, or the
     *                      endpoint is not {@code InService}
     * @throws SageMakerModelErrorException when the container answers 5xx or cannot be reached
     */
    public Reply invoke(String accountId, String region, String endpointName, Invocation invocation) {
        EndpointResource endpoint = service.endpoint(accountId, region, endpointName)
                .orElseThrow(() -> validation("Endpoint " + endpointName + " of account " + accountId
                        + " not found."));
        if (!"InService".equals(endpoint.endpointStatus) || endpoint.invokeHost == null) {
            throw validation("Endpoint " + endpointName + " is not InService.");
        }
        HttpResponse<byte[]> response = send(endpoint, endpointName, invocation);
        if (response.statusCode() >= 500) {
            throw new SageMakerModelErrorException(response.statusCode(),
                    new String(response.body(), StandardCharsets.UTF_8));
        }
        return new Reply(response.statusCode(), response.headers().firstValue("Content-Type").orElse(null),
                response.body());
    }

    private HttpResponse<byte[]> send(EndpointResource endpoint, String endpointName, Invocation invocation) {
        try {
            byte[] body = invocation.body() == null ? new byte[0] : invocation.body();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + endpoint.invokeHost + ":"
                            + endpoint.invokePort + "/invocations"))
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            header(request, "Content-Type", invocation.contentType());
            header(request, "Accept", invocation.accept());
            header(request, TARGET_MODEL_HEADER, invocation.targetModel());
            return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unreachable(endpointName, e);
        } catch (IOException | RuntimeException e) {
            throw unreachable(endpointName, e);
        }
    }

    private static void header(HttpRequest.Builder request, String name, String value) {
        if (value != null) {
            request.header(name, value);
        }
    }

    private static SageMakerModelErrorException unreachable(String endpointName, Exception e) {
        // A refused connection, as to an endpoint whose container is gone, carries no message.
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        LOG.warnv("SageMaker endpoint invocation failed for {0}: {1}", endpointName, message);
        return new SageMakerModelErrorException(message, e);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
