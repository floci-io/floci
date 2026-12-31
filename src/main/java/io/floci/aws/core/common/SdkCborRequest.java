package io.floci.aws.core.common;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JacksonSerializable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.jsontype.TypeSerializer;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.dataformat.cbor.CBORGenerator;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The call a Smithy RPC v2 CBOR service takes for an SDK action: its path, its headers, and its body, written from a
 * request whose members are named as the AWS SDK for Java names them.
 */
record SdkCborRequest(String target, Map<String, List<String>> headers, JsonNode body, String signingName) {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final SdkJsonRequest.Scalars CBOR =
            new SdkJsonRequest.Scalars(SdkCborRequest::bytes, SdkCborRequest::timestamp);

    static boolean writes(JsonNode model, String action) {
        return "smithy-rpc-v2-cbor".equals(model.path("metadata").path("protocol").stringValue(null))
                && model.path("operations").has(action);
    }

    static SdkCborRequest of(JsonNode model, String action, JsonNode request) {
        JsonNode operation = model.path("operations").path(action);
        JsonNode body = operation.has("input")
                ? SdkJsonRequest.wire(model.path("shapes"), operation.path("input").stringValue(), request, CBOR)
                : NODES.objectNode();
        Map<String, List<String>> headers = Map.of(
                "accept", List.of(CborErrorResponses.GENERIC_CBOR_MEDIA_TYPE),
                "content-type", List.of(CborErrorResponses.GENERIC_CBOR_MEDIA_TYPE),
                "smithy-protocol", List.of("rpc-v2-cbor"));
        String service = model.path("metadata").path("targetPrefix").stringValue();
        return new SdkCborRequest("/service/" + service + "/operation/" + SdkModels.operationName(action), headers,
                body, SdkModels.signingName(model));
    }

    private static JsonNode bytes(JsonNode value) {
        return value.isString() ? NODES.binaryNode(value.stringValue().getBytes(StandardCharsets.UTF_8)) : value;
    }

    private static JsonNode timestamp(JsonNode value) {
        JsonNode seconds = SdkJsonRequest.epochSeconds(value);
        return seconds.isNumber() && !value.isNumber() ? NODES.pojoNode(new Timestamp(seconds.decimalValue())) : value;
    }

    /** No {@link JsonNode} holds the tag that marks a number as a timestamp. */
    private static final class Timestamp extends JacksonSerializable.Base {

        private final BigDecimal epochSeconds;

        private Timestamp(BigDecimal epochSeconds) {
            this.epochSeconds = epochSeconds;
        }

        @Override
        public void serialize(JsonGenerator generator, SerializationContext context) {
            RpcV2CborCodec.writeTimestamp((CBORGenerator) generator, epochSeconds);
        }

        @Override
        public void serializeWithType(JsonGenerator generator, SerializationContext context, TypeSerializer type) {
            serialize(generator, context);
        }
    }
}
