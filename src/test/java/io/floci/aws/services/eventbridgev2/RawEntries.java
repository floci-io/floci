package io.floci.aws.services.eventbridgev2;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/** Entries of a {@code PutRawEvents} request. */
final class RawEntries {

    private RawEntries() {
    }

    /** A JSON string of {@code length} bytes. */
    static ObjectNode jsonOfLength(int length) {
        return of(("\"" + "a".repeat(length - 2) + "\"").getBytes(StandardCharsets.UTF_8), "application/json");
    }

    static ObjectNode of(byte[] data, String contentType) {
        ObjectNode entry = JsonNodeFactory.instance.objectNode();
        entry.put("Data", data);
        entry.putObject("SystemMetadata").put("ContentType", contentType);
        return entry;
    }
}
