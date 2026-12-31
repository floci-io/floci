package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The IAM Identity Center instance an environment's users sign in with: its access portal and its identity store. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IdentityCenterConfiguration(
        @JsonProperty("StartUrl") String startUrl,
        @JsonProperty("IdentityStoreId") String identityStoreId) {

    /** This configuration with the values {@code change} names in place of its own. */
    public IdentityCenterConfiguration with(IdentityCenterConfiguration change) {
        return new IdentityCenterConfiguration(
                change.startUrl != null ? change.startUrl : startUrl,
                change.identityStoreId != null ? change.identityStoreId : identityStoreId);
    }
}
