package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The tag conditions a restore testing selection filters its protected resources by. */
@RegisterForReflection
public record ProtectedResourceConditions(
        @JsonProperty("StringEquals") List<KeyValue> stringEquals,
        @JsonProperty("StringNotEquals") List<KeyValue> stringNotEquals) {

    /** One condition: a tag key, such as {@code aws:ResourceTag/env}, and its value. */
    @RegisterForReflection
    public record KeyValue(@JsonProperty("Key") String key, @JsonProperty("Value") String value) {
    }
}
