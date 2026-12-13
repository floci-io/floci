package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.EventSourceV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EventBridge V2 handler, dispatched by {@code AwsJsonCborController} for Smithy RPC v2 CBOR requests to
 * {@code /service/AWSEventsV2/operation/<Operation>}.
 */
@ApplicationScoped
public class EventBridgeV2Handler {

    /**
     * The response members the model types as timestamps, which the CBOR encoder tags as such: their names do not
     * end in {@code Timestamp}, the convention it otherwise goes by.
     */
    public static final Set<String> TIMESTAMP_MEMBERS = Set.of("CreationTime", "LastModifiedTime",
            "RetentionWindowStartTime", "StartingPoint", "EndPoint");

    public static final String ERROR_NAMESPACE = "com.amazon.nexus.v20250515.exceptions#";

    /** The model's exception shapes, each with the one member {@code Message}. */
    public static final Set<String> MODELED_ERRORS = Set.of("AccessDeniedException",
            "ConcurrentModificationException", "ConflictException", "IdempotentParameterMismatchException",
            "InternalException", "InvalidInputException", "InvalidStateException", "LimitExceededException",
            "PolicyLengthExceededException", "PublicPolicyException", "ResourceAlreadyExistsException",
            "ResourceInUseException", "ResourceNotFoundException", "SchemaRegistryUnavailableException",
            "ThrottlingException");

    private final EventBridgeV2Service service;
    private final ObjectMapper objectMapper;
    private final OpenFormatDecoder openFormats;

    @Inject
    public EventBridgeV2Handler(EventBridgeV2Service service, ObjectMapper objectMapper,
                                OpenFormatDecoder openFormats) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.openFormats = openFormats;
    }

    public Response handle(String operation, JsonNode request, String region, String authorization) {
        return switch (operation) {
            case "CreateEventBus" -> handleCreateEventBus(request, region);
            case "DescribeEventBus" -> handleDescribeEventBus(request, region);
            case "DeleteEventBus" -> handleDeleteEventBus(request, region);
            case "ListEventBuses" -> handleListEventBuses(request, region);
            case "UpdateEventBus" -> handleUpdateEventBus(request, region);
            case "CreateSubscriber" -> handleCreateSubscriber(request, region);
            case "DescribeSubscriber" -> handleDescribeSubscriber(request, region);
            case "ListSubscribers" -> handleListSubscribers(request, region);
            case "UpdateSubscriber" -> handleUpdateSubscriber(request, region);
            case "DeleteSubscriber" -> handleDeleteSubscriber(request, region);
            case "CreateEventSource" -> handleCreateEventSource(request, region);
            case "DescribeEventSource" -> handleDescribeEventSource(request, region);
            case "ListEventSources" -> handleListEventSources(request, region);
            case "UpdateEventSource" -> handleUpdateEventSource(request, region);
            case "RotateWebhookCredentials" -> handleRotateWebhookCredentials(request, region);
            case "RevokeResource" -> handleRevokeResource(request, region);
            case "DeleteEventSource" -> handleDeleteEventSource(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "PutResourcePolicy" -> handlePutResourcePolicy(request, region);
            case "GetResourcePolicy" -> handleGetResourcePolicy(request, region);
            case "ListResourcePolicies" -> handleListResourcePolicies(request, region);
            case "DeleteResourcePolicy" -> handleDeleteResourcePolicy(request, region);
            case "PutEvents" -> putEventsResponse(service.putEvents(request, region));
            case "PutRawEvents" -> putEventsResponse(service.putRawEvents(request, region,
                    (registry, contentType, data) -> openFormats.read(registry, contentType, data, region,
                            authorization)));
            default -> throw new AwsException("UnsupportedOperation",
                    "Operation " + operation + " is not supported.", 400);
        };
    }

    private Response handleCreateEventBus(JsonNode request, String region) {
        return Response.ok(eventBus(service.createEventBus(request, region))).build();
    }

    private Response handleDescribeEventBus(JsonNode request, String region) {
        EventBusV2 bus = service.describeEventBus(request, region);
        ObjectNode response = eventBus(bus);
        response.put("LastModifiedTime", epochSeconds(bus.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    /** The members {@code CreateEventBus} and {@code DescribeEventBus} both answer with. */
    private ObjectNode eventBus(EventBusV2 bus) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventBusArn", bus.getArn());
        response.put("Name", bus.getName());
        if (bus.getDescription() != null) {
            response.put("Description", bus.getDescription());
        }
        if (bus.getKmsKeyIdentifier() != null) {
            response.putObject("EncryptionConfiguration").put("KmsKeyIdentifier", bus.getKmsKeyIdentifier());
        }
        putStorageConfiguration(response, bus);
        response.put("State", bus.getState());
        response.put("CreationTime", epochSeconds(bus.getCreationTime()));
        return response;
    }

    private void putStorageConfiguration(ObjectNode response, EventBusV2 bus) {
        ObjectNode storage = response.putObject("StorageConfiguration");
        storage.put("RetentionPeriodInDays",
                bus.getRetentionPeriodInDays() == null ? 1 : bus.getRetentionPeriodInDays());
        storage.put("RetentionWindowStartTime", epochSeconds(service.retentionWindowStart(bus)));
    }

    private Response handleUpdateEventBus(JsonNode request, String region) {
        EventBusV2 bus = service.updateEventBus(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventBusArn", bus.getArn());
        response.put("Name", bus.getName());
        if (bus.getDescription() != null && !bus.getDescription().isEmpty()) {
            response.put("Description", bus.getDescription());
        }
        JsonNode encryption = request.get("EncryptionConfiguration");
        if (encryption != null && !encryption.isNull()) {
            ObjectNode echoed = response.putObject("EncryptionConfiguration");
            if (encryption.hasNonNull("KmsKeyIdentifier")) {
                echoed.set("KmsKeyIdentifier", encryption.get("KmsKeyIdentifier"));
            }
        } else if (bus.getKmsKeyIdentifier() != null && !bus.getKmsKeyIdentifier().isEmpty()) {
            response.putObject("EncryptionConfiguration").put("KmsKeyIdentifier", bus.getKmsKeyIdentifier());
        }
        putStorageConfiguration(response, bus);
        response.put("State", bus.getState());
        response.put("LastModifiedTime", epochSeconds(bus.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    private Response handleDeleteEventBus(JsonNode request, String region) {
        service.deleteEventBus(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListEventBuses(JsonNode request, String region) {
        PaginatedResult<EventBusV2> page = service.listEventBuses(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode buses = response.putArray("EventBuses");
        for (EventBusV2 bus : page.items()) {
            ObjectNode summary = buses.addObject();
            summary.put("Name", bus.getName());
            summary.put("EventBusArn", bus.getArn());
            if (bus.getDescription() != null) {
                summary.put("Description", bus.getDescription());
            }
            summary.put("CreationTime", epochSeconds(bus.getCreationTime()));
            summary.put("LastModifiedTime", epochSeconds(bus.getLastModifiedTime()));
            summary.put("State", bus.getState());
            summary.put("EventBusAccountId", AwsArnUtils.parse(bus.getArn()).accountId());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleCreateSubscriber(JsonNode request, String region) {
        SubscriberV2 subscriber = service.createSubscriber(request, region);
        ObjectNode response = subscriberIdentity(subscriber);
        response.put("CreationTime", epochSeconds(subscriber.getCreationTime()));
        return Response.ok(response).build();
    }

    private Response handleUpdateSubscriber(JsonNode request, String region) {
        SubscriberV2 subscriber = service.updateSubscriber(request, region);
        ObjectNode response = subscriberIdentity(subscriber);
        response.put("LastModifiedTime", epochSeconds(subscriber.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    private Response handleDescribeSubscriber(JsonNode request, String region) {
        SubscriberV2 subscriber = service.describeSubscriber(request, region);
        ObjectNode response = subscriberIdentity(subscriber);
        boolean busExists = service.findEventBus(subscriber.getEventBusArn(), region).isPresent();
        if (busExists) {
            response.set("InvokeConfiguration", subscriber.getInvokeConfiguration());
        }
        if (subscriber.getDescription() != null) {
            response.put("Description",
                    busExists ? subscriber.getDescription() : "*** Not accessible: event bus deleted ***");
        }
        if (busExists) {
            putIfSet(response, "FilterConfiguration", subscriber.getFilterConfiguration());
            putIfSet(response, "BatchConfiguration", subscriber.getBatchConfiguration());
            putIfSet(response, "Transformer", subscriber.getTransformer());
            putIfSet(response, "RetryPolicy", subscriber.getRetryPolicy());
            putIfSet(response, "OnFailureConfiguration", subscriber.getOnFailureConfiguration());
            putIfSet(response, "LogConfiguration", subscriber.getLogConfiguration());
        }
        if (subscriber.isRevoked()) {
            response.put("Revoked", true);
        }
        response.put("CreationTime", epochSeconds(subscriber.getCreationTime()));
        response.put("LastModifiedTime", epochSeconds(subscriber.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    private Response handleListSubscribers(JsonNode request, String region) {
        PaginatedResult<SubscriberV2> page = service.listSubscribers(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode subscribers = response.putArray("Subscribers");
        for (SubscriberV2 subscriber : page.items()) {
            ObjectNode summary = subscribers.addObject();
            summary.put("SubscriberArn", subscriber.getArn());
            summary.put("Name", subscriber.getName());
            summary.put("EventBusArn", subscriber.getEventBusArn());
            summary.put("TargetArn", JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn")));
            summary.put("Type", subscriber.getType());
            if (subscriber.isRevoked()) {
                summary.put("Revoked", true);
            }
            summary.put("State", subscriber.getState());
            summary.put("CreationTime", epochSeconds(subscriber.getCreationTime()));
            summary.put("LastModifiedTime", epochSeconds(subscriber.getLastModifiedTime()));
            summary.put("SubscriberAccountId", AwsArnUtils.parse(subscriber.getArn()).accountId());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /** The members {@code CreateSubscriber}, {@code UpdateSubscriber} and {@code DescribeSubscriber} all answer with. */
    private ObjectNode subscriberIdentity(SubscriberV2 subscriber) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SubscriberArn", subscriber.getArn());
        response.put("Name", subscriber.getName());
        response.put("EventBusArn", subscriber.getEventBusArn());
        response.put("Type", subscriber.getType());
        response.put("StartingPosition", subscriber.getStartingPosition());
        putIfSet(response, "PointInTimeConfiguration", subscriber.getPointInTimeConfiguration());
        response.put("State", subscriber.getState());
        return response;
    }

    private static void putIfSet(ObjectNode response, String field, JsonNode value) {
        if (value != null && !value.isNull()) {
            response.set(field, value);
        }
    }

    private Response handleDeleteSubscriber(JsonNode request, String region) {
        service.deleteSubscriber(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateEventSource(JsonNode request, String region) {
        EventSourceV2 source = service.createEventSource(request, region);
        ObjectNode response = eventSourceIdentity(source);
        putEventSourceDetails(response, source);
        response.put("CreationTime", epochSeconds(source.getCreationTime()));
        return Response.ok(response).build();
    }

    private Response handleDescribeEventSource(JsonNode request, String region) {
        EventSourceV2 source = service.describeEventSource(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventSourceArn", source.getArn());
        response.put("Name", source.getName());
        response.put("EventBusArn", source.getEventBusArn());
        if (service.findEventBus(source.getEventBusArn(), region).isPresent()) {
            response.set("Configuration", source.getConfiguration());
        }
        if (source.getDescription() != null) {
            response.put("Description", source.getDescription());
        }
        response.put("State", source.getState());
        if (source.isRevoked()) {
            response.put("Revoked", true);
        }
        putEventSourceDetails(response, source);
        response.put("CreationTime", epochSeconds(source.getCreationTime()));
        response.put("LastModifiedTime", epochSeconds(source.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    private Response handleUpdateEventSource(JsonNode request, String region) {
        EventSourceV2 source = service.updateEventSource(request, region);
        ObjectNode response = eventSourceIdentity(source);
        response.put("LastModifiedTime", epochSeconds(source.getLastModifiedTime()));
        return Response.ok(response).build();
    }

    private Response handleRotateWebhookCredentials(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SecretArn", service.rotateWebhookCredentials(request, region));
        return Response.ok(response).build();
    }

    private Response handleRevokeResource(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Arn", service.revokeResource(request, region));
        return Response.ok(response).build();
    }

    private Response handleDeleteEventSource(JsonNode request, String region) {
        service.deleteEventSource(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListEventSources(JsonNode request, String region) {
        PaginatedResult<EventSourceV2> page = service.listEventSources(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode sources = response.putArray("EventSources");
        for (EventSourceV2 source : page.items()) {
            ObjectNode summary = sources.addObject();
            summary.put("EventSourceArn", source.getArn());
            summary.put("Name", source.getName());
            summary.put("EventBusArn", source.getEventBusArn());
            summary.put("Type", ServiceEventsConfigurations.typeOf(source));
            summary.put("State", source.getState());
            if (source.isRevoked()) {
                summary.put("Revoked", true);
            }
            summary.put("CreationTime", epochSeconds(source.getCreationTime()));
            summary.put("LastModifiedTime", epochSeconds(source.getLastModifiedTime()));
            summary.put("EventSourceAccountId", AwsArnUtils.parse(source.getArn()).accountId());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /** The members {@code CreateEventSource} and {@code UpdateEventSource} both answer with. */
    private ObjectNode eventSourceIdentity(EventSourceV2 source) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventSourceArn", source.getArn());
        response.put("Name", source.getName());
        response.put("EventBusArn", source.getEventBusArn());
        response.put("State", source.getState());
        return response;
    }

    private void putEventSourceDetails(ObjectNode response, EventSourceV2 source) {
        if (!ServiceEventsConfigurations.isAwsService(source)) {
            response.set("EventSourceDetails", eventSourceDetails(source));
        }
    }

    private ObjectNode eventSourceDetails(EventSourceV2 source) {
        ObjectNode details = objectMapper.createObjectNode();
        ObjectNode webhook = details.putObject("WebhookDetails");
        webhook.put("WebhookUrl", service.webhookUrl(source));
        webhook.put("SecretArn", source.getSecretArn());
        return details;
    }

    private Response handlePutResourcePolicy(JsonNode request, String region) {
        EventBridgeV2Service.BusPolicy policy = service.putResourcePolicy(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ResourceArn", policy.resourceArn());
        response.put("PolicyName", policy.policyName());
        response.put("RevisionId", policy.revisionId());
        return Response.ok(response).build();
    }

    private Response handleGetResourcePolicy(JsonNode request, String region) {
        EventBridgeV2Service.BusPolicy policy = service.getResourcePolicy(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ResourceArn", policy.resourceArn());
        response.put("PolicyDocument", policy.policyDocument());
        response.put("PolicyName", policy.policyName());
        response.put("RevisionId", policy.revisionId());
        return Response.ok(response).build();
    }

    private Response handleListResourcePolicies(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("PolicySummaries");
        for (EventBridgeV2Service.BusPolicy policy : service.listResourcePolicies(request, region)) {
            summaries.addObject().put("PolicyName", policy.policyName()).put("RevisionId", policy.revisionId());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteResourcePolicy(JsonNode request, String region) {
        String removed = service.deleteResourcePolicy(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        if (removed != null) {
            response.put("RevisionId", removed);
        }
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        service.tagResource(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        service.untagResource(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        Map<String, String> tags = service.listTagsForResource(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode listed = response.putObject("Tags");
        tags.forEach(listed::put);
        return Response.ok(response).build();
    }

    private Response putEventsResponse(List<EventBridgeV2Service.PutEventsResult> results) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode entries = response.putArray("Entries");
        int failed = 0;
        for (EventBridgeV2Service.PutEventsResult result : results) {
            ObjectNode entry = entries.addObject();
            if (result.errorCode() != null) {
                failed++;
                entry.put("ErrorCode", result.errorCode());
                entry.put("ErrorMessage", result.errorMessage());
            } else {
                entry.put("EventId", result.eventId());
                entry.put("SequenceNumber", result.sequenceNumber());
                entry.put("SuccessCode", result.successCode());
            }
        }
        response.put("FailedEntryCount", failed);
        return Response.ok(response).build();
    }

    private static BigDecimal epochSeconds(Instant instant) {
        return BigDecimal.valueOf(instant.toEpochMilli()).movePointLeft(3);
    }
}
