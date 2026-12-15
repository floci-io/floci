package io.floci.aws.services.eventbridgev2;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;
import tools.jackson.databind.util.RawValue;

import java.util.List;

/**
 * An event on an EventBridge V2 bus, in the three parts filters, transformers and target parameters address:
 * {@code Data}, the payload (for {@code PutEvents}, the EventBridge envelope); {@code Metadata}, the producer's
 * keys; and {@code SystemMetadata}, the string fields EventBridge assigns. A webhook event also keeps the request
 * body as it was sent, which a {@code RAW} delivery passes on. A {@code PutRawEvents} event keeps the data as sent
 * the same way, and one of the content type {@code application/octet-stream} holds the Base64 text of its bytes.
 * {@code forwardedFrom} holds the ARNs of the buses an event was published to before the bus it is on.
 * {@code awsService} marks an event an AWS service sent, also after {@code RAW} subscribers forwarded it.
 * {@code retained} marks an event sent from those the bus retained, at a replay or a resume. Its
 * {@code MaxEventAgeInSeconds} counts from its delivery, not its ingestion, as on AWS.
 */
record PublishedEvent(JsonNode data, ObjectNode metadata, ObjectNode systemMetadata, String rawData,
                      List<String> forwardedFrom, boolean awsService, boolean retained) {

    static final String OCTET_STREAM = "application/octet-stream";

    PublishedEvent(JsonNode data, ObjectNode metadata, ObjectNode systemMetadata) {
        this(data, metadata, systemMetadata, null);
    }

    PublishedEvent(JsonNode data, ObjectNode metadata, ObjectNode systemMetadata, String rawData) {
        this(data, metadata, systemMetadata, rawData, List.of(), false, false);
    }

    /** Whether the data is bytes no filter reads. */
    boolean opaque() {
        return OCTET_STREAM.equals(systemMetadata.path("ContentType").stringValue(null));
    }

    /**
     * The element a {@code RAW} delivery to a function holds: the Base64 text of opaque data as a string, other raw
     * data as the text it was sent in, and otherwise the data.
     */
    JsonNode rawElement() {
        if (opaque()) {
            return StringNode.valueOf(rawData);
        }
        return rawData == null ? data : JsonNodeFactory.instance.rawValueNode(new RawValue(rawData));
    }

    /** The event as {@code $events} and a {@code WITH_METADATA} delivery hold it. */
    ObjectNode withMetadata() {
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.set("Data", data);
        event.set("Metadata", metadata);
        event.set("SystemMetadata", systemMetadata);
        return event;
    }
}
