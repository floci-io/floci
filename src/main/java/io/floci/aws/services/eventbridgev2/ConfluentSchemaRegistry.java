package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.model.Connection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Reads schemas by id from a Confluent schema registry, with the headers of an EventBridge connection. */
@ApplicationScoped
public class ConfluentSchemaRegistry {
    static final int MAX_ANSWER_BYTES = 4 * 1024 * 1024;
    private static final Logger LOG = Logger.getLogger(ConfluentSchemaRegistry.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final EventBridgeInvoker invoker;
    private final HttpClient client;

    @Inject
    public ConfluentSchemaRegistry(EventBridgeInvoker invoker, EmulatorConfig config) {
        this(invoker, ContainerCaBundle.httpClientBuilder(ContainerCaBundle.sslContext(config).orElse(null))
                .connectTimeout(TIMEOUT).build());
    }

    ConfluentSchemaRegistry(EventBridgeInvoker invoker, HttpClient client) {
        this.invoker = invoker;
        this.client = client;
    }

    enum Status {
        FOUND, ACCESS_DENIED, NOT_FOUND
    }

    /** What the registry answered: {@code format} is AVRO, PROTOBUF or JSON when the schema is found. */
    record Result(Status status, String format, String schema) {
        static final Result ACCESS_DENIED = new Result(Status.ACCESS_DENIED, null, null);
        static final Result NOT_FOUND = new Result(Status.NOT_FOUND, null, null);
    }

    Result fetch(String registryUri, Connection connection, int schemaId) {
        Map<String, String> headers;
        try {
            headers = invoker.connectionHttpParameters(connection).headers();
        } catch (AwsException e) {
            LOG.debugv(e, "The connection's credentials are not available for schema {0}: {1}", schemaId,
                    e.toString());
            throw new AwsException("SchemaRegistryUnavailableException",
                    "Schema registry temporarily unavailable, retry schema: " + schemaId, 400);
        }
        try {
            URI uri = URI.create(registryUri + "/schemas/ids/" + schemaId);
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(uri.getHost()), uri.getHost());
            HttpRequest.Builder request = HttpRequest.newBuilder().uri(uri).timeout(TIMEOUT).GET();
            headers.forEach((name, value) -> addHeader(request, name, value));
            HttpResponse<InputStream> response = client.send(request.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                return switch (response.statusCode()) {
                    case 200 -> found(body);
                    case 401, 403 -> Result.ACCESS_DENIED;
                    case 404 -> Result.NOT_FOUND;
                    default -> throw new IOException("The registry answered " + response.statusCode());
                };
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failed(schemaId, e);
        } catch (IOException | IllegalArgumentException | JacksonException e) {
            throw failed(schemaId, e);
        }
    }

    private static void addHeader(HttpRequest.Builder request, String name, String value) {
        try {
            request.header(name, value);
        } catch (IllegalArgumentException e) {
            LOG.debugv("A connection header is not sent: {0}", name);
        }
    }

    private static Result found(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(MAX_ANSWER_BYTES + 1);
        if (bytes.length > MAX_ANSWER_BYTES) {
            throw new IOException("The registry's answer is over " + MAX_ANSWER_BYTES + " bytes");
        }
        JsonNode answer = JacksonConfig.jsonMapper().readTree(bytes);
        if (!answer.isObject() || !answer.path("schema").isString()) {
            throw new IllegalArgumentException("The registry's answer has no schema");
        }
        String format = "AVRO";
        if (answer.has("schemaType")) {
            JsonNode type = answer.get("schemaType");
            format = type.isString() ? type.asString() : "";
            if (!format.equals("AVRO") && !format.equals("PROTOBUF") && !format.equals("JSON")) {
                throw new IllegalArgumentException("The registry's schemaType is not one it serves");
            }
        }
        return new Result(Status.FOUND, format, answer.get("schema").asString());
    }

    private static AwsException failed(int schemaId, Exception cause) {
        LOG.debugv(cause, "The schema registry did not give schema {0}: {1}", schemaId, cause.toString());
        return new AwsException("InternalException", "Internal error", 500);
    }
}
