package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.sqs.model.Queue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SQS JSON protocol handler (application/x-amz-json-1.0).
 * Called by the DynamoDB controller's JSON 1.0 endpoint for SQS-targeted requests.
 */
@ApplicationScoped
public class SqsJsonHandler {

    private final SqsService sqsService;
    private final ObjectMapper objectMapper;

    @Inject
    public SqsJsonHandler(SqsService sqsService, ObjectMapper objectMapper) {
        this.sqsService = sqsService;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        return switch (action) {
            case "CreateQueue" -> handleCreateQueue(request, region);
            case "DeleteQueue" -> handleDeleteQueue(request, region);
            case "ListQueues" -> handleListQueues(request, region);
            case "GetQueueUrl" -> handleGetQueueUrl(request, region);
            case "GetQueueAttributes" -> handleGetQueueAttributes(request, region);
            case "SendMessage" -> handleSendMessage(request, region);
            case "ReceiveMessage" -> handleReceiveMessage(request, region);
            case "DeleteMessage" -> handleDeleteMessage(request, region);
            case "DeleteMessageBatch" -> handleDeleteMessageBatch(request, region);
            case "SendMessageBatch" -> handleSendMessageBatch(request, region);
            case "ChangeMessageVisibility" -> handleChangeMessageVisibility(request, region);
            case "ChangeMessageVisibilityBatch" -> handleChangeMessageVisibilityBatch(request, region);
            case "SetQueueAttributes" -> handleSetQueueAttributes(request, region);
            case "TagQueue" -> handleTagQueue(request, region);
            case "UntagQueue" -> handleUntagQueue(request, region);
            case "ListQueueTags" -> handleListQueueTags(request, region);
            case "PurgeQueue" -> handlePurgeQueue(request, region);
            case "ListDeadLetterSourceQueues" -> handleListDeadLetterSourceQueues(request, region);
            case "StartMessageMoveTask" -> handleStartMessageMoveTask(request, region);
            case "ListMessageMoveTasks" -> handleListMessageMoveTasks(request, region);
            case "CancelMessageMoveTask" -> handleCancelMessageMoveTask(request, region);
            case "AddPermission" -> handleAddPermission(request, region);
            case "RemovePermission" -> handleRemovePermission(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleAddPermission(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        String label = JsonNodes.asText(request.path("Label"), null);
        List<String> accountIds = jsonNodeToList(request.path("AWSAccountIds"));
        List<String> actions = jsonNodeToList(request.path("Actions"));
        sqsService.addPermission(queueUrl, label, accountIds, actions, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRemovePermission(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        String label = JsonNodes.asText(request.path("Label"), null);
        sqsService.removePermission(queueUrl, label, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private void writeSystemAttributesJson(ObjectNode msgNode, Message msg,
                                           Set<String> requested, String senderId) {
        if (requested.isEmpty()) {
            return;
        }
        boolean all = requested.contains("All");
        ObjectNode attrs = objectMapper.createObjectNode();
        if ((all || requested.contains("SenderId")) && senderId != null) {
            attrs.put("SenderId", senderId);
        }
        if (all || requested.contains("SentTimestamp")) {
            attrs.put("SentTimestamp", String.valueOf(msg.getSentTimestamp().toEpochMilli()));
        }
        if (all || requested.contains("ApproximateReceiveCount")) {
            attrs.put("ApproximateReceiveCount", String.valueOf(msg.getReceiveCount()));
        }
        if ((all || requested.contains("ApproximateFirstReceiveTimestamp"))
                && msg.getFirstReceiveTimestamp() != null) {
            attrs.put("ApproximateFirstReceiveTimestamp",
                    String.valueOf(msg.getFirstReceiveTimestamp().toEpochMilli()));
        }
        if (msg.getMessageGroupId() != null && (all || requested.contains("MessageGroupId"))) {
            attrs.put("MessageGroupId", msg.getMessageGroupId());
        }
        if (msg.getSequenceNumber() > 0 && (all || requested.contains("SequenceNumber"))) {
            attrs.put("SequenceNumber", String.valueOf(msg.getSequenceNumber()));
        }
        if (msg.getMessageDeduplicationId() != null
                && (all || requested.contains("MessageDeduplicationId"))) {
            attrs.put("MessageDeduplicationId", msg.getMessageDeduplicationId());
        }
        if (msg.getAwsTraceHeader() != null && (all || requested.contains("AWSTraceHeader"))) {
            attrs.put("AWSTraceHeader", msg.getAwsTraceHeader());
        }
        if (msg.getDeadLetterQueueSourceArn() != null && (all || requested.contains("DeadLetterQueueSourceArn"))) {
            attrs.put("DeadLetterQueueSourceArn", msg.getDeadLetterQueueSourceArn());
        }
        if (!attrs.isEmpty()) {
            msgNode.set("Attributes", attrs);
        }
    }

    private List<String> jsonNodeToList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                values.add(JsonNodes.asText(item));
            }
        }
        return values;
    }

    private Response handleCreateQueue(JsonNode request, String region) {
        String queueName = JsonNodes.asText(request.path("QueueName"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        Map<String, String> tags = jsonNodeToMap(request.path("tags"));
        Queue queue = sqsService.createQueue(queueName, attributes, tags, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("QueueUrl", queue.getQueueUrl());
        return Response.ok(response).build();
    }

    private Response handleDeleteQueue(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        sqsService.deleteQueue(queueUrl, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListQueues(JsonNode request, String region) {
        String prefix = JsonNodes.asText(request.path("QueueNamePrefix"), null);
        Integer maxResults = getOptionalIntField(request, "MaxResults");
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);
        PaginatedResult<Queue> page = sqsService.listQueues(prefix, maxResults, nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode queueUrls = response.putArray("QueueUrls");
        for (Queue q : page.items()) {
            queueUrls.add(q.getQueueUrl());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetQueueUrl(JsonNode request, String region) {
        try {
            SqsRequestShapes.check("GetQueueUrl", request);
        } catch (AwsException failure) {
            if (!"com.amazon.coral.service#SerializationException".equals(failure.getErrorCode())) {
                throw failure;
            }
            ObjectNode error = objectMapper.createObjectNode();
            error.put("__type", failure.getErrorCode());
            error.put("Message", failure.getMessage());
            return Response.status(failure.getHttpStatus()).entity(error).build();
        }
        String queueName = JsonNodes.asText(request.path("QueueName"), null);
        String owner = JsonNodes.asText(request.path("QueueOwnerAWSAccountId"), null);
        String queueUrl = sqsService.getQueueUrl(queueName, region, owner);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("QueueUrl", queueUrl);
        return Response.ok(response).build();
    }

    private Response handleGetQueueAttributes(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        List<String> attributeNames = new ArrayList<>();
        JsonNode namesNode = request.path("AttributeNames");
        if (namesNode.isArray()) {
            for (JsonNode name : namesNode) {
                attributeNames.add(JsonNodes.asText(name));
            }
        }
        if (attributeNames.isEmpty()) {
            attributeNames.add("All");
        }

        Map<String, String> attributes = sqsService.getQueueAttributes(queueUrl, attributeNames, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode attrsNode = response.putObject("Attributes");
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            attrsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private static MessageAttributeValue messageAttribute(String name, JsonNode attribute) {
        return SqsService.messageAttributeValue(name, JsonNodes.asText(attribute.path("DataType"), null),
                JsonNodes.asText(attribute.path("StringValue"), null), JsonNodes.asText(attribute.path("BinaryValue"), null));
    }

    private static int messageAttributesSize(JsonNode attrsNode) {
        int size = 0;
        if (!attrsNode.isObject()) {
            return size;
        }
        Iterator<Map.Entry<String, JsonNode>> attributes = attrsNode.properties().iterator();
        while (attributes.hasNext()) {
            Map.Entry<String, JsonNode> attribute = attributes.next();
            JsonNode value = attribute.getValue();
            size += SqsService.messageAttributeSize(attribute.getKey(), JsonNodes.asText(value.path("DataType"), null),
                    JsonNodes.asText(value.path("StringValue"), null), JsonNodes.asText(value.path("BinaryValue"), null));
        }
        return size;
    }

    private static boolean hasListValues(JsonNode request) {
        return hasListValuesIn(request.path("MessageAttributes"))
                || hasListValuesIn(request.path("MessageSystemAttributes"));
    }

    private static boolean hasListValuesIn(JsonNode attributes) {
        if (!attributes.isObject()) {
            return false;
        }
        for (JsonNode value : attributes) {
            if (isSet(value.path("StringListValues")) || isSet(value.path("BinaryListValues"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSet(JsonNode member) {
        return !member.isMissingNode() && !member.isNull();
    }

    private static List<SqsSystemAttributes.Attribute> systemAttributes(JsonNode request) {
        List<SqsSystemAttributes.Attribute> attributes = new ArrayList<>();
        JsonNode node = request.path("MessageSystemAttributes");
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                JsonNode value = entry.getValue();
                attributes.add(new SqsSystemAttributes.Attribute(entry.getKey(),
                        JsonNodes.asText(value.path("DataType"), null),
                        JsonNodes.asText(value.path("StringValue"), null),
                        JsonNodes.asText(value.path("BinaryValue"), null)));
            }
        }
        return attributes;
    }

    private Response handleSendMessage(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        sqsService.requireQueue(queueUrl, region);
        if (hasListValues(request)) {
            throw SqsSystemAttributes.listValuesUnsupported("SendMessage");
        }
        String messageBody = JsonNodes.asText(request.path("MessageBody"), null);
        SqsService.requireMessageBody(messageBody);
        JsonNode delayNode = request.path("DelaySeconds");
        Integer delaySeconds = parseOptionalInteger(delayNode, "DelaySeconds");
        String messageGroupId = JsonNodes.asText(request.path("MessageGroupId"), null);
        String messageDeduplicationId = JsonNodes.asText(request.path("MessageDeduplicationId"), null);

        Map<String, MessageAttributeValue> messageAttributes = new HashMap<>();
        JsonNode attrsNode = request.path("MessageAttributes");
        if (attrsNode.isObject()) {
            attrsNode.properties().iterator().forEachRemaining(entry ->
                    messageAttributes.put(entry.getKey(), messageAttribute(entry.getKey(), entry.getValue())));
        }

        Message msg = sqsService.sendMessage(queueUrl, messageBody, delaySeconds,
                messageGroupId, messageDeduplicationId, messageAttributes, systemAttributes(request),
                sqsService.resolveCallerSenderId(queueUrl), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("MessageId", msg.getMessageId());
        response.put("MD5OfMessageBody", msg.getMd5OfBody());
        if (msg.getMd5OfMessageAttributes() != null) {
            response.put("MD5OfMessageAttributes", msg.getMd5OfMessageAttributes());
        }
        if (msg.getSequenceNumber() > 0) {
            response.put("SequenceNumber", String.valueOf(msg.getSequenceNumber()));
        }
        return Response.ok(response).build();
    }

    private Integer getOptionalIntField(JsonNode request, String field) {
        JsonNode node = request.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw new AwsException("InvalidParameterValue",
                    "Value " + JsonNodes.asText(node) + " for parameter " + field + " is invalid. Reason: Must be an integer.", 400);
        }
        return JsonNodes.asInt(node, 0);
    }

    private Response handleReceiveMessage(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        Integer requestedMax = getOptionalIntField(request, "MaxNumberOfMessages");
        int maxMessages = requestedMax == null ? 1 : requestedMax;
        int visibilityTimeout = JsonNodes.asInt(request.path("VisibilityTimeout"), -1);
        Integer waitTimeSeconds = getOptionalIntField(request, "WaitTimeSeconds");

        Set<String> requestedAttrs = new LinkedHashSet<>();
        requestedAttrs.addAll(jsonNodeToList(request.path("AttributeNames")));
        requestedAttrs.addAll(jsonNodeToList(request.path("MessageSystemAttributeNames")));
        Set<String> requestedMessageAttrs = new LinkedHashSet<>(jsonNodeToList(request.path("MessageAttributeNames")));

        List<Message> messages = sqsService.receiveMessage(queueUrl, maxMessages,
                visibilityTimeout, waitTimeSeconds, region);
        String defaultSenderId = sqsService.senderIdFor(queueUrl);

        ObjectNode response = objectMapper.createObjectNode();
        // Match AWS: omit the Messages field entirely when no messages are
        // available, so SDK clients with InitializeCollections=false see null
        // instead of an empty list.
        if (messages.isEmpty()) {
            return Response.ok(response).build();
        }
        ArrayNode messagesArray = response.putArray("Messages");
        for (Message msg : messages) {
            Map<String, MessageAttributeValue> selectedMessageAttrs = SqsMessageAttributeSelector.select(
                    msg.getMessageAttributes(), requestedMessageAttrs);
            ObjectNode msgNode = objectMapper.createObjectNode();
            msgNode.put("MessageId", msg.getMessageId());
            msgNode.put("ReceiptHandle", msg.getReceiptHandle());
            msgNode.put("MD5OfBody", msg.getMd5OfBody());
            String messageAttrsMd5 = Message.computeMessageAttributesMd5(selectedMessageAttrs);
            if (messageAttrsMd5 != null) {
                msgNode.put("MD5OfMessageAttributes", messageAttrsMd5);
            }
            msgNode.put("Body", msg.getBody());

            String senderId = msg.getSenderId() != null ? msg.getSenderId() : defaultSenderId;
            writeSystemAttributesJson(msgNode, msg, requestedAttrs, senderId);

            if (!selectedMessageAttrs.isEmpty()) {
                ObjectNode msgAttrs = objectMapper.createObjectNode();
                for (Map.Entry<String, MessageAttributeValue> entry : selectedMessageAttrs.entrySet()) {
                    ObjectNode valNode = msgAttrs.putObject(entry.getKey());
                    valNode.put("DataType", entry.getValue().getDataType());
                    if (entry.getValue().getBinaryValue() != null) {
                        valNode.put("BinaryValue", Base64.getEncoder().encodeToString(entry.getValue().getBinaryValue()));
                    } else {
                        valNode.put("StringValue", entry.getValue().getStringValue());
                    }
                }
                msgNode.set("MessageAttributes", msgAttrs);
            }

            messagesArray.add(msgNode);
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteMessage(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        String receiptHandle = JsonNodes.asText(request.path("ReceiptHandle"), null);
        sqsService.deleteMessage(queueUrl, receiptHandle, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleChangeMessageVisibility(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        String receiptHandle = JsonNodes.asText(request.path("ReceiptHandle"), null);
        int visibilityTimeout = JsonNodes.asInt(request.path("VisibilityTimeout"), 30);
        sqsService.changeMessageVisibility(queueUrl, receiptHandle, visibilityTimeout, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteMessageBatch(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        JsonNode entries = requireBatchEntries(request);
        sqsService.validateBatchEntryCount("DeleteMessageBatchRequestEntry", entries.size());
        sqsService.validateBatchEntryIds(batchEntryIds(entries));

        ArrayNode successful = objectMapper.createArrayNode();
        ArrayNode failed = objectMapper.createArrayNode();

        for (JsonNode entry : entries) {
            String id = JsonNodes.asText(entry.path("Id"));
            String receiptHandle = JsonNodes.asText(entry.path("ReceiptHandle"), null);
            try {
                sqsService.deleteMessageInBatch(queueUrl, receiptHandle, region);
                ObjectNode success = objectMapper.createObjectNode();
                success.put("Id", id);
                successful.add(success);
            } catch (AwsException e) {
                ObjectNode fail = objectMapper.createObjectNode();
                fail.put("Id", id);
                fail.put("Code", e.getErrorCode());
                fail.put("Message", e.getMessage());
                fail.put("SenderFault", true);
                failed.add(fail);
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Successful", successful);
        if (!failed.isEmpty()) {
            response.set("Failed", failed);
        }
        return Response.ok(response).build();
    }

    private Response handleSendMessageBatch(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        JsonNode entries = requireBatchEntries(request);
        sqsService.requireQueue(queueUrl, region);
        for (JsonNode entry : entries) {
            if (hasListValues(entry)) {
                throw SqsSystemAttributes.listValuesUnsupported("SendMessageBatch");
            }
        }
        sqsService.validateBatchEntryCount("SendMessageBatchRequestEntry", entries.size());
        sqsService.validateBatchEntryIds(batchEntryIds(entries));

        ArrayNode successful = objectMapper.createArrayNode();
        ArrayNode failed = objectMapper.createArrayNode();

        record ParsedEntry(String id, String body, Integer delay, String groupId, String dedupId,
                           Map<String, MessageAttributeValue> attributes,
                           List<SqsSystemAttributes.Attribute> systemAttributes) {}

        List<ParsedEntry> parsedEntries = new ArrayList<>();
        List<Integer> entryDelays = new ArrayList<>();
        List<SqsService.FifoIds> entryIds = new ArrayList<>();
        int totalSize = 0;
        int systemTotal = 0;
        int position = 0;
        for (JsonNode entry : entries) {
            position++;
            String id = JsonNodes.asText(entry.path("Id"));
            String messageBody = JsonNodes.asText(entry.path("MessageBody"), null);
            JsonNode entryDelayNode = entry.path("DelaySeconds");
            Integer delaySeconds = parseOptionalInteger(entryDelayNode, "DelaySeconds");
            entryDelays.add(delaySeconds);
            String messageGroupId = JsonNodes.asText(entry.path("MessageGroupId"), null);
            String messageDeduplicationId = JsonNodes.asText(entry.path("MessageDeduplicationId"), null);
            entryIds.add(new SqsService.FifoIds(messageGroupId, messageDeduplicationId));

            JsonNode attrsNode = entry.path("MessageAttributes");
            totalSize += SqsService.computeMessageSize(messageBody, null) + messageAttributesSize(attrsNode);
            List<SqsSystemAttributes.Attribute> entrySystemAttributes = systemAttributes(entry);
            systemTotal += SqsSystemAttributes.size(entrySystemAttributes);

            try {
                SqsService.requireBatchEntryBody(messageBody, position);
            } catch (AwsException e) {
                failed.add(batchFailure(id, e));
                continue;
            }

            Map<String, MessageAttributeValue> messageAttributes = new HashMap<>();
            if (attrsNode.isObject()) {
                try {
                    attrsNode.properties().iterator().forEachRemaining(attrEntry -> messageAttributes.put(attrEntry.getKey(),
                            messageAttribute(attrEntry.getKey(), attrEntry.getValue())));
                } catch (AwsException e) {
                    failed.add(batchFailure(id, e));
                    continue;
                }
            }

            parsedEntries.add(new ParsedEntry(id, messageBody, delaySeconds,
                    messageGroupId, messageDeduplicationId, messageAttributes,
                    entrySystemAttributes));
        }

        sqsService.validateBatchPayloadSize(queueUrl, region, totalSize);
        SqsSystemAttributes.checkBatchSize(systemTotal);
        sqsService.validateBatchDelaySeconds(queueUrl, region, entryDelays);
        sqsService.validateBatchFifoIds(queueUrl, region, entryIds);

        String senderId = sqsService.resolveCallerSenderId(queueUrl);
        for (ParsedEntry parsed : parsedEntries) {
            String id = parsed.id();
            try {
                Message msg = sqsService.sendMessage(queueUrl, parsed.body(), parsed.delay(),
                        parsed.groupId(), parsed.dedupId(), parsed.attributes(),
                        parsed.systemAttributes(), senderId, region);
                ObjectNode success = objectMapper.createObjectNode();
                success.put("Id", id);
                success.put("MessageId", msg.getMessageId());
                success.put("MD5OfMessageBody", msg.getMd5OfBody());
                if (msg.getMd5OfMessageAttributes() != null) {
                    success.put("MD5OfMessageAttributes", msg.getMd5OfMessageAttributes());
                }
                if (msg.getSequenceNumber() > 0) {
                    success.put("SequenceNumber", String.valueOf(msg.getSequenceNumber()));
                }
                successful.add(success);
            } catch (AwsException e) {
                failed.add(batchFailure(id, e));
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Successful", successful);
        if (!failed.isEmpty()) {
            response.set("Failed", failed);
        }
        return Response.ok(response).build();
    }

    private ObjectNode batchFailure(String id, AwsException e) {
        ObjectNode fail = objectMapper.createObjectNode();
        fail.put("Id", id);
        fail.put("Code", e.getErrorCode());
        fail.put("Message", SqsService.batchFailureMessage(e));
        fail.put("SenderFault", true);
        return fail;
    }

    private Response handleListDeadLetterSourceQueues(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        Integer maxResults = getOptionalIntField(request, "MaxResults");
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);
        PaginatedResult<String> page = sqsService.listDeadLetterSourceQueues(queueUrl, maxResults, nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode urls = response.putArray("queueUrls");
        for (String q : page.items()) {
            urls.add(q);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleStartMessageMoveTask(JsonNode request, String region) {
        String sourceArn = JsonNodes.asText(request.path("SourceArn"), null);
        String destinationArn = JsonNodes.asText(request.path("DestinationArn"), null);
        int maxRate = JsonNodes.asInt(request.path("MaxNumberOfMessagesPerSecond"), 0);
        String taskHandle = sqsService.startMessageMoveTask(sourceArn, destinationArn, maxRate, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("TaskHandle", taskHandle);
        return Response.ok(response).build();
    }

    private Response handleListMessageMoveTasks(JsonNode request, String region) {
        String sourceArn = JsonNodes.asText(request.path("SourceArn"), null);
        int maxResults = JsonNodes.asInt(request.path("MaxResults"), SqsService.DEFAULT_LIST_MOVE_TASKS_RESULTS);
        List<SqsService.MoveTask> tasks = sqsService.listMessageMoveTasks(sourceArn, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode results = response.putArray("Results");
        int count = 0;
        for (SqsService.MoveTask t : tasks) {
            if (count++ >= maxResults) break;
            ObjectNode node = results.addObject();
            if (t.listedTaskHandle() != null) {
                node.put("TaskHandle", t.listedTaskHandle());
            }
            node.put("SourceArn", t.sourceArn());
            if (t.destinationArn() != null) {
                node.put("DestinationArn", t.destinationArn());
            }
            if (t.requestedRate() != null) {
                node.put("MaxNumberOfMessagesPerSecond", t.requestedRate());
            }
            node.put("Status", t.status());
            node.put("ApproximateNumberOfMessagesMoved", t.approximateNumberOfMessagesMoved());
            node.put("ApproximateNumberOfMessagesToMove", t.approximateNumberOfMessagesToMove());
            node.put("StartedTimestamp", t.startedTimestampMillis());
            if (t.failureReason() != null) {
                node.put("FailureReason", t.failureReason());
            }
        }
        return Response.ok(response).build();
    }

    private Response handleCancelMessageMoveTask(JsonNode request, String region) {
        String taskHandle = JsonNodes.asText(request.path("TaskHandle"), null);
        long moved = sqsService.cancelMessageMoveTask(taskHandle, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ApproximateNumberOfMessagesMoved", moved);
        return Response.ok(response).build();
    }

    private Response handleSetQueueAttributes(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        Map<String, String> attributes = jsonNodeToMap(request.path("Attributes"));
        sqsService.setQueueAttributes(queueUrl, attributes, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleChangeMessageVisibilityBatch(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        JsonNode entries = requireBatchEntries(request);
        sqsService.validateBatchEntryCount("ChangeMessageVisibilityBatchRequestEntry", entries.size());
        sqsService.validateBatchEntryIds(batchEntryIds(entries));

        List<SqsService.ChangeVisibilityBatchEntry> batchEntries = new ArrayList<>();
        for (JsonNode entry : entries) {
            batchEntries.add(new SqsService.ChangeVisibilityBatchEntry(
                    JsonNodes.asText(entry.path("Id")),
                    JsonNodes.asText(entry.path("ReceiptHandle"), null),
                    JsonNodes.asInt(entry.path("VisibilityTimeout"), 30)));
        }

        List<SqsService.BatchResultEntry> results =
                sqsService.changeMessageVisibilityBatch(queueUrl, batchEntries, region);

        ArrayNode successful = objectMapper.createArrayNode();
        ArrayNode failed = objectMapper.createArrayNode();
        for (SqsService.BatchResultEntry result : results) {
            if (result.success()) {
                ObjectNode success = objectMapper.createObjectNode();
                success.put("Id", result.id());
                successful.add(success);
            } else {
                ObjectNode fail = objectMapper.createObjectNode();
                fail.put("Id", result.id());
                fail.put("Code", result.errorCode());
                fail.put("Message", result.errorMessage());
                fail.put("SenderFault", true);
                failed.add(fail);
            }
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Successful", successful);
        if (!failed.isEmpty()) {
            response.set("Failed", failed);
        }
        return Response.ok(response).build();
    }

    private Response handleTagQueue(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        Map<String, String> tags = jsonNodeToMap(request.path("Tags"));
        sqsService.tagQueue(queueUrl, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagQueue(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        List<String> tagKeys = new ArrayList<>();
        JsonNode keysNode = request.path("TagKeys");
        if (keysNode.isArray()) {
            for (JsonNode key : keysNode) {
                tagKeys.add(JsonNodes.asText(key));
            }
        }
        sqsService.untagQueue(queueUrl, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListQueueTags(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        Map<String, String> tags = sqsService.listQueueTags(queueUrl, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode tagsNode = response.putObject("Tags");
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            tagsNode.put(entry.getKey(), entry.getValue());
        }
        return Response.ok(response).build();
    }

    private Response handlePurgeQueue(JsonNode request, String region) {
        String queueUrl = JsonNodes.asText(request.path("QueueUrl"), null);
        sqsService.purgeQueue(queueUrl, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Map<String, String> jsonNodeToMap(JsonNode node) {
        Map<String, String> map = new HashMap<>();
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                if (value == null || value.isNull() || value.isMissingNode()) {
                    throw new AwsException("InvalidParameterValue",
                            "the parameter 'value' may not be null", 400);
                }
                map.put(entry.getKey(), JsonNodes.asText(value));
            });
        }
        return map;
    }

    private Integer parseOptionalInteger(JsonNode node, String paramName) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        // asInt() wraps a value outside the int range, so 4294967296 would read as 0.
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw new AwsException("InvalidParameterValue",
                    "Value for parameter " + paramName + " is invalid. Reason: Must be an integer.", 400);
        }
        return JsonNodes.asInt(node, 0);
    }

    private static List<String> batchEntryIds(JsonNode entries) {
        List<String> ids = new ArrayList<>();
        for (JsonNode entry : entries) {
            ids.add(JsonNodes.asText(entry.path("Id"), null));
        }
        return ids;
    }

    private JsonNode requireBatchEntries(JsonNode request) {
        JsonNode entries = request.path("Entries");
        if (entries.isMissingNode() || entries.isNull()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter Entries.", 400);
        }
        if (!entries.isArray()) {
            throw new AwsException("InvalidParameterValue",
                    "Value for parameter Entries is invalid. Reason: Must be an array.", 400);
        }
        return entries;
    }
}
