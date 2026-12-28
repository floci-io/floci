package io.floci.aws.services.textract.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An adapter as its last update left it. {@code clientRequestToken} and {@code creation} are the token and the content
 * of the request that created it, which a repeat of that token is compared with.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Adapter(
        String id,
        String arn,
        String name,
        String description,
        String autoUpdate,
        List<String> featureTypes,
        Instant createdAt,
        Map<String, String> tags,
        String clientRequestToken,
        Creation creation
) {
    /** What a CreateAdapter request asks for. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Creation(String name, String description, String autoUpdate, List<String> featureTypes,
                           Map<String, String> tags) {
    }

    /** This adapter with each value that is not null in place of its own. */
    public Adapter updated(String newName, String newDescription, String newAutoUpdate) {
        return new Adapter(id, arn, newName == null ? name : newName,
                newDescription == null ? description : newDescription,
                newAutoUpdate == null ? autoUpdate : newAutoUpdate, featureTypes, createdAt, tags, clientRequestToken,
                creation);
    }

    public Adapter withTags(Map<String, String> next) {
        return new Adapter(id, arn, name, description, autoUpdate, featureTypes, createdAt, next, clientRequestToken,
                creation);
    }
}
