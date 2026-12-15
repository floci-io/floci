package io.floci.aws.services.ssm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * Handles the ec2messages internal protocol used by the amazon-ssm-agent.
 *
 * Operations (X-Amz-Target: EC2WindowsMessageDeliveryService.* or AmazonSSMMessageDeliveryService.*):
 * - GetMessages        — agent polls for pending commands
 * - AcknowledgeMessage — agent confirms receipt
 * - SendReply          — agent sends command output
 * - FailMessage        — agent reports processing failure
 * - DeleteMessage      — agent discards a message
 * - GetEndpoint        — agent discovers the service endpoint
 */
@ApplicationScoped
public class Ec2MessagesJsonHandler {

    private static final Logger LOG = Logger.getLogger(Ec2MessagesJsonHandler.class);

    private final SsmCommandService commandService;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;

    @Inject
    public Ec2MessagesJsonHandler(SsmCommandService commandService, ObjectMapper objectMapper, EmulatorConfig config) {
        this.commandService = commandService;
        this.objectMapper = objectMapper;
        this.config = config;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "GetMessages" -> handleGetMessages(request, region);
            case "AcknowledgeMessage" -> handleAcknowledgeMessage(request);
            case "SendReply" -> handleSendReply(request);
            case "FailMessage" -> handleFailMessage(request);
            case "DeleteMessage" -> handleDeleteMessage(request);
            case "GetEndpoint" -> handleGetEndpoint(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleGetMessages(JsonNode request, String region) {
        String destination = JsonNodes.asText(request.path("Destination"));
        String messagesRequestId = JsonNodes.asText(request.path("MessagesRequestId"), "");
        int visibilityTimeout = JsonNodes.asInt(request.path("VisibilityTimeoutInSeconds"), 30);

        List<Map<String, Object>> messages = commandService.getMessages(destination, messagesRequestId, visibilityTimeout);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode messagesArray = objectMapper.createArrayNode();
        for (Map<String, Object> msg : messages) {
            ObjectNode msgNode = objectMapper.createObjectNode();
            msg.forEach((k, v) -> msgNode.put(k, v.toString()));
            messagesArray.add(msgNode);
        }
        response.set("Messages", messagesArray);
        return Response.ok(response).build();
    }

    private Response handleAcknowledgeMessage(JsonNode request) {
        String messageId = JsonNodes.asText(request.path("MessageId"));
        commandService.acknowledgeMessage(messageId);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSendReply(JsonNode request) {
        String messageId = JsonNodes.asText(request.path("MessageId"));
        String payload = JsonNodes.asText(request.path("Payload"));
        commandService.sendReply(messageId, payload);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleFailMessage(JsonNode request) {
        String messageId = JsonNodes.asText(request.path("MessageId"));
        String failureType = JsonNodes.asText(request.path("FailureType"), "InternalError");
        commandService.failMessage(messageId, failureType);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteMessage(JsonNode request) {
        String messageId = JsonNodes.asText(request.path("MessageId"));
        commandService.deleteMessage(messageId);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetEndpoint(JsonNode request, String region) {
        String protocol = JsonNodes.asText(request.path("Protocol"), "ec2messages");
        String endpoint = config.effectiveBaseUrl();

        ObjectNode endpointNode = objectMapper.createObjectNode();
        endpointNode.put("Protocol", protocol);
        endpointNode.put("Endpoint", endpoint);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Endpoint", endpointNode);
        return Response.ok(response).build();
    }
}
