package io.floci.aws.services.eventbridgev2;

/** The two ids of a published event, which together are the key a bus deduplicates by. */
record EventIds(String eventGroupId, String deduplicationId) {
}
