package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import tools.jackson.databind.JsonNode;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

public final class SnsMessageAttributes {

    private SnsMessageAttributes() {}

    public static Map<String, MessageAttributeValue> parse(JsonNode attrsNode) {
        Map<String, MessageAttributeValue> attributes = new HashMap<>();
        if (!attrsNode.isObject()) {
            return attributes;
        }
        attrsNode.properties().iterator().forEachRemaining(entry -> {
            JsonNode valueNode = entry.getValue();
            attributes.put(entry.getKey(), of(
                    JsonNodes.asText(valueNode.path("DataType"), null),
                    JsonNodes.asText(valueNode.path("StringValue"), null),
                    JsonNodes.asText(valueNode.path("BinaryValue"), null)));
        });
        return attributes;
    }

    static MessageAttributeValue of(String dataType, String stringValue, String binaryValueBase64) {
        MessageAttributeValue value = new MessageAttributeValue();
        value.setDataType(dataType);
        value.setStringValue(stringValue);
        if (binaryValueBase64 != null) {
            try {
                value.setBinaryValue(Base64.getMimeDecoder().decode(binaryValueBase64));
            } catch (IllegalArgumentException e) {
                throw new AwsException("MalformedInput", "Invalid Base64 encoding", 400);
            }
        }
        return value;
    }
}
