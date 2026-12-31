package io.floci.aws.services.servicequotas.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A management account's quota request template, and the organization whose new accounts get its requests: null while
 * it is associated with none.
 */
@RegisterForReflection
public record QuotaTemplate(String organizationId, List<QuotaTemplateRequest> requests) {

    /** Whether the template is associated with {@code organization}, rather than with none or an earlier one. */
    public boolean isAssociatedWith(String organization) {
        return organizationId != null && organizationId.equals(organization);
    }
}
