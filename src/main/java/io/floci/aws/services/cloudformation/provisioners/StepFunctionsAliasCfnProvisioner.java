package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::StateMachineAlias}. {@code Ref} and {@code Fn::GetAtt Arn} are the
 * alias ARN. {@code Name} is create-only and generated from the logical ID when omitted; {@code Description}
 * and {@code RoutingConfiguration} update the alias in place, and a rolled-back update puts the prior
 * description and routing back. {@code DeploymentPreference} (gradual traffic shifting) is accepted in place of
 * {@code RoutingConfiguration}, with which it is mutually exclusive: the alias points at its
 * {@code StateMachineVersionArn} with all traffic at once. That is exact for {@code ALL_AT_ONCE} without
 * {@code Alarms}; for {@code LINEAR} and {@code CANARY} it is the end state only, without the increments over
 * {@code Interval} minutes, and {@code Alarms} are never evaluated. A stack event and a warning in the log say so
 * wherever it is not exact. See {@link #deploymentPreferenceRouting}.
 */
@ApplicationScoped
public class StepFunctionsAliasCfnProvisioner implements CfnSnapshotUndo {
    private static final Logger LOG = Logger.getLogger(StepFunctionsAliasCfnProvisioner.class);
    private static final String TYPE = "AWS::StepFunctions::StateMachineAlias";
    static final String SNAPSHOT_ATTR = "__FlociStepFunctionsAliasUpdateSnapshot";
    private static final int NAME_MAX_LENGTH = 80;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StepFunctionsService stepFunctions;

    @Inject
    public StepFunctionsAliasCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(resource);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        String description = given.path("Description").stringValue(null);
        List<RoutingConfiguration> routing = routing(given);
        String stateMachineArn = given.path("StateMachineArn").stringValue(null);
        if (stateMachineArn != null && routing.stream().anyMatch(
                route -> !route.getStateMachineVersionArn().startsWith(stateMachineArn + ":"))) {
            throw new AwsException("ValidationError",
                    TYPE + " RoutingConfiguration must name versions of StateMachineArn", 400);
        }

        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no alias.
        boolean inPlace = ctx.isUpdate()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement();
        StateMachineAlias previous = inPlace ? findAlias(ctx.priorPhysicalId()) : null;
        StateMachineAlias alias;
        if (previous != null) {
            resource.getAttributes().put(SNAPSHOT_ATTR, MAPPER.valueToTree(previous).toString());
            alias = stepFunctions.updateStateMachineAlias(previous.getStateMachineAliasArn(),
                    description, true, routing);
        } else {
            String name = given.path("Name").stringValue(null);
            alias = stepFunctions.createStateMachineAlias(name != null ? name
                    : ctx.generatePhysicalName(resource.getLogicalId(), NAME_MAX_LENGTH, false), description, routing);
        }
        resource.setPhysicalId(alias.getStateMachineAliasArn());
        resource.getAttributes().put("Arn", alias.getStateMachineAliasArn());
        if (inPlace && previous == null) {
            // The alias the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(resource, ctx, SNAPSHOT_ATTR);
        }
        reportUnemulatedShift(resource, given, ctx);
    }

    /** The alias an update starts from, or null when it was deleted outside the stack. */
    private StateMachineAlias findAlias(String arn) {
        return CfnLookups.findOrNull("Step Functions state machine alias", arn,
                () -> stepFunctions.describeStateMachineAlias(arn), "ResourceNotFound");
    }

    private static List<RoutingConfiguration> routing(JsonNode given) {
        boolean hasRouting = given.has("RoutingConfiguration");
        if (given.has("DeploymentPreference")) {
            if (hasRouting) {
                // "RoutingConfiguration and DeploymentPreference are mutually exclusive properties."
                throw new AwsException("ValidationError",
                        TYPE + " RoutingConfiguration and DeploymentPreference are mutually exclusive", 400);
            }
            return deploymentPreferenceRouting(given.path("DeploymentPreference"));
        }
        if (!hasRouting) {
            throw new AwsException("ValidationError",
                    TYPE + " requires RoutingConfiguration or DeploymentPreference", 400);
        }
        List<RoutingConfiguration> routes = new ArrayList<>();
        given.path("RoutingConfiguration").forEach(route -> routes.add(new RoutingConfiguration(
                route.path("StateMachineVersionArn").stringValue(), route.path("Weight").intValue())));
        return routes;
    }

    /**
     * The routing a {@code DeploymentPreference} ends in: all traffic to its {@code StateMachineVersionArn}, "the final
     * version to which the alias points to when the traffic shifting is complete". Floci does not shift gradually, so
     * the alias points there at once, which is exactly what {@code ALL_AT_ONCE} does without {@code Alarms} and is the
     * end state of {@code LINEAR} and {@code CANARY} without the intermediate weights, which a stack waiting out
     * {@code Interval} minutes would show on AWS. On a create, where no version is current, the alias points at the
     * named version with all traffic. {@code Alarms} are accepted and never evaluated, so a deployment is never rolled
     * back; the documentation counts a nonexistent alarm as {@code OK} too. Both gaps are tested.
     */
    private static List<RoutingConfiguration> deploymentPreferenceRouting(JsonNode preference) {
        if (!Set.of("LINEAR", "ALL_AT_ONCE", "CANARY").contains(preference.path("Type").stringValue())) {
            throw CfnPropertyTypes.modelValidation(
                    "#/DeploymentPreference/Type: failed validation constraint for keyword [enum])");
        }
        // The registry schema requires only StateMachineVersionArn and Type, so Percentage and Interval are checked
        // against their documented ranges when given and not required.
        checkRange(preference, "Percentage", 99);
        checkRange(preference, "Interval", 2100);
        return List.of(new RoutingConfiguration(preference.path("StateMachineVersionArn").stringValue(), 100));
    }

    /**
     * Says, as a stack event and in the log, when a {@code LINEAR} or {@code CANARY} preference was completed at once:
     * the stack does not stay in progress for the {@code Interval} minutes a gradual deployment takes on AWS, and the
     * {@code Alarms} it names, if any, were not evaluated. {@code ALL_AT_ONCE} is exact without {@code Alarms} and says
     * nothing; with them it says the alarms were not evaluated, since AWS would roll back on one in {@code ALARM}.
     */
    private static void reportUnemulatedShift(StackResource resource, JsonNode given, ProvisionContext ctx) {
        JsonNode preference = given.path("DeploymentPreference");
        String type = preference.path("Type").stringValue(null);
        boolean hasAlarms = preference.has("Alarms");
        if (type == null || "ALL_AT_ONCE".equals(type) && !hasAlarms) {
            return;
        }
        String reason;
        if ("ALL_AT_ONCE".equals(type)) {
            // All at once is exact, but AWS would monitor its alarms and roll back on one in ALARM.
            reason = "ALL_AT_ONCE: the alias points at its version with all traffic at once; Alarms not evaluated";
        } else {
            reason = type + " shift"
                    + (preference.has("Interval") ? " over " + preference.path("Interval").intValue() + " minutes" : "")
                    + " not emulated: the alias points at its version with all traffic at once"
                    + (hasAlarms ? "; Alarms not evaluated" : "");
        }
        LOG.warnv("StateMachineAlias {0}: {1}", resource.getLogicalId(), reason);
        ProvisionContext.report(ctx.progress(), resource.getPhysicalId(),
                ctx.isUpdate() ? "UPDATE_IN_PROGRESS" : "CREATE_IN_PROGRESS", reason);
    }

    private static void checkRange(JsonNode preference, String member, int max) {
        int number = preference.path(member).intValue(1);
        if (number < 1 || number > max) {
            throw CfnPropertyTypes.modelValidation("#/DeploymentPreference/" + member
                    + ": failed validation constraint for keyword [" + (number < 1 ? "minimum" : "maximum") + "])");
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine alias", physicalId,
                () -> stepFunctions.deleteStateMachineAlias(physicalId), "ResourceNotFound");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** An alias the update made because the prior one was gone is deleted; an update in place is put back. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "Arn",
                (createdId, region) -> delete(TYPE, createdId, region))) {
            return;
        }
        StateMachineAlias prior = MAPPER.convertValue(snapshot, StateMachineAlias.class);
        stepFunctions.updateStateMachineAlias(prior.getStateMachineAliasArn(),
                prior.getDescription(), true, prior.getRoutingConfiguration());
    }
}
