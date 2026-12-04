package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Provisions {@code AWS::ObservabilityAdmin::TelemetryEnrichment}, which "Enables the Resource tags for telemetry
 * feature for your account": creating it starts the feature in the stack's Region, as
 * {@code StartTelemetryEnrichment} does, and deleting it stops the feature.
 *
 * <p>{@code Scope} is required and "Currently, the only supported value is ACCOUNT", which the resource's model
 * validation refuses otherwise; it is create-only, and with one value there is no other to replace it with.
 * {@code Ref} "returns the scope of the telemetry enrichment", and {@code Status} is the feature's, {@code RUNNING} or
 * {@code STOPPED} in the schema's spelling. A create while the feature already runs fails as CloudFormation's handlers
 * fail a create of a resource that exists.
 */
@ApplicationScoped
public class ObservabilityAdminTelemetryEnrichmentCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::ObservabilityAdmin::TelemetryEnrichment";
    private static final String ACCOUNT = "ACCOUNT";

    private final ObservabilityAdminService observabilityAdmin;

    @Inject
    public ObservabilityAdminTelemetryEnrichmentCfnProvisioner(ObservabilityAdminService observabilityAdmin) {
        this.observabilityAdmin = observabilityAdmin;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String scope = JsonNodes.asText(resolved.path("Scope"));
        if (!ACCOUNT.equals(scope)) {
            throw CfnPropertyTypes.modelValidation("#/Scope: failed validation constraint for keyword [enum])");
        }
        String region = ctx.region();
        // Scope is the only property and it is create-only, so an update has nothing to change in place.
        if (!ctx.isUpdate() || ctx.changes(TYPE, props).requiresReplacement()) {
            if (!observabilityAdmin.startTelemetryEnrichmentIfStopped(region)) {
                throw new AwsException("AlreadyExists", "Resource of type '" + TYPE + "' with identifier '" + scope
                        + "' already exists.", 400);
            }
        }
        resource.setPhysicalId(scope);
        resource.getAttributes().put("Status", observabilityAdmin.telemetryEnrichmentRunning(region)
                ? "RUNNING" : "STOPPED");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        observabilityAdmin.stopTelemetryEnrichment(region);
    }

    /** An update changes nothing, so a failed one has nothing to undo. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return true;
    }
}
