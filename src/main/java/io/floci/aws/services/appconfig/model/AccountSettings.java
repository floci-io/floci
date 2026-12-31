package io.floci.aws.services.appconfig.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The AppConfig settings of an account in a Region, as GetAccountSettings answers them. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record AccountSettings(@JsonProperty("DeletionProtection") DeletionProtection deletionProtection,
                              @JsonProperty("VendedMetrics") VendedMetrics vendedMetrics) {

    /** What an account that never changed them has. */
    public static final AccountSettings DEFAULT =
            new AccountSettings(new DeletionProtection(false, 60), new VendedMetrics(null));

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DeletionProtection(@JsonProperty("Enabled") boolean enabled,
                                     @JsonProperty("ProtectionPeriodInMinutes") int protectionPeriodInMinutes) {
    }

    /** {@code enabled} is null, and not answered, until the account sets it. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VendedMetrics(@JsonProperty("Enabled") Boolean enabled) {
    }
}
