package io.floci.aws.services.eventbridgev2;

import java.util.List;
import java.util.Map;

/** An event a subscriber forwards to another EventBridge V2 bus, before that bus reads and publishes it. */
record ForwardedEvent(byte[] data, String contentType, Map<String, String> metadata, String groupId,
                      String deduplicationId, String source, String detailType, List<String> forwardedFrom,
                      boolean awsService) {
}
