package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::StateMachineVersion} through {@code PublishStateMachineVersion}.
 * {@code Ref} and {@code Fn::GetAtt Arn} are the version ARN. Every property is create-only, so a change
 * publishes a new version and the displaced one is deleted after the stack update commits, as for any
 * replacement. Publishing is idempotent for an unchanged revision, as in Step Functions itself, so a
 * changed Description alone returns the version already published for that revision.
 */
@ApplicationScoped
public class StepFunctionsVersionCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::StepFunctions::StateMachineVersion";

    private final StepFunctionsService stepFunctions;

    @Inject
    public StepFunctionsVersionCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(resource);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no version.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        StateMachineVersion version = stepFunctions.publishStateMachineVersion(
                given.path("StateMachineArn").stringValue(), given.path("StateMachineRevisionId").stringValue(null),
                given.path("Description").stringValue(null));
        resource.setPhysicalId(version.getStateMachineVersionArn());
        resource.getAttributes().put("Arn", version.getStateMachineVersionArn());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine version", physicalId,
                () -> stepFunctions.deleteStateMachineVersion(physicalId), "StateMachineDoesNotExist");
    }
}
