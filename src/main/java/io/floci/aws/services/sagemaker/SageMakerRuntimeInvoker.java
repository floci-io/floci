package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Invokes the container behind an endpoint, for SageMaker Runtime's InvokeEndpoint and for the services that call an
 * endpoint themselves. Permissions are the caller's to check.
 */
@ApplicationScoped
public class SageMakerRuntimeInvoker {

    public static final String TARGET_MODEL_HEADER = "X-Amzn-SageMaker-Target-Model";
    static final String CUSTOM_ATTRIBUTES_HEADER = "X-Amzn-SageMaker-Custom-Attributes";
    static final String TARGET_VARIANT_HEADER = "X-Amzn-SageMaker-Target-Variant";
    static final String INVOKED_VARIANT_HEADER = "x-Amzn-Invoked-Production-Variant";

    /** How long a model may take to answer a regular invocation. */
    private static final Duration INVOCATION_TIMEOUT = Duration.ofSeconds(60);
    /** How long a model may take to finish a streamed answer. */
    static final Duration STREAM_TIMEOUT = Duration.ofMinutes(8);
    static final int MAX_ERROR_BYTES = 64 * 1024;

    private static final Logger LOG = Logger.getLogger(SageMakerRuntimeInvoker.class);

    private final SageMakerService service;
    private final HttpClient httpClient;

    /** What is sent to the container; every member but the body may be null, which leaves its header out. */
    public record Invocation(String contentType, String accept, String targetModel, byte[] body) {

        /** The headers the request carries, by name in their order, those of a null member left out. */
        public Map<String, String> headers() {
            Map<String, String> headers = new LinkedHashMap<>();
            putIfGiven(headers, "Content-Type", contentType);
            putIfGiven(headers, "Accept", accept);
            putIfGiven(headers, TARGET_MODEL_HEADER, targetModel);
            return headers;
        }

        /** The value of the header {@code name} the request carries, in any case, or null when it carries none. */
        public String header(String name) {
            return headers().entrySet().stream().filter(header -> header.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }

        private static void putIfGiven(Map<String, String> headers, String name, String value) {
            if (value != null) {
                headers.put(name, value);
            }
        }
    }

    /** A container's answer and, when present, the variant it runs; content type is null when it gave none. */
    public record Reply(int statusCode, String contentType, byte[] body, String variant) {

        Reply(int statusCode, String contentType, byte[] body) {
            this(statusCode, contentType, body, null);
        }

        /** This answer, or for one of 400 or above the ModelError InvokeEndpoint fails with. */
        public Reply orModelError() {
            if (statusCode >= 400) {
                throw new SageMakerModelErrorException(statusCode, new String(body, StandardCharsets.UTF_8));
            }
            return this;
        }
    }

    /**
     * A container's answer being read as it comes; the caller closes the body. A header the container did not
     * send and an unknown variant are null, and {@code timeLeft} is what the wait for the answer's start left of {@link #STREAM_TIMEOUT}.
     */
    record StreamedReply(String contentType, String customAttributes, String variant, InputStream body,
                         Duration timeLeft) { }

    @Inject
    public SageMakerRuntimeInvoker(SageMakerService service) {
        this.service = service;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    /**
     * Sends the invocation to the endpoint's container and returns its answer.
     *
     * @throws AwsException {@code ValidationError} when the account has no such endpoint in the Region, or the
     *                      endpoint is not {@code InService}
     * @throws SageMakerModelErrorException when the container answers 4xx or 5xx, or cannot be reached
     */
    public Reply invoke(String accountId, String region, String endpointName, Invocation invocation) {
        return invoke(accountId, region, endpointName, invocation, null);
    }

    /**
     * As {@link #invoke(String, String, String, Invocation)}, for a caller that targets a variant.
     *
     * @throws AwsException {@code ValidationError} as above, and when {@code targetVariant} is not the variant the
     *                      endpoint's container runs
     */
    public Reply invoke(String accountId, String region, String endpointName, Invocation invocation,
                        String targetVariant) {
        EndpointResource endpoint = requireSynchronous(accountId, region, endpointName);
        requireHostedVariant(endpoint, endpointName, targetVariant);
        long start = System.nanoTime();
        HttpResponse<InputStream> response = send(endpoint, endpointName, invocation, null, INVOCATION_TIMEOUT,
                HttpResponse.BodyHandlers.ofInputStream());
        Duration timeLeft = INVOCATION_TIMEOUT.minusNanos(System.nanoTime() - start);
        if (response.statusCode() >= 400) {
            throw new SageMakerModelErrorException(response.statusCode(), errorText(response.body(), timeLeft));
        }
        CompletableFuture<Void> deadline = SageMakerResponseStream.closeAfter(response.body(), timeLeft, () -> { });
        try (InputStream body = response.body()) {
            return new Reply(response.statusCode(), response.headers().firstValue("Content-Type").orElse(null),
                    body.readAllBytes(), endpoint.hostedVariant);
        } catch (IOException e) {
            throw unreachable(endpointName, e);
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * As {@link #invoke}, for the endpoints {@code invoke} refuses, returning a container's 5xx too and waiting
     * {@code timeout} at most for the whole answer.
     *
     * @throws SageMakerModelErrorException when the container cannot be reached or does not answer in time
     */
    Reply invokeWithin(String accountId, String region, String endpointName, Invocation invocation,
                       String customAttributes, Duration timeout) throws InterruptedException {
        EndpointResource endpoint = requireInService(accountId, region, endpointName);
        requireAsynchronous(endpoint);
        CompletableFuture<HttpResponse<byte[]>> answer;
        try {
            answer = httpClient.sendAsync(request(endpoint, invocation, customAttributes, timeout),
                    HttpResponse.BodyHandlers.ofByteArray());
        } catch (RuntimeException e) {
            throw unreachable(endpointName, e);
        }
        try {
            HttpResponse<byte[]> response = answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.headers().firstValue("Content-Type").orElse(null),
                    response.body());
        } catch (TimeoutException e) {
            throw late(timeout, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof HttpTimeoutException) {
                throw late(timeout, e);
            }
            throw unreachable(endpointName, e.getCause() instanceof Exception cause ? cause : e);
        } finally {
            answer.cancel(true);
        }
    }

    private static SageMakerModelErrorException late(Duration timeout, Exception e) {
        return new SageMakerModelErrorException("The model did not answer within " + timeout.toSeconds()
                + " seconds.", e);
    }

    /**
     * Sends the invocation to the endpoint's container and returns once its answer starts.
     *
     * @throws AwsException {@code ValidationError} as {@link #invoke} does, and when {@code targetVariant} is not the
     *                      variant the endpoint's container runs
     * @throws SageMakerModelErrorException when the container answers 4xx or 5xx, or cannot be reached
     */
    StreamedReply stream(String accountId, String region, String endpointName, Invocation invocation,
                         String customAttributes, String targetVariant) {
        EndpointResource endpoint = requireSynchronous(accountId, region, endpointName);
        requireHostedVariant(endpoint, endpointName, targetVariant);
        String variant = endpoint.hostedVariant;
        long start = System.nanoTime();
        HttpResponse<InputStream> response = send(endpoint, endpointName, invocation, customAttributes,
                STREAM_TIMEOUT, HttpResponse.BodyHandlers.ofInputStream());
        Duration timeLeft = STREAM_TIMEOUT.minusNanos(System.nanoTime() - start);
        if (response.statusCode() >= 400) {
            throw new SageMakerModelErrorException(response.statusCode(), errorText(response.body(), timeLeft));
        }
        return new StreamedReply(response.headers().firstValue("Content-Type").orElse(null),
                response.headers().firstValue(CUSTOM_ATTRIBUTES_HEADER).orElse(null), variant, response.body(), timeLeft);
    }

    private static void requireHostedVariant(EndpointResource endpoint, String endpointName, String targetVariant) {
        if (targetVariant != null && !targetVariant.equals(endpoint.hostedVariant)) {
            throw validation("Variant " + targetVariant + " of endpoint " + endpointName + " is not hosted.");
        }
    }

    /** The start of an error's body, up to {@link #MAX_ERROR_BYTES}; empty when it breaks off or takes too long. */
    static String errorText(InputStream body, Duration timeLeft) {
        CompletableFuture<Void> deadline = SageMakerResponseStream.closeAfter(body, timeLeft, () -> { });
        try (body) {
            return new String(body.readNBytes(MAX_ERROR_BYTES), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.debugv("The container''s error broke off: {0}", e.getMessage());
            return "";
        } finally {
            deadline.cancel(false);
        }
    }

    private EndpointResource requireSynchronous(String accountId, String region, String endpointName) {
        EndpointResource endpoint = requireInService(accountId, region, endpointName);
        if (service.asyncInferenceConfig(endpoint).isPresent()) {
            throw validation("Endpoint " + endpointName + " is configured for asynchronous inference; use "
                    + "InvokeEndpointAsync.");
        }
        return endpoint;
    }

    /** The configuration of an asynchronous endpoint, any other being refused. */
    JsonNode requireAsynchronous(EndpointResource endpoint) {
        return service.asyncInferenceConfig(endpoint).orElseThrow(() -> validation("Endpoint "
                + endpoint.endpointName + " is not configured for asynchronous inference."));
    }

    EndpointResource requireInService(String accountId, String region, String endpointName) {
        EndpointResource endpoint = service.endpoint(accountId, region, endpointName)
                .orElseThrow(() -> validation("Endpoint " + endpointName + " of account " + accountId
                        + " not found."));
        if (!"InService".equals(endpoint.endpointStatus) || endpoint.invokeHost == null) {
            throw validation("Endpoint " + endpointName + " is not InService.");
        }
        return endpoint;
    }

    private <T> HttpResponse<T> send(EndpointResource endpoint, String endpointName, Invocation invocation,
                                     String customAttributes, Duration timeout,
                                     HttpResponse.BodyHandler<T> bodyHandler) {
        try {
            return httpClient.send(request(endpoint, invocation, customAttributes, timeout), bodyHandler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unreachable(endpointName, e);
        } catch (IOException | RuntimeException e) {
            throw unreachable(endpointName, e);
        }
    }

    private static HttpRequest request(EndpointResource endpoint, Invocation invocation, String customAttributes,
                                       Duration timeout) {
        byte[] body = invocation.body() == null ? new byte[0] : invocation.body();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + endpoint.invokeHost + ":"
                        + endpoint.invokePort + "/invocations"))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        invocation.headers().forEach(request::header);
        header(request, CUSTOM_ATTRIBUTES_HEADER, customAttributes);
        return request.build();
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
