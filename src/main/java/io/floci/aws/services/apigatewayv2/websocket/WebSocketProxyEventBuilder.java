package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.RegionResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Constructs AWS-compatible WebSocket proxy event JSON payloads for Lambda invocations.
 *
 * Produces CONNECT, MESSAGE, DISCONNECT, and Lambda REQUEST authorizer event formats
 * matching the AWS API Gateway v2 WebSocket proxy integration contract.
 */
@ApplicationScoped
public class WebSocketProxyEventBuilder {

    private static final Logger LOG = Logger.getLogger(WebSocketProxyEventBuilder.class);
    private static final DateTimeFormatter REQUEST_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss +0000", Locale.ENGLISH);

    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    @Inject
    public WebSocketProxyEventBuilder(ObjectMapper objectMapper, RegionResolver regionResolver) {
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    /**
     * Build a CONNECT event from the upgrade request.
     *
     * @param integrationLatency how long the connection's authorizer took, in milliseconds, which only this event
     *                           reports
     */
    public String buildConnectEvent(ConnectionInfo connection,
                                    Map<String, List<String>> headers,
                                    Map<String, List<String>> queryParams,
                                    Map<String, String> stageVariables, long integrationLatency) {
        ObjectNode event = objectMapper.createObjectNode();

        putHeaders(event, headers);
        putMultiValueHeaders(event, headers);
        putQueryStringParameters(event, queryParams);
        putMultiValueQueryStringParameters(event, queryParams);
        putStageVariables(event, stageVariables);

        ObjectNode requestContext = buildRequestContext(connection, "$connect", "CONNECT");

        ObjectNode authorizerNode = putAuthorizer(requestContext, connection.getAuthorizer());
        if (authorizerNode != null) {
            authorizerNode.put("integrationLatency", integrationLatency);
        }

        event.set("requestContext", requestContext);

        event.put("isBase64Encoded", false);

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize CONNECT proxy event", e);
        }
    }

    /**
     * Build a MESSAGE event from an incoming WebSocket message.
     *
     * @param isBase64Encoded true if the body is base64-encoded binary data
     */
    public String buildMessageEvent(ConnectionInfo connection, String routeKey, String body,
                                    boolean isBase64Encoded, Map<String, String> stageVariables) {
        ObjectNode event = objectMapper.createObjectNode();

        ObjectNode requestContext = buildRequestContext(connection, routeKey, "MESSAGE");
        putAuthorizer(requestContext, connection.getAuthorizer());
        event.set("requestContext", requestContext);

        if (body != null) {
            event.put("body", body);
        } else {
            event.putNull("body");
        }

        putStageVariables(event, stageVariables);
        event.put("isBase64Encoded", isBase64Encoded);

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize MESSAGE proxy event", e);
        }
    }

    /**
     * Build a DISCONNECT event.
     */
    public String buildDisconnectEvent(ConnectionInfo connection, Map<String, String> stageVariables) {
        ObjectNode event = objectMapper.createObjectNode();

        ObjectNode requestContext = buildRequestContext(connection, "$disconnect", "DISCONNECT");
        putAuthorizer(requestContext, connection.getAuthorizer());
        event.set("requestContext", requestContext);

        event.putNull("body");
        putStageVariables(event, stageVariables);
        event.put("isBase64Encoded", false);

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize DISCONNECT proxy event", e);
        }
    }

    /**
     * Build a Lambda REQUEST authorizer event for $connect.
     */
    public String buildAuthorizerEvent(ConnectionInfo connection,
                                       Map<String, List<String>> headers,
                                       Map<String, List<String>> queryParams,
                                       Map<String, String> stageVariables) {
        ObjectNode event = objectMapper.createObjectNode();

        event.put("type", "REQUEST");
        event.put("methodArn", buildMethodArn(connection.getRegion(), connection.getApiId(),
                connection.getStageName()));

        putHeaders(event, headers);
        putMultiValueHeaders(event, headers);
        putQueryStringParameters(event, queryParams);
        putMultiValueQueryStringParameters(event, queryParams);
        putStageVariables(event, stageVariables);

        ObjectNode requestContext = objectMapper.createObjectNode();
        requestContext.put("apiId", connection.getApiId());
        requestContext.put("stage", connection.getStageName());
        requestContext.put("connectionId", connection.getConnectionId());
        requestContext.put("domainName", domainName(connection));

        String requestId = UUID.randomUUID().toString();
        requestContext.put("requestId", requestId);

        long now = System.currentTimeMillis();
        requestContext.put("requestTime", formatRequestTime(now));
        requestContext.put("requestTimeEpoch", now);

        putIdentity(requestContext, connection);

        requestContext.put("eventType", "CONNECT");

        event.set("requestContext", requestContext);

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize authorizer event", e);
        }
    }

    private ObjectNode buildRequestContext(ConnectionInfo connection, String routeKey, String eventType) {
        ObjectNode ctx = objectMapper.createObjectNode();

        ctx.put("routeKey", routeKey);
        ctx.put("eventType", eventType);
        if ("MESSAGE".equals(eventType)) {
            ctx.put("messageId", newId());
        }

        // AWS gives a WebSocket event one id as both its requestId and its extendedRequestId
        String requestId = UUID.randomUUID().toString();
        ctx.put("extendedRequestId", requestId);

        long now = System.currentTimeMillis();
        ctx.put("requestTime", formatRequestTime(now));
        ctx.put("messageDirection", "IN");
        ctx.put("stage", connection.getStageName());
        ctx.put("connectedAt", connection.getConnectedAt());
        ctx.put("requestTimeEpoch", now);

        putIdentity(ctx, connection);

        ctx.put("requestId", requestId);
        ctx.put("domainName", domainName(connection));
        ctx.put("connectionId", connection.getConnectionId());
        ctx.put("apiId", connection.getApiId());

        return ctx;
    }

    private static void putIdentity(ObjectNode requestContext, ConnectionInfo connection) {
        ObjectNode identity = requestContext.putObject("identity");
        identity.put("sourceIp", connection.getSourceIp() != null ? connection.getSourceIp() : "127.0.0.1");
        identity.put("userAgent", connection.getUserAgent() != null ? connection.getUserAgent() : "");
    }

    /**
     * Sets {@code requestContext.authorizer}, what the connection's {@code $connect} authorizer returned, which AWS
     * gives every event of the connection. Returns the node, or null when the connection has no authorizer.
     */
    private static ObjectNode putAuthorizer(ObjectNode requestContext, Map<String, String> authorizer) {
        if (authorizer == null) {
            return null;
        }
        ObjectNode node = requestContext.putObject("authorizer");
        authorizer.forEach(node::put);
        return node;
    }

    private void putHeaders(ObjectNode event, Map<String, List<String>> headers) {
        if (headers != null && !headers.isEmpty()) {
            ObjectNode headersNode = event.putObject("headers");
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    headersNode.put(entry.getKey(), entry.getValue().get(0));
                }
            }
        } else {
            event.putNull("headers");
        }
    }

    private void putMultiValueHeaders(ObjectNode event, Map<String, List<String>> headers) {
        if (headers != null && !headers.isEmpty()) {
            ObjectNode mvHeaders = event.putObject("multiValueHeaders");
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    ArrayNode arr = mvHeaders.putArray(entry.getKey());
                    for (String val : entry.getValue()) {
                        arr.add(val);
                    }
                }
            }
        } else {
            event.putNull("multiValueHeaders");
        }
    }

    private void putQueryStringParameters(ObjectNode event, Map<String, List<String>> queryParams) {
        if (queryParams != null && !queryParams.isEmpty()) {
            ObjectNode qsp = event.putObject("queryStringParameters");
            for (Map.Entry<String, List<String>> entry : queryParams.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    qsp.put(entry.getKey(), entry.getValue().get(0));
                }
            }
        } else {
            event.putNull("queryStringParameters");
        }
    }

    private void putMultiValueQueryStringParameters(ObjectNode event, Map<String, List<String>> queryParams) {
        if (queryParams != null && !queryParams.isEmpty()) {
            ObjectNode mvQsp = event.putObject("multiValueQueryStringParameters");
            for (Map.Entry<String, List<String>> entry : queryParams.entrySet()) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    ArrayNode arr = mvQsp.putArray(entry.getKey());
                    for (String val : entry.getValue()) {
                        arr.add(val);
                    }
                }
            }
        } else {
            event.putNull("multiValueQueryStringParameters");
        }
    }

    private void putStageVariables(ObjectNode event, Map<String, String> stageVariables) {
        if (stageVariables != null && !stageVariables.isEmpty()) {
            ObjectNode svNode = event.putObject("stageVariables");
            stageVariables.forEach(svNode::put);
        } else {
            event.putNull("stageVariables");
        }
    }

    /**
     * A new connection or message id: URL-safe base64 of 9 random bytes, 12 characters with no padding. AWS gives a
     * connection's {@code connectionId} and each message's {@code messageId} in one shape, base64 of random bytes
     * such as {@code "L0SM9cOFvHcCIhw="}.
     */
    static String newId() {
        byte[] bytes = new byte[9];
        ThreadLocalRandom.current().nextBytes(bytes);
        return Base64Url.encode(bytes);
    }

    /**
     * The event's {@code domainName}: the custom domain the connection came through, as AWS gives it, or else the
     * API's execute-api host.
     */
    private static String domainName(ConnectionInfo connection) {
        return connection.getDomainName() != null ? connection.getDomainName()
                : AwsEndpoints.executeApiHost(connection.getApiId(), connection.getRegion());
    }

    String buildMethodArn(String region, String apiId, String stageName) {
        return AwsArnUtils.Arn.of("execute-api", region, regionResolver.getAccountId(),
                apiId + "/" + stageName + "/$connect").toString();
    }

    private String formatRequestTime(long epochMillis) {
        ZonedDateTime time = ZonedDateTime.ofInstant(
                Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
        return REQUEST_TIME_FORMATTER.format(time);
    }
}
