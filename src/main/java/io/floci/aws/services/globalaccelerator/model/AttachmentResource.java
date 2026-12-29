package io.floci.aws.services.globalaccelerator.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Objects;

/** A resource a cross-account attachment shares: the ARN of an endpoint, or an address range. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AttachmentResource(@JsonProperty("EndpointId") String endpointId, @JsonProperty("Cidr") String cidr,
                                 @JsonProperty("Region") String region) {

    /** Whether both name the same endpoint or address range, whatever Region they give. */
    public boolean sameAs(AttachmentResource other) {
        return Objects.equals(endpointId, other.endpointId) && Objects.equals(cidr, other.cidr);
    }
}
