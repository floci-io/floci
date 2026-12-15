package io.floci.aws.services.identitystore.model;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;

@RegisterForReflection
@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
public class User {
    private String userId;
    private String identityStoreId;
    private ObjectNode attributes;
    private String createdAt;
    private String updatedAt;

    public User() {
    }

    public User(String userId, String identityStoreId, ObjectNode attributes, String createdAt, String updatedAt) {
        this.userId = userId;
        this.identityStoreId = identityStoreId;
        this.attributes = attributes;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public String userId() {
        return userId;
    }

    public String identityStoreId() {
        return identityStoreId;
    }

    public ObjectNode attributes() {
        return attributes;
    }

    public String createdAt() {
        return createdAt;
    }

    public String updatedAt() {
        return updatedAt;
    }

    public String userName() {
        return textAttribute("UserName");
    }

    public String displayName() {
        return textAttribute("DisplayName");
    }

    public void setAttributes(ObjectNode attributes) {
        this.attributes = attributes;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }

    private String textAttribute(String name) {
        if (attributes == null || !attributes.path(name).isString()) {
            return null;
        }
        return attributes.path(name).stringValue(null);
    }
}
