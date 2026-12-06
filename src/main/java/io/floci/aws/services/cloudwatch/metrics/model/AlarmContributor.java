package io.floci.aws.services.cloudwatch.metrics.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A series a PromQL alarm's query returned, tracked as a contributor: its id and attributes, whether it is still
 * pending or in {@code ALARM}, when it was first returned, since when it has not been returned (null while it still
 * is), and when it last changed state, all in epoch milliseconds. Its attributes keep their order, the labels'.
 */
@RegisterForReflection
public record AlarmContributor(String id, Map<String, String> attributes, String state, long activeAt,
                               Long absentSince, long transitionedAt) {

    public static final String PENDING = "PENDING";
    public static final String ALARM = "ALARM";

    public AlarmContributor {
        attributes = attributes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    public boolean inAlarm() {
        return ALARM.equals(state);
    }
}
