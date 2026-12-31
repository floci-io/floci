package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.SmsSandboxPhoneNumber;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * SNS JSON protocol handler (application/x-amz-json-1.0).
 * Called by AwsJsonController for SNS_20100331.* targeted requests.
 */
@ApplicationScoped
public class SnsJsonHandler {

    private final SnsService snsService;
    private final ObjectMapper objectMapper;

    @Inject
    public SnsJsonHandler(SnsService snsService, ObjectMapper objectMapper) {
        this.snsService = snsService;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "CreateTopic" -> handleCreateTopic(request, region);
            case "DeleteTopic" -> handleDeleteTopic(request, region);
            case "ListTopics" -> handleListTopics(request, region);
            case "GetTopicAttributes" -> handleGetTopicAttributes(request, region);
            case "SetTopicAttributes" -> handleSetTopicAttributes(request, region);
            case "AddPermission" -> handleAddPermission(request, region);
            case "RemovePermission" -> handleRemovePermission(request, region);
            case "SetSMSAttributes" -> handleSetSmsAttributes(request, region);
            case "GetSMSAttributes" -> handleGetSmsAttributes(request, region);
            case "GetSMSSandboxAccountStatus" -> handleGetSmsSandboxAccountStatus();
            case "CreateSMSSandboxPhoneNumber" -> handleCreateSmsSandboxPhoneNumber(request, region);
            case "VerifySMSSandboxPhoneNumber" -> handleVerifySmsSandboxPhoneNumber(request, region);
            case "DeleteSMSSandboxPhoneNumber" -> handleDeleteSmsSandboxPhoneNumber(request, region);
            case "ListSMSSandboxPhoneNumbers" -> handleListSmsSandboxPhoneNumbers(request, region);
            case "CheckIfPhoneNumberIsOptedOut" -> handleCheckIfPhoneNumberIsOptedOut(request);
            case "ListOriginationNumbers" -> handleListOriginationNumbers(request);
            case "ListPhoneNumbersOptedOut" -> handleListPhoneNumbersOptedOut();
            case "OptInPhoneNumber" -> handleOptInPhoneNumber(request);
            case "Subscribe" -> handleSubscribe(request, region);
            case "Unsubscribe" -> handleUnsubscribe(request, region);
            case "ListSubscriptions" -> handleListSubscriptions(request, region);
            case "ListSubscriptionsByTopic" -> handleListSubscriptionsByTopic(request, region);
            case "Publish" -> handlePublish(request, region);
            case "PublishBatch" -> handlePublishBatch(request, region);
            case "GetSubscriptionAttributes" -> handleGetSubscriptionAttributes(request, region);
            case "SetSubscriptionAttributes" -> handleSetSubscriptionAttributes(request, region);
            case "ConfirmSubscription" -> handleConfirmSubscription(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "CreatePlatformApplication" -> handleCreatePlatformApplication(request, region);
            case "DeletePlatformApplication" -> handleDeletePlatformApplication(request, region);
            case "GetPlatformApplicationAttributes" -> handleGetPlatformApplicationAttributes(request, region);
            case "SetPlatformApplicationAttributes" -> handleSetPlatformApplicationAttributes(request, region);
            case "ListPlatformApplications" -> handleListPlatformApplications(region);
            case "CreatePlatformEndpoint" -> handleCreatePlatformEndpoint(request, region);
            case "DeleteEndpoint" -> handleDeleteEndpoint(request, region);
            case "GetEndpointAttributes" -> handleGetEndpointAttributes(request, region);
            case "SetEndpointAttributes" -> handleSetEndpointAttributes(request, region);
            case "ListEndpointsByPlatformApplication" -> handleListEndpointsByPlatformApplication(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleCreateTopic(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        Map<String, String> tags = new HashMap<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                tags.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value")));
            }
        }
        Topic topic = snsService.createTopic(name, attributes, tags, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("TopicArn", topic.getTopicArn());
        return Response.ok(response).build();
    }

    private Response handleDeleteTopic(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        snsService.deleteTopic(topicArn, region);
        return Response.ok().build();
    }

    private Response handleListTopics(JsonNode request, String region) {
        PaginatedResult<Topic> page = snsService.listTopics(nextToken(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode topicsArray = response.putArray("Topics");
        for (Topic t : page.items()) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("TopicArn", t.getTopicArn());
            topicsArray.add(entry);
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleGetTopicAttributes(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        Map<String, String> attrs = snsService.getTopicAttributes(topicArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attrsNode = response.putObject("Attributes");
        for (Map.Entry<String, String> entry : attrs.entrySet()) {
            attrsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handleSetTopicAttributes(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        String attributeName = JsonNodes.asText(request.path("AttributeName"), null);
        String attributeValue = JsonNodes.asText(request.path("AttributeValue"), null);
        snsService.setTopicAttributes(topicArn, attributeName, attributeValue, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAddPermission(JsonNode request, String region) {
        snsService.addPermission(JsonNodes.asText(request.path("TopicArn"), null), JsonNodes.asText(request.path("Label"), null),
                stringList(request.path("AWSAccountId")), stringList(request.path("ActionName")), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRemovePermission(JsonNode request, String region) {
        snsService.removePermission(JsonNodes.asText(request.path("TopicArn"), null), JsonNodes.asText(request.path("Label"), null),
                region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSetSmsAttributes(JsonNode request, String region) {
        Map<String, String> attributes = jsonNodeToMap(request.path("attributes"));
        if (attributes.isEmpty()) {
            throw new AwsException("InvalidParameter", "SMS attributes are required.", 400);
        }
        snsService.setSmsAttributes(attributes, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetSmsAttributes(JsonNode request, String region) {
        List<String> names = new ArrayList<>();
        JsonNode requested = request.path("attributes");
        if (requested.isArray()) {
            for (JsonNode name : requested) {
                names.add(JsonNodes.asText(name));
            }
        }
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attributes = response.putObject("attributes");
        for (Map.Entry<String, String> entry : snsService.getSmsAttributes(names, region).entrySet()) {
            attributes.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handleGetSmsSandboxAccountStatus() {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("IsInSandbox", snsService.isInSmsSandbox());
        return Response.ok(response).build();
    }

    private Response handleCreateSmsSandboxPhoneNumber(JsonNode request, String region) {
        snsService.createSmsSandboxPhoneNumber(JsonNodes.asText(request.path("PhoneNumber"), null),
                JsonNodes.asText(request.path("LanguageCode"), null), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleVerifySmsSandboxPhoneNumber(JsonNode request, String region) {
        snsService.verifySmsSandboxPhoneNumber(JsonNodes.asText(request.path("PhoneNumber"), null),
                JsonNodes.asText(request.path("OneTimePassword"), null), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteSmsSandboxPhoneNumber(JsonNode request, String region) {
        snsService.deleteSmsSandboxPhoneNumber(JsonNodes.asText(request.path("PhoneNumber"), null), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListSmsSandboxPhoneNumbers(JsonNode request, String region) {
        PaginatedResult<SmsSandboxPhoneNumber> page = snsService.listSmsSandboxPhoneNumbers(
                Pagination.parseMaxResults(request, "MaxResults", "InvalidParameter"),
                Pagination.parseNextToken(request, "NextToken", "InvalidParameter"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode numbers = response.putArray("PhoneNumbers");
        for (SmsSandboxPhoneNumber number : page.items()) {
            numbers.addObject()
                    .put("PhoneNumber", number.getPhoneNumber())
                    .put("Status", number.getStatus());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleCheckIfPhoneNumberIsOptedOut(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("isOptedOut", snsService.isPhoneNumberOptedOut(JsonNodes.asText(request.path("phoneNumber"), null)));
        return Response.ok(response).build();
    }

    private Response handleListOriginationNumbers(JsonNode request) {
        PaginatedResult<String> page = snsService.listOriginationNumbers(
                Pagination.parseMaxResults(request, "MaxResults", "InvalidParameter"),
                Pagination.parseNextToken(request, "NextToken", "InvalidParameter"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode numbers = response.putArray("PhoneNumbers");
        page.items().forEach(number -> numbers.addObject().put("PhoneNumber", number));
        return Response.ok(response).build();
    }

    private Response handleListPhoneNumbersOptedOut() {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode phoneNumbers = response.putArray("phoneNumbers");
        snsService.listPhoneNumbersOptedOut().forEach(phoneNumbers::add);
        return Response.ok(response).build();
    }

    private Response handleOptInPhoneNumber(JsonNode request) {
        snsService.optInPhoneNumber(JsonNodes.asText(request.path("phoneNumber"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSubscribe(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        String protocol = JsonNodes.asText(request.path("Protocol"), null);
        String endpoint = JsonNodes.asText(request.path("Endpoint"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        Subscription sub = snsService.subscribe(topicArn, protocol, endpoint, region, attributes);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SubscriptionArn", sub.getSubscriptionArn());
        return Response.ok(response).build();
    }

    private Response handleUnsubscribe(JsonNode request, String region) {
        String subscriptionArn = JsonNodes.asText(request.path("SubscriptionArn"), null);
        snsService.unsubscribe(subscriptionArn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListSubscriptions(JsonNode request, String region) {
        PaginatedResult<Subscription> page =
                snsService.listSubscriptions(nextToken(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Subscriptions");
        for (Subscription s : page.items()) {
            items.add(subscriptionToNode(s));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleListSubscriptionsByTopic(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        PaginatedResult<Subscription> page = snsService.listSubscriptionsByTopic(topicArn,
                nextToken(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode subsArray = response.putArray("Subscriptions");
        for (Subscription s : page.items()) {
            subsArray.add(subscriptionToNode(s));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private static String nextToken(JsonNode request) {
        return Pagination.parseNextToken(request, "NextToken", "InvalidParameter");
    }

    private static void putNextToken(ObjectNode response, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
    }

    private Response handlePublish(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        String targetArn = JsonNodes.asText(request.path("TargetArn"), null);
        String phoneNumber = JsonNodes.asText(request.path("PhoneNumber"), null);
        String message = JsonNodes.asText(request.path("Message"), null);
        String subject = JsonNodes.asText(request.path("Subject"), null);
        String messageStructure = JsonNodes.asText(request.path("MessageStructure"), null);
        String messageGroupId = JsonNodes.asText(request.path("MessageGroupId"), null);
        String messageDeduplicationId = JsonNodes.asText(request.path("MessageDeduplicationId"), null);

        Map<String, MessageAttributeValue> attributes = SnsMessageAttributes.parse(request.path("MessageAttributes"));

        String messageId = snsService.publish(topicArn, targetArn, phoneNumber, message, subject,
                messageStructure, attributes, messageGroupId, messageDeduplicationId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("MessageId", messageId);
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"), null);
        Map<String, String> tags = new HashMap<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                tags.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value")));
            }
        }
        snsService.tagResource(resourceArn, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"), null);
        List<String> tagKeys = new ArrayList<>();
        JsonNode keysNode = request.path("TagKeys");
        if (keysNode.isArray()) {
            for (JsonNode key : keysNode) {
                tagKeys.add(JsonNodes.asText(key));
            }
        }
        snsService.untagResource(resourceArn, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"), null);
        Map<String, String> tags = snsService.listTagsForResource(resourceArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagsArray = response.putArray("Tags");
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", entry.getKey());
            tag.put("Value", entry.getValue());
            tagsArray.add(tag);
        }
        return Response.ok(response).build();
    }

    private Response handlePublishBatch(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        List<Map<String, Object>> entries = null;

        JsonNode entriesNode = request.path("PublishBatchRequestEntries");
        if (entriesNode.isArray()) {
            entries = new ArrayList<>();
            for (JsonNode entryNode : entriesNode) {
                Map<String, Object> entry = new HashMap<>();
                entry.put("Id", JsonNodes.asText(entryNode.path("Id"), null));
                entry.put("Message", JsonNodes.asText(entryNode.path("Message"), null));
                entry.put("Subject", JsonNodes.asText(entryNode.path("Subject"), null));
                entry.put("MessageStructure", JsonNodes.asText(entryNode.path("MessageStructure"), null));
                entry.put("MessageGroupId", JsonNodes.asText(entryNode.path("MessageGroupId"), null));
                entry.put("MessageDeduplicationId", JsonNodes.asText(entryNode.path("MessageDeduplicationId"), null));

                JsonNode attrsNode = entryNode.path("MessageAttributes");
                if (attrsNode.isObject()) {
                    entry.put("MessageAttributes", SnsMessageAttributes.parse(attrsNode));
                }

                entries.add(entry);
            }
        }

        SnsService.BatchPublishResult result = snsService.publishBatch(topicArn, entries, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode successful = response.putArray("Successful");
        for (String[] s : result.successful()) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("Id", s[0]);
            item.put("MessageId", s[1]);
            successful.add(item);
        }
        ArrayNode failed = response.putArray("Failed");
        for (String[] f : result.failed()) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("Id", f[0]);
            item.put("Code", f[1]);
            item.put("Message", f[2]);
            item.put("SenderFault", Boolean.parseBoolean(f[3]));
            failed.add(item);
        }

        return Response.ok(response).build();
    }

    private Response handleGetSubscriptionAttributes(JsonNode request, String region) {
        String subscriptionArn = JsonNodes.asText(request.path("SubscriptionArn"), null);
        Map<String, String> attrs = snsService.getSubscriptionAttributes(subscriptionArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attrsNode = response.putObject("Attributes");
        for (Map.Entry<String, String> entry : attrs.entrySet()) {
            attrsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handleSetSubscriptionAttributes(JsonNode request, String region) {
        String subscriptionArn = JsonNodes.asText(request.path("SubscriptionArn"), null);
        String attributeName = JsonNodes.asText(request.path("AttributeName"), null);
        String attributeValue = JsonNodes.asText(request.path("AttributeValue"), null);
        snsService.setSubscriptionAttribute(subscriptionArn, attributeName, attributeValue, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleConfirmSubscription(JsonNode request, String region) {
        String topicArn = JsonNodes.asText(request.path("TopicArn"), null);
        String token = JsonNodes.asText(request.path("Token"), null);
        String subscriptionArn = snsService.confirmSubscription(topicArn, token, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SubscriptionArn", subscriptionArn);
        return Response.ok(response).build();
    }

    private ObjectNode subscriptionToNode(Subscription s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("SubscriptionArn", s.getSubscriptionArn());
        node.put("TopicArn", s.getTopicArn());
        node.put("Protocol", s.getProtocol());
        node.put("Endpoint", s.getEndpoint() != null ? s.getEndpoint() : "");
        node.put("Owner", s.getOwner() != null ? s.getOwner() : "");
        return node;
    }


    private Response handleCreatePlatformApplication(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"), null);
        String platform = JsonNodes.asText(request.path("Platform"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        PlatformApplication app = snsService.createPlatformApplication(name, platform, attributes, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("PlatformApplicationArn", app.getArn());
        return Response.ok(response).build();
    }

    private Response handleDeletePlatformApplication(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("PlatformApplicationArn"), null);
        snsService.deletePlatformApplication(arn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetPlatformApplicationAttributes(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("PlatformApplicationArn"), null);
        Map<String, String> attrs = snsService.getPlatformApplicationAttributes(arn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attrsNode = response.putObject("Attributes");
        for (Map.Entry<String, String> entry : attrs.entrySet()) {
            attrsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handleSetPlatformApplicationAttributes(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("PlatformApplicationArn"), null);
        Map<String, String> attrs = jsonNodeToMap(request.path("Attributes"));
        snsService.setPlatformApplicationAttributes(arn, attrs, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListPlatformApplications(String region) {
        List<PlatformApplication> apps = snsService.listPlatformApplications(region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("PlatformApplications");
        for (PlatformApplication app : apps) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("PlatformApplicationArn", app.getArn());
            ObjectNode attrsNode = node.putObject("Attributes");
            for (Map.Entry<String, String> entry : app.getAttributes().entrySet()) {
                attrsNode.put(entry.getKey(), entry.getValue());
            }
            arr.add(node);
        }
        return Response.ok(response).build();
    }

    private Response handleCreatePlatformEndpoint(JsonNode request, String region) {
        String appArn = JsonNodes.asText(request.path("PlatformApplicationArn"), null);
        String token = JsonNodes.asText(request.path("Token"), null);
        String customUserData = JsonNodes.asText(request.path("CustomUserData"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        PlatformEndpoint endpoint = snsService.createPlatformEndpoint(appArn, token, customUserData, attributes, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("EndpointArn", endpoint.getArn());
        return Response.ok(response).build();
    }

    private Response handleDeleteEndpoint(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("EndpointArn"), null);
        snsService.deleteEndpoint(arn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetEndpointAttributes(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("EndpointArn"), null);
        Map<String, String> attrs = snsService.getEndpointAttributes(arn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attrsNode = response.putObject("Attributes");
        for (Map.Entry<String, String> entry : attrs.entrySet()) {
            attrsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handleSetEndpointAttributes(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("EndpointArn"), null);
        Map<String, String> attrs = jsonNodeToMap(request.path("Attributes"));
        snsService.setEndpointAttributes(arn, attrs, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListEndpointsByPlatformApplication(JsonNode request, String region) {
        String appArn = JsonNodes.asText(request.path("PlatformApplicationArn"), null);
        List<PlatformEndpoint> endpoints = snsService.listEndpointsByPlatformApplication(appArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Endpoints");
        for (PlatformEndpoint ep : endpoints) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("EndpointArn", ep.getArn());
            ObjectNode attrsNode = node.putObject("Attributes");
            for (Map.Entry<String, String> entry : ep.getAttributes().entrySet()) {
                attrsNode.put(entry.getKey(), entry.getValue());
            }
            arr.add(node);
        }
        return Response.ok(response).build();
    }

    private static List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode value : node) {
                values.add(JsonNodes.asText(value));
            }
        }
        return values;
    }

    private Map<String, String> jsonNodeToMap(JsonNode node) {
        Map<String, String> map = new HashMap<>();
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> map.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return map;
    }
}
