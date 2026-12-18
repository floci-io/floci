package io.floci.aws.services.dms.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An endpoint, replication instance, replication task or replication config. {@code attributes}
 * holds the resource in the wire shape DMS returns it in ({@code Endpoint},
 * {@code ReplicationInstance}, {@code ReplicationTask}, {@code ReplicationConfig}), so a describe
 * echoes exactly what was stored; a replication config also carries its replication's state under
 * {@code Replication}, which the handler renders separately. Secret members are never stored in
 * it, because DMS never returns them; an endpoint's {@code Password}, which a migration signs in
 * with, is kept apart in {@code password}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class DmsResource {

    private ObjectNode attributes = JsonNodeFactory.instance.objectNode();
    private Map<String, String> tags = new LinkedHashMap<>();
    private String password;

    public DmsResource() {
    }

    public ObjectNode getAttributes() {
        return attributes;
    }

    public void setAttributes(ObjectNode attributes) {
        this.attributes = attributes != null ? attributes : JsonNodeFactory.instance.objectNode();
    }

    public Map<String, String> getTags() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>();
    }

    /** The endpoint's {@code Password}, or {@code null}; never part of a response. */
    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
