package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * An AWS IoT command. {@code definition} holds payload, payloadTemplate, preprocessor,
 * mandatoryParameters and roleArn as they were sent; none of them can be updated.
 */
@RegisterForReflection
public class IotCommand {

    private String commandId;
    private String commandArn;
    private String namespace;
    private String displayName;
    private String description;
    private JsonNode definition;
    private boolean deprecated;
    private Instant deprecatedAt;
    /** Set once DeleteCommand has scheduled the deletion: the command is gone from this instant. */
    private Instant deletesAt;
    private Instant createdAt;
    private Instant lastUpdatedAt;

    public String getCommandId() { return commandId; }
    public void setCommandId(String commandId) { this.commandId = commandId; }

    public String getCommandArn() { return commandArn; }
    public void setCommandArn(String commandArn) { this.commandArn = commandArn; }

    public String getNamespace() { return namespace; }
    public void setNamespace(String namespace) { this.namespace = namespace; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public JsonNode getDefinition() { return definition; }
    public void setDefinition(JsonNode definition) { this.definition = definition; }

    public boolean isDeprecated() { return deprecated; }
    public void setDeprecated(boolean deprecated) { this.deprecated = deprecated; }

    public Instant getDeprecatedAt() { return deprecatedAt; }
    public void setDeprecatedAt(Instant deprecatedAt) { this.deprecatedAt = deprecatedAt; }

    public Instant getDeletesAt() { return deletesAt; }
    public void setDeletesAt(Instant deletesAt) { this.deletesAt = deletesAt; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getLastUpdatedAt() { return lastUpdatedAt; }
    public void setLastUpdatedAt(Instant lastUpdatedAt) { this.lastUpdatedAt = lastUpdatedAt; }
}
