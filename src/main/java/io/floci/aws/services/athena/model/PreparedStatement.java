package io.floci.aws.services.athena.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PreparedStatement(
        @JsonProperty("StatementName") String statementName,
        @JsonProperty("QueryStatement") String queryStatement,
        @JsonProperty("WorkGroupName") String workGroupName,
        @JsonProperty("Description") String description,
        @JsonProperty("LastModifiedTime") @JsonFormat(shape = JsonFormat.Shape.NUMBER) Instant lastModifiedTime) {
}
