package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A snapshot of the documentation parts a REST API had when it was taken.
 *
 * @param sequence    the snapshot's place among those of its API, which are listed as they were created
 * @param createdDate in epoch seconds
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DocumentationVersion(String version, String description, long createdDate, long sequence,
                                   List<DocumentationPart> parts) {

    public DocumentationVersion {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }

    public DocumentationVersion withDescription(String newDescription) {
        return new DocumentationVersion(version, newDescription, createdDate, sequence, parts);
    }
}
