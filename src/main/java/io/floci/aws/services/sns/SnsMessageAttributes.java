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
            String binaryValueBase64 = JsonNodes.asText(valueNode.path("BinaryValue"), null);
            String defaultDataType = binaryValueBase64 != null ? "Binary" : "String";
            String dataType = JsonNodes.asText(valueNode.path("DataType"), defaultDataType);
            if (binaryValueBase64 != null) {
                byte[] binaryValue;
                try {
                    binaryValue = Base64.getDecoder().decode(binaryValueBase64);
                } catch (IllegalArgumentException e) {
                    throw new AwsException("InvalidParameterValue",
                            "Invalid binary value for message attribute '" + entry.getKey() + "': not valid base64.", 400);
                }
                attributes.put(entry.getKey(), new MessageAttributeValue(binaryValue, dataType));
            } else {
                String stringValue = JsonNodes.asText(valueNode.path("StringValue"));
                attributes.put(entry.getKey(), new MessageAttributeValue(stringValue, dataType));
            }
        });
        return attributes;
    }
}
