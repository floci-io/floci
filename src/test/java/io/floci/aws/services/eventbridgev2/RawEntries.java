package io.floci.aws.services.eventbridgev2;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Entries of a {@code PutRawEvents} request. */
final class RawEntries {

    private RawEntries() {
    }

    static ObjectNode of(byte[] data, String contentType) {
        ObjectNode entry = JsonNodeFactory.instance.objectNode();
        entry.put("Data", data);
        entry.putObject("SystemMetadata").put("ContentType", contentType);
        return entry;
    }
}
