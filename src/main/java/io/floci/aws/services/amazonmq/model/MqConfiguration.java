package io.floci.aws.services.amazonmq.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A broker configuration with its revisions, oldest first. A deleted one is kept without its revisions and tags, as
 * Amazon MQ answers some requests naming it apart from those naming an id it never gave.
 */
@RegisterForReflection
public record MqConfiguration(String id, String arn, String name, MqEngine engine, String engineVersion,
                              String authenticationStrategy, Instant created, Map<String, String> tags,
                              List<Revision> revisions, boolean deleted) {

    /** One revision: what the configuration held, in Base64 as the API carries it, and why it was changed. */
    @RegisterForReflection
    public record Revision(int revision, Instant created, String description, String data) {
    }

    @JsonIgnore
    public Revision latest() {
        return revisions.getLast();
    }

    public MqConfiguration withRevision(Revision revision) {
        List<Revision> all = new ArrayList<>(revisions);
        all.add(revision);
        return new MqConfiguration(id, arn, name, engine, engineVersion, authenticationStrategy, created, tags,
                List.copyOf(all), deleted);
    }

    public MqConfiguration withTags(Map<String, String> newTags) {
        return new MqConfiguration(id, arn, name, engine, engineVersion, authenticationStrategy, created, newTags,
                revisions, deleted);
    }

    public MqConfiguration asDeleted() {
        return new MqConfiguration(id, arn, name, engine, engineVersion, authenticationStrategy, created, Map.of(),
                List.of(), true);
    }
}
