package io.floci.aws.services.globalaccelerator.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The resources an account shares, and the accounts and accelerators that may use them. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record CrossAccountAttachment(@JsonProperty("AttachmentArn") String attachmentArn,
                                     @JsonProperty("Name") String name,
                                     @JsonProperty("Principals") List<String> principals,
                                     @JsonProperty("Resources") List<AttachmentResource> resources,
                                     @JsonProperty("LastModifiedTime") long lastModifiedTime,
                                     @JsonProperty("CreatedTime") long createdTime) {

    /** Whether a principal is {@code account}, for all its accelerators, or the accelerator itself. */
    public boolean admits(String account, String acceleratorArn) {
        return principals.contains(account) || principals.contains(acceleratorArn);
    }

    /** Whether an accelerator of {@code account} may have {@code endpointId} as an endpoint by this attachment. */
    public boolean permits(String account, String acceleratorArn, String endpointId) {
        return admits(account, acceleratorArn)
                && resources.stream().anyMatch(resource -> endpointId.equals(resource.endpointId()));
    }
}
